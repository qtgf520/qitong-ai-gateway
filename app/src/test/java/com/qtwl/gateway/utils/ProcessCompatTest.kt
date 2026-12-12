package com.qtwl.gateway.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class ProcessCompatTest {
    private class StubProcess(private var runningChecks: Int) : Process() {
        override fun exitValue(): Int {
            if (runningChecks-- > 0) throw IllegalThreadStateException()
            return 0
        }

        override fun destroy() { runningChecks = 0 }
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = error("Must not wait indefinitely")
    }

    @Test
    fun zeroTimeoutPollsOnceAndDoesNotStopRunningProcess() {
        val process = StubProcess(Int.MAX_VALUE)
        assertFalse(process.waitForCompat(0, TimeUnit.MILLISECONDS))
        assertTrue(process.isRunningCompat())
        process.destroyForciblyCompat()
        assertFalse(process.isRunningCompat())
        assertTrue(process.waitForCompat(0, TimeUnit.MILLISECONDS))
    }

    @Test
    fun detectsExitWithinDeadline() {
        val process = StubProcess(1)
        assertTrue(process.waitForCompat(1, TimeUnit.SECONDS))
    }

    @Test(timeout = 2000)
    fun timesOutWhenProcessIsStillRunning() {
        val process = StubProcess(Int.MAX_VALUE)
        assertFalse(process.waitForCompat(5, TimeUnit.MILLISECONDS))
        assertTrue(process.isRunningCompat())
    }
}
