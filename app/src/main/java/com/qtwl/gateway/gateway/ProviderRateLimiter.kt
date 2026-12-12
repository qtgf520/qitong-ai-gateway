package com.qtwl.gateway.gateway

import com.qtwl.gateway.service.GatewayForegroundService
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** 每个服务商独立限流。关闭时不创建窗口，也不释放其他请求持有的名额。 */
object ProviderRateLimiter {
    private val windows = ConcurrentHashMap<Long, ProviderWindow>()

    suspend fun <T> withPermit(providerId: Long, request: suspend () -> T): T {
        if (!GatewayForegroundService.getLimitsEnforced()) return request()
        val rpm = GatewayForegroundService.getProviderRpmLimit(providerId)
        val concurrency = GatewayForegroundService.getProviderConcurrencyLimit(providerId)
        if (rpm <= 0 && concurrency <= 0) return request()

        val window = windows.computeIfAbsent(providerId) { ProviderWindow() }
        return window.withPermit(rpm, concurrency, request = request)
    }

    fun inflightOf(providerId: Long): Long = windows[providerId]?.inflight?.toLong() ?: 0L
}

/** Admission and accounting must be atomic, but network I/O and queueing never hold the lock. */
internal class ProviderWindow(private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val starts = ArrayDeque<Long>()

    @Volatile
    var inflight: Int = 0
        private set

    @Synchronized
    private fun tryAcquire(rpm: Int, concurrency: Int): Boolean {
        val now = nowMillis()
        while (starts.isNotEmpty() && now - starts.first() >= 60_000L) starts.removeFirst()
        if (rpm > 0 && starts.size >= rpm) return false
        if (concurrency > 0 && inflight >= concurrency) return false
        if (rpm > 0) starts.addLast(now)
        inflight++
        return true
    }

    suspend fun <T> withPermit(
        rpm: Int,
        concurrency: Int,
        maxWaitMs: Long = 25_000L,
        request: suspend () -> T,
    ): T {
        val start = nowMillis()
        while (!tryAcquire(rpm, concurrency)) {
            val remaining = maxWaitMs - (nowMillis() - start)
            if (remaining <= 0) throw IOException("服务商限流排队超时 (RPM=$rpm, 并发=$concurrency)")
            delay(minOf(remaining, 400L))
        }
        try {
            return request()
        } finally {
            synchronized(this) { inflight-- }
        }
    }
}
