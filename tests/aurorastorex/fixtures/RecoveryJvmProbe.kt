/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val watchdog = SlowTransferWatchdog(0, 100, 64)
    watchdog.progress(10, 1)
    watchdog.progress(90, 1)
    check(!watchdog.stalled(99, 200))
    check(watchdog.stalled(100, 200))
    val good = SlowTransferWatchdog(0, 100, 64)
    good.progress(90, 64)
    check(!good.stalled(100, 200))
    check(!good.stalled(150, 200))
    check(good.stalled(190, 200))
    val near = SlowTransferWatchdog(0, 100, 64)
    near.progress(90, 3)
    check(near.stalled(100, 2)) // three bytes are not the five-byte window target
    val completed = SlowTransferWatchdog(0, 100, 64)
    completed.progress(90, 5)
    check(!completed.stalled(100, 0))
    check(completed.stalled(190, 0))
    val shrinking = SlowTransferWatchdog(0, 100, 64)
    shrinking.progress(90, 40)
    check(shrinking.stalled(100, 24))
    val overflow = SlowTransferWatchdog(0, 100, Long.MAX_VALUE)
    overflow.progress(1, Long.MAX_VALUE)
    overflow.progress(2, Long.MAX_VALUE)
    check(!overflow.stalled(100, 1))
    for (status in listOf("QUEUED", "PURCHASING", "DOWNLOADING", "VERIFYING", "COMPLETED", "AWAITING_INSTALL", "INSTALLING")) {
        check(DownloadCachePolicy.retain(7, 7, status, false))
        check(!DownloadCachePolicy.retain(8, 7, status, false))
    }
    check(!DownloadCachePolicy.retain(7, 7, "FAILED", false))
    check(DownloadCachePolicy.retain(7, 7, "FAILED", true))
    check(!DownloadCachePolicy.retain(7, null, null, true))
    check(!DownloadCachePolicy.expired(0, 200, 50))
    check(!DownloadCachePolicy.expired(201, 200, 50))
    check(DownloadCachePolicy.expired(100, 200, 50))
    val root = Files.createTempDirectory("aurx-recovery").toFile()
    try {
        val outside = File(root, "outside").apply { mkdir() }
        File(outside, "sentinel").writeText("keep")
        val cache = File(root, "cache").apply { mkdir() }
        Files.createSymbolicLink(File(cache, "alias").toPath(), outside.toPath())
        check(!DownloadCachePolicy.remove(cache))
        check(File(outside, "sentinel").readText() == "keep")
        File(cache, "alias").delete()
        val base = File(cache, "base.apk").apply { writeText("base") }
        val stale = File(cache, "stale.apk").apply { writeText("stale") }
        val uppercase = File(cache, "OLD.APK").apply { writeText("old") }
        val sidecar = File(cache, "base.apk.tmp").apply { writeText("keep") }
        check(!DownloadCachePolicy.apkInventory(cache, setOf("base.apk")))
        Files.createSymbolicLink(File(cache, "alias.apk").toPath(), File(outside, "sentinel").toPath())
        check(!DownloadCachePolicy.apkInventory(cache, setOf("base.apk"), prune = true))
        check(stale.exists() && uppercase.exists())
        File(cache, "alias.apk").delete()
        check(DownloadCachePolicy.apkInventory(cache, setOf("base.apk", "split.apk"), prune = true))
        check(base.exists() && sidecar.exists() && !stale.exists() && !uppercase.exists())
        check(!DownloadCachePolicy.apkInventory(cache, setOf("base.apk", "split.apk")))
        check(DownloadCachePolicy.apkInventory(cache, setOf("base.apk")))
        check(!DownloadCachePolicy.apkInventory(cache, setOf("BASE.APK")))
        val ordinary = File(cache, "ordinary").apply { writeText("delete") }
        val now = System.currentTimeMillis()
        val old = now - 100_000L
        check(cache.listFiles()!!.all { it.setLastModified(old) })
        check(cache.setLastModified(old))
        check(ordinary.setLastModified(now))
        check(!DownloadCachePolicy.expiredTree(cache, now, 50_000L))
        check(ordinary.setLastModified(old))
        check(DownloadCachePolicy.expiredTree(cache, now, 50_000L))
        check(DownloadCachePolicy.remove(cache))
        check(!cache.exists())
    } finally { root.deleteRecursively() }
    println("PASS watchdog windows, cache states, age and no symlink traversal")
    val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val worker = thread(isDaemon = true) {
        server.accept().use { socket ->
            val reader = socket.getInputStream().bufferedReader()
            var range = false
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.equals("Range: bytes=3-", true)) range = true
            }
            check(range)
            socket.getOutputStream().use { out ->
                out.write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 3-7/8\r\nContent-Length: 5\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(byteArrayOf(4, 5, 6, 7, 8))
                out.flush()
            }
        }
    }
    try {
        val connection = URL("http://127.0.0.1:${server.localPort}/payload").openConnection() as HttpURLConnection
        connection.setRequestProperty("Range", "bytes=3-")
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.connectTimeout = 3000
        connection.readTimeout = 3000
        val plan = TransferPolicy.plan(3, connection.responseCode, connection.getHeaderField("Content-Range"), connection.contentLengthLong, connection.contentEncoding, 8, 8)
        val output = ByteArrayOutputStream()
        connection.inputStream.use { TransferPolicy.copy(it, output, plan, {}, {}) }
        check(output.toByteArray().contentEquals(byteArrayOf(4, 5, 6, 7, 8)))
        connection.disconnect()
    } finally { server.close(); worker.join(3000) }
    println("PASS real loopback HTTP resumed body through production TransferPolicy")
}
