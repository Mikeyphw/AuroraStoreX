/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Drain both response pipes concurrently while writing verified bytes, with a finite deadline. */
internal object BoundedInstallerCommand {
    interface Channel {
        val stdin: OutputStream
        val stdout: InputStream
        val stderr: InputStream
        fun waitFor(): Int
        fun destroy()
    }

    fun run(channel: Channel, timeoutMillis: Long, write: ((OutputStream) -> Unit)?): PrivilegedInstallPolicy.Reply =
        runBounded(channel, timeoutMillis, 64 * 1024, write)

    fun diagnostic(channel: Channel, timeoutMillis: Long): PrivilegedInstallPolicy.Reply =
        runBounded(channel, timeoutMillis, 2 * 1024 * 1024, null)

    private fun runBounded(channel: Channel, timeoutMillis: Long, maxOutput: Int, write: ((OutputStream) -> Unit)?): PrivilegedInstallPolicy.Reply {
        require(timeoutMillis in 1..600_000)
        val failure = AtomicReference<Throwable?>()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit = AtomicReference<Int?>()
        val complete = CountDownLatch(4)
        fun start(name: String, task: () -> Unit) = Thread({
            try { task() } catch (t: Throwable) { failure.compareAndSet(null, t) } finally { complete.countDown() }
        }, name).apply { isDaemon = true; start() }
        fun drain(input: InputStream, destination: ByteArrayOutputStream) {
            input.use {
                val buffer = ByteArray(4096)
                while (true) {
                    val count = it.read(buffer)
                    if (count < 0) break
                    if (destination.size() + count > maxOutput) {
                        failure.compareAndSet(null, IOException("Installer response too large"))
                    } else destination.write(buffer, 0, count)
                }
            }
        }
        val threads = listOf(
            start("aurx-pm-out") { drain(channel.stdout, out) },
            start("aurx-pm-err") { drain(channel.stderr, err) },
            start("aurx-pm-in") { channel.stdin.use { write?.invoke(it); it.flush() } },
            start("aurx-pm-wait") { exit.set(channel.waitFor()) }
        )
        val finished = try { complete.await(timeoutMillis, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!finished) {
            // Destroy on another thread: a disconnected remote Binder itself may be blocked.
            val stop = start("aurx-pm-stop") { channel.destroy() }
            stop.join(1000L)
            threads.forEach { it.interrupt() }
            throw IOException("Installer command timed out; outcome unknown")
        }
        failure.get()?.let { throw IOException("Installer stream failed", it) }
        return PrivilegedInstallPolicy.Reply(checkNotNull(exit.get()), out.toString("UTF-8"), err.toString("UTF-8"))
    }
}
