package com.qtwl.gateway.gateway

import com.qtwl.gateway.service.GatewayForegroundService
import kotlinx.coroutines.delay
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 服务商级限流 / 排队（APP 版，对齐 Docker v1.318.9 第④点）
 *
 * ── 设计原则（延续 APP「聊天不断线」底线）──────────────────────────
 *   · 【总开关默认关闭】limits_enforced 默认 false → 完全不拦、不排队，行为与改造前 100% 一致；
 *   · 【默认值全归零】并发/RPM 缺省 0 = 不限，绝不偷偷塞硬编码默认值把长对话拖死；
 *   · 【排队而非直接拒绝】开启后达到上限时不是立刻报错，而是排队等待（默认最多 25s），
 *     等到名额空出就放行 —— 用户看到的是「稍微慢一点」，而不是「突然掉线」；
 *   · 并发名额用 CAS 抢占，避免多协程同时放行导致超限。
 *
 * 配置读取：SharedPreferences(gateway_config)
 *   limits_enforced             总开关，默认 false
 *   provider_limit_<id>_rpm     每分钟请求上限，0=不限
 *   provider_limit_<id>_conc    并发上限，0=不限
 */
object ProviderRateLimiter {

    private val inflight = ConcurrentHashMap<Long, AtomicLong>()
    private val minWindow = ConcurrentHashMap<Long, LongArray>()   // 环形 60 分钟窗
    private val lastMin = ConcurrentHashMap<Long, Long>()

    /** 总开关（默认 false = 完全不限） */
    fun enforced(): Boolean = GatewayForegroundService.getLimitsEnforced()

    private fun rpmLimitOf(providerId: Long): Int =
        GatewayForegroundService.getProviderRpmLimit(providerId)

    private fun concLimitOf(providerId: Long): Int =
        GatewayForegroundService.getProviderConcurrencyLimit(providerId)

    private fun rollMinute(providerId: Long) {
        val nowMin = System.currentTimeMillis() / 60_000L
        val prev = lastMin.getOrPut(providerId) { nowMin }
        if (nowMin != prev) {
            val diff = ((nowMin - prev) % 60L).toInt().coerceIn(0, 59)
            val arr = minWindow.getOrPut(providerId) { LongArray(60) }
            for (i in 0 until diff) {
                arr[((prev + 1 + i) % 60L).toInt()] = 0
            }
            lastMin[providerId] = nowMin
        }
    }

    private fun rpmInWindow(providerId: Long): Long {
        rollMinute(providerId)
        val arr = minWindow.getOrPut(providerId) { LongArray(60) }
        val nowMin = System.currentTimeMillis() / 60_000L
        var sum = 0L
        for (i in 0 until 60) {
            sum += arr[(((nowMin - i) % 60L + 60L) % 60L).toInt()]
        }
        return sum
    }

    private fun rpmInc(providerId: Long) {
        rollMinute(providerId)
        val arr = minWindow.getOrPut(providerId) { LongArray(60) }
        val nowMin = System.currentTimeMillis() / 60_000L
        arr[(nowMin % 60L).toInt()]++
    }

    /**
     * 申请一个调用名额（排队等待）。
     *
     * @return null = 已放行（调用方必须在结束后调用 releaseProvider）；
     *         非 null = 排队超时的原因文案
     */
    suspend fun acquireProviderAwait(
        providerId: Long,
        maxWaitMs: Long = 25_000L
    ): String? {
        if (!enforced()) return null
        val rpmLimit = rpmLimitOf(providerId)
        val concLimit = concLimitOf(providerId)
        if (rpmLimit <= 0 && concLimit <= 0) return null

        val deadline = System.currentTimeMillis() + maxWaitMs.coerceAtLeast(0L)
        var queued = false
        while (true) {
            val rpmFull = rpmLimit > 0 && rpmInWindow(providerId) >= rpmLimit
            if (!rpmFull) {
                if (concLimit <= 0) {
                    if (rpmLimit > 0) rpmInc(providerId)
                    if (queued) GatewayForegroundService.addDebugLog(" ProviderRateLimiter P$providerId 排队结束，已放行（RPM 名额空出）")
                    return null
                }
                // 并发名额：CAS 抢占
                val cur = inflight.getOrPut(providerId) { AtomicLong(0) }
                var acquired = false
                while (true) {
                    val now = cur.get()
                    if (now >= concLimit) break
                    if (cur.compareAndSet(now, now + 1)) {
                        acquired = true
                        break
                    }
                }
                if (acquired) {
                    if (rpmLimit > 0) rpmInc(providerId)
                    if (queued) GatewayForegroundService.addDebugLog(" ProviderRateLimiter P$providerId 排队结束，已拿到并发名额（${cur.get()}/$concLimit）")
                    return null
                }
            }
            if (System.currentTimeMillis() >= deadline) {
                return if (rpmLimit > 0 && rpmInWindow(providerId) >= rpmLimit)
                    "服务商每分钟请求数已达上限（$rpmLimit 次），排队 ${maxWaitMs / 1000}s 仍未空出"
                else
                    "服务商并发已达上限（$concLimit 个），排队 ${maxWaitMs / 1000}s 仍未空出"
            }
            if (!queued) {
                queued = true
                GatewayForegroundService.addDebugLog(" ProviderRateLimiter P$providerId 达上限（rpm=$rpmLimit 并发=$concLimit）→ 排队等待，最多 ${maxWaitMs / 1000}s")
            }
            delay(400L)
        }
    }

    /** 释放并发名额（acquireProviderAwait 返回 null 后必须调用） */
    fun releaseProvider(providerId: Long) {
        if (concLimitOf(providerId) <= 0) return
        inflight[providerId]?.let { if (it.get() > 0) it.decrementAndGet() }
    }

    /** 当前并发占用（供首页/排障展示） */
    fun inflightOf(providerId: Long): Long = inflight[providerId]?.get() ?: 0L
}