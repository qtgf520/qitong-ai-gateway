package com.qtwl.gateway.utils

import android.os.Build
import java.util.concurrent.TimeUnit

/** Process.isAlive, timed waitFor and destroyForcibly were added in Android 8. */
internal fun Process.isRunningCompat(): Boolean = try {
    exitValue()
    false
} catch (_: IllegalThreadStateException) {
    true
}

internal fun Process.waitForCompat(timeout: Long, unit: TimeUnit): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return waitFor(timeout, unit)

    val timeoutNanos = unit.toNanos(timeout.coerceAtLeast(0L))
    val start = System.nanoTime()
    while (isRunningCompat()) {
        val remaining = timeoutNanos - (System.nanoTime() - start)
        if (remaining <= 0) return false
        TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(25)))
    }
    return true
}

internal fun Process.destroyForciblyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) destroyForcibly() else destroy()
}
