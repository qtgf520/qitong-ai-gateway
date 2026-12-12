package com.qtwl.gateway.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ProviderWindowTest {
    @Test
    fun requestsExpireAfterSixtySeconds() {
        var now = 0L
        val window = ProviderWindow { now }
        fun send() = runBlocking { window.withPermit(rpm = 1, concurrency = 0, maxWaitMs = 0) { "ok" } }
        assertEquals("ok", send())
        now = 59_999
        assertThrows(IOException::class.java) { send() }
        now = 60_000
        assertEquals("ok", send())
    }

    @Test
    fun rejectionDoesNotReleaseAnotherRequestOrSpendItsQuota() = runBlocking {
        val window = ProviderWindow { 0L }
        val holding = CompletableDeferred<Unit>()
        val first = launch {
            window.withPermit(rpm = 2, concurrency = 1) {
                holding.complete(Unit)
                awaitCancellation()
            }
        }
        holding.await()
        try {
            window.withPermit(rpm = 2, concurrency = 1, maxWaitMs = 0) { error("Overbooked") }
            error("Expected queue timeout")
        } catch (_: IOException) {
            assertEquals(1, window.inflight)
        } finally {
            first.cancelAndJoin()
        }
        assertEquals(0, window.inflight)
        assertEquals("ok", window.withPermit(rpm = 2, concurrency = 1, maxWaitMs = 0) { "ok" })
    }

    @Test
    fun concurrentArrivalsCannotOverspendTheLastSlot() = runBlocking {
        val window = ProviderWindow { 0L }
        val results = List(32) {
            async(Dispatchers.Default) {
                try {
                    window.withPermit(rpm = 1, concurrency = 0, maxWaitMs = 0) { true }
                } catch (_: IOException) {
                    false
                }
            }
        }.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(0, window.inflight)
    }
}
