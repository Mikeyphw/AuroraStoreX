/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

/** Monotonic rolling throughput windows; a slow drip cannot keep a socket alive indefinitely. */
internal class SlowTransferWatchdog(
    startNanos: Long,
    private val windowNanos: Long = 90_000_000_000L,
    private val minimumBytes: Long = 64 * 1024L
) {
    private var start = startNanos
    private var bytes = 0L
    private var lastProgress = startNanos

    init {
        require(windowNanos > 0L && minimumBytes > 0L)
    }

    @Synchronized
    fun progress(now: Long, count: Long) {
        require(count > 0)
        bytes += minOf(count, minimumBytes - bytes)
        lastProgress = now
    }

    @Synchronized
    fun stalled(now: Long, remaining: Long?): Boolean {
        if (now - lastProgress >= windowNanos) return true
        if (now - start < windowNanos) return false
        // A nearly complete body is permitted to transfer fewer bytes, but its final EOF
        // is still bounded by the no-progress deadline above.
        val threshold = if (remaining == null || remaining >= minimumBytes - bytes) {
            minimumBytes
        } else {
            // Remaining alone shrinks during the window and incorrectly rewards slow drips.
            (bytes + remaining.coerceAtLeast(0L)).coerceAtLeast(1L)
        }
        if (bytes < threshold) return true
        start = now
        bytes = 0L
        return false
    }
}
