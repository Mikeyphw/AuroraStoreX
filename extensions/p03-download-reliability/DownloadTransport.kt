/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Cancels the real HTTP call on lost ownership or sustained slow-drip transfer. */
internal object DownloadTransport {
    class Stalled : IOException("Download throughput deadline exceeded")
    class OwnershipLost : IOException("Download attempt no longer owned")
    private enum class Stop { STALLED, OWNERSHIP }

    class Progress internal constructor(private val watchdog: SlowTransferWatchdog) {
        private var remaining = -1L

        @Synchronized
        fun expect(bytes: Long) {
            require(bytes >= 0L)
            remaining = bytes
        }

        @Synchronized
        fun received(bytes: Long) {
            watchdog.progress(System.nanoTime(), bytes)
            if (remaining >= 0L) remaining = (remaining - bytes).coerceAtLeast(0L)
        }

        @Synchronized
        internal fun stalled(): Boolean = watchdog.stalled(System.nanoTime(), remaining.takeIf { it >= 0L })
    }

    suspend fun <T> execute(
        client: OkHttpClient,
        request: Request,
        ownsAttempt: suspend () -> Boolean,
        windowNanos: Long = 90_000_000_000L,
        minimumBytes: Long = 64 * 1024L,
        pollMillis: Long = 1_000L,
        consume: suspend (Response, Progress) -> T
    ): T = coroutineScope {
        require(pollMillis > 0L)
        if (!ownsAttempt()) throw OwnershipLost()
        val call = client.newBuilder().readTimeout(30, TimeUnit.SECONDS).build().newCall(request)
        val progress = Progress(SlowTransferWatchdog(System.nanoTime(), windowNanos, minimumBytes))
        val stop = AtomicReference<Stop?>(null)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val monitor = launch(Dispatchers.IO) {
            try {
                while (true) {
                    delay(pollMillis)
                    val reason = when {
                        !ownsAttempt() -> Stop.OWNERSHIP
                        progress.stalled() -> Stop.STALLED
                        else -> null
                    }
                    if (reason != null) {
                        stop.compareAndSet(null, reason)
                        call.cancel()
                        break
                    }
                }
            } finally {
                if (!finished.get()) call.cancel()
            }
        }
        fun checkStop() {
            when (stop.get()) {
                Stop.OWNERSHIP -> throw OwnershipLost()
                Stop.STALLED -> throw Stalled()
                null -> Unit
            }
        }
        try {
            val result = call.execute().use { response -> consume(response, progress) }
            checkStop()
            if (!ownsAttempt()) throw OwnershipLost()
            result
        } catch (failure: IOException) {
            checkStop()
            throw failure
        } finally {
            finished.set(true)
            call.cancel()
            monitor.cancelAndJoin()
        }
    }
}
