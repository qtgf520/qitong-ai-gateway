package com.qtwl.gateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 上游密钥池管理器（APP 版，对齐 Docker v1.318.9）
 *
 * ── 为什么需要它 ────────────────────────────────────────────────
 * 旧实现：一个服务商只有一个 apiKey，撞到 429（配额限流）就整条链路失败，
 * 用户看到的就是「有时候突然空白 / 通有时候不通」。
 *
 * 现在：
 *   · 服务商的 apiKey 字段支持用 , \n ; 分隔写入多把 key（OpenAI 系 key 本身不含这些字符，安全）；
 *   · **轮转**（round-robin）分配，均匀用到每一把；
 *   · **失败标记冷却**：429 → 60s（等一个配额窗口）、401/403 → 10min（需人工换 key）、
 *     402 → 5min（余额耗尽）、5xx → 30s、网络/超时 → 15s；冷却期内不再优先选它；
 *   · **同模型换 key 重试**：一次请求内依次尝试池内多把 key，全部失败才判模型失败；
 *   · 纯内存状态（进程重启重置），不写库，绝不污染配置。
 *
 * ★ 向后兼容保证：只有一把 key（无分隔符）时，candidates() 返回单元素列表，
 *   executeWithKeyRotation() 的行为与改造前的单 key + 重试完全一致。
 */
object KeyPoolManager {

    /** 单个 key 的运行态 */
    private class KeyState {
        @Volatile var cooldownUntil: Long = 0L
        @Volatile var failStreak: Int = 0
        @Volatile var lastUsedAt: Long = 0L
    }

    /** providerId → (key → state) */
    private val states = ConcurrentHashMap<Long, ConcurrentHashMap<String, KeyState>>()

    /** providerId → 轮转游标 */
    private val cursors = ConcurrentHashMap<Long, AtomicInteger>()

    /** 池内 key 解析（逗号、换行、分号分隔，去重保序） */
    fun parseKeys(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(",", "\n", ";")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    private fun stateOf(providerId: Long, key: String): KeyState =
        states.computeIfAbsent(providerId) { ConcurrentHashMap() }
            .computeIfAbsent(key) { KeyState() }

    private fun isAvailable(providerId: Long, key: String): Boolean {
        val st = stateOf(providerId, key)
        return System.currentTimeMillis() >= st.cooldownUntil
    }

    /**
     * 取本次要用的 key 列表（首元素为首选，其余为换 key 重试的备选）。
     * 已排除冷却中的 key；若全部在冷却 → 返回最早解冻的那一把，保证「不至于一个都没有」。
     */
    fun candidates(providerId: Long, rawApiKey: String?): List<String> {
        val pool = parseKeys(rawApiKey)
        // 0 把 key：返回空，调用方自行处理（原本就不带 Authorization 的场景）
        if (pool.isEmpty()) return emptyList()
        // 1 把 key：直接返回，绝不引入额外开销（向后兼容路径）
        if (pool.size == 1) return pool

        val usable = pool.filter { isAvailable(providerId, it) }
        if (usable.isEmpty()) {
            val earliest = pool.minByOrNull { stateOf(providerId, it).cooldownUntil } ?: return emptyList()
            return listOf(earliest)
        }
        val cur = cursors.computeIfAbsent(providerId) { AtomicInteger(0) }.getAndIncrement()
        val n = usable.size
        val start = ((cur % n) + n) % n
        return usable.drop(start) + usable.take(start)
    }

    /** 记录该 key 成功 → 清掉失败计数与冷却 */
    fun markSuccess(providerId: Long, key: String) {
        runCatching {
            val st = stateOf(providerId, key)
            st.failStreak = 0
            st.cooldownUntil = 0L
            st.lastUsedAt = System.currentTimeMillis()
        }
    }

    /**
     * 记录该 key 失败 → 按状态码设冷却。
     * @return 冷却秒数（0 = 不冷却）
     */
    fun markFailure(providerId: Long, key: String, httpCode: Int): Long {
        return runCatching {
            val st = stateOf(providerId, key)
            st.failStreak += 1
            st.lastUsedAt = System.currentTimeMillis()
            val cdMs = when {
                httpCode == 429 -> 60_000L                      // 配额限流：等一个 TPM 窗口
                httpCode == 401 || httpCode == 403 -> 600_000L  // 鉴权失败：需人工换 key
                httpCode == 402 -> 300_000L                     // 余额/额度耗尽
                httpCode in 500..599 -> 30_000L                 // 上游 5xx
                httpCode == 0 || httpCode < 0 -> 15_000L        // 网络/超时
                else -> 0L
            }
            if (cdMs > 0) st.cooldownUntil = System.currentTimeMillis() + cdMs
            cdMs / 1000
        }.getOrDefault(0L)
    }

    /** 池健康快照（供首页/排障展示：共几把、几把冷却中） */
    fun snapshot(providerId: Long, rawApiKey: String?): Map<String, Any> {
        val pool = parseKeys(rawApiKey)
        val now = System.currentTimeMillis()
        val cooling = pool.count { stateOf(providerId, it).cooldownUntil > now }
        return mapOf(
            "total" to pool.size,
            "cooling" to cooling,
            "available" to (pool.size - cooling)
        )
    }

    /** 清空某服务商的运行时状态（后台改了 key 内容时调用） */
    fun reset(providerId: Long) {
        states.remove(providerId)
        cursors.remove(providerId)
    }

    // ─────────────────────────────────────────────────────────────
    // 统一重试引擎：多 key 轮转 + 同 key 指数退避
    // ─────────────────────────────────────────────────────────────

    /** 指数退避等待毫秒（attempt 从 1 开始）：600ms / 1.2s / 2.4s … 上限 4s */
    private fun backoffMs(attempt: Int): Long =
        (600L shl (attempt - 1).coerceIn(0, 3)).coerceAtMost(4_000L)

    /**
     * 执行上游请求：按 key 池顺序逐个尝试，同一把 key 遇可重试状态码时指数退避重试。
     *
     * 可重试同 key：429（配额，等窗口）、5xx、网络异常
     * 立即换 key：401/403（鉴权）、402（余额）、其他 4xx
     *
     * @param maxSameKeyRetries 单把 key 的最大尝试次数
     * @param rateLimitMaxWaitMs 429 时单次最长等待（避免把客户端拖到超时）
     * @param build 用给定 key 构建请求
     * @return 成功的 Response（调用方负责 use/close），或全部失败时抛出异常（消息含最后一次上游错误体）
     */
    suspend fun executeWithKeyRotation(
        providerId: Long,
        rawApiKey: String?,
        client: OkHttpClient,
        maxSameKeyRetries: Int = 2,
        rateLimitMaxWaitMs: Long = 2_500L,
        build: (key: String) -> Request
    ): Response {
        val keys = candidates(providerId, rawApiKey)
        if (keys.isEmpty()) {
            // 无 key：仍然尝试一次（部分本地服务商如 Ollama 不需要 key）
            return withContext(Dispatchers.IO) { client.newCall(build("")).execute() }
        }
        var lastError: Exception? = null
        var lastBody: String = ""
        var lastCode: Int = 0
        for (key in keys) {
            var attempt = 0
            while (attempt < maxSameKeyRetries.coerceAtLeast(1)) {
                attempt++
                val resp: Response = try {
                    withContext(Dispatchers.IO) { client.newCall(build(key)).execute() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    lastError = e
                    markFailure(providerId, key, 0)
                    if (attempt < maxSameKeyRetries) {
                        delay(backoffMs(attempt))
                        continue
                    }
                    break // 该 key 网络不通 → 换下一把
                }
                if (resp.isSuccessful) {
                    markSuccess(providerId, key)
                    return resp
                }
                val code = resp.code
                lastCode = code
                lastBody = runCatching { resp.body?.string()?.take(300) ?: "" }.getOrDefault("")
                runCatching { resp.close() }
                markFailure(providerId, key, code)
                lastError = Exception("Upstream $code: $lastBody")

                when {
                    // 配额限流：同一把 key 等一会再试（窗口滑过后往往就能过）
                    code == 429 && attempt < maxSameKeyRetries -> {
                        delay(backoffMs(attempt).coerceAtMost(rateLimitMaxWaitMs))
                        continue
                    }
                    // 上游 5xx：同 key 快速重试
                    code in 500..599 && attempt < maxSameKeyRetries -> {
                        delay(backoffMs(attempt))
                        continue
                    }
                    // 401/403/402/其他 4xx：这把 key 废了，立刻换下一把
                    else -> break
                }
            }
        }
        throw lastError ?: Exception(
            if (lastCode != 0) "Upstream $lastCode: $lastBody" else "Request failed after key rotation"
        )
    }
}
