/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking

fun main(args: Array<String>) = runBlocking {
    if (args.firstOrNull() == "hold") {
        DownloadLease.acquire(File(args[1]), "example.app")!!.use {
            println("ready")
            System.out.flush()
            Thread.sleep(120000)
        }
        return@runBlocking
    }
    check(TransferPolicy.plan(3, 200, null, 8, null, 8, 8) == TransferPolicy.Plan(0, 8))
    check(TransferPolicy.plan(3, 206, "bytes 3-7/8", 5, "identity", 8, 8) == TransferPolicy.Plan(3, 8))
    for (range in listOf(null, "bytes 2-7/8", "bytes 3-6/8", "bytes 3-7/9", "bytes 3-7/*", "bytes 9223372036854775808-7/8")) {
        check(runCatching { TransferPolicy.plan(3, 206, range, 5, null, 8, 8) }.exceptionOrNull() is TransferPolicy.InvalidResponse)
    }
    check(runCatching { TransferPolicy.plan(0, 206, "bytes 0-7/8", 8, null, 8, 8) }.isFailure)
    check(runCatching { TransferPolicy.plan(0, 200, null, 8, "gzip", 8, 8) }.isFailure)
    check(runCatching { TransferPolicy.plan(0, 200, null, -1, null, null, 8) }.isFailure)
    check(TransferPolicy.singleHeader(emptyList()) == null)
    check(TransferPolicy.singleHeader(listOf("bytes 3-7/8")) == "bytes 3-7/8")
    check(runCatching { TransferPolicy.singleHeader(listOf("a", "a")) }.exceptionOrNull() is TransferPolicy.InvalidResponse)
    for (name in listOf("../base.apk", "foo\".apk", "foo`id`.apk", "foo${'$'}(id).apk", "foo bar.apk", "base.apk.tmp")) check(!TransferPolicy.validName(name))
    check(TransferPolicy.validName("split_config.arm64-v8a.apk"))
    val output = ByteArrayOutputStream()
    TransferPolicy.copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), output, TransferPolicy.Plan(2, 5), {}, {})
    check(output.toByteArray().contentEquals(byteArrayOf(1, 2, 3)))
    val excess = ByteArrayOutputStream()
    check(runCatching { TransferPolicy.copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), excess, TransferPolicy.Plan(0, 2), {}, {}) }.exceptionOrNull() is TransferPolicy.InvalidResponse)
    check(excess.size() == 0)
    check(runCatching { TransferPolicy.copy(ByteArrayInputStream(byteArrayOf(1)), output, TransferPolicy.Plan(0, 2), {}, {}) }.exceptionOrNull() is TransferPolicy.IncompleteResponse)
    val stopped = ByteArrayOutputStream()
    var calls = 0
    check(runCatching { TransferPolicy.copy(ByteArrayInputStream(byteArrayOf(1)), stopped, TransferPolicy.Plan(0, 1), { if (++calls == 2) error("stop") }, {}) }.isFailure)
    check(stopped.size() == 0)
    println("PASS range validation, bounded copy, short body, cancellation")
    val root = kotlin.io.path.createTempDirectory().toFile()
    try {
        val lease = DownloadLease.acquire(root, "example.app")!!
        check(DownloadLease.acquire(root, "example.app") == null)
        lease.close()
        val current = DownloadLease.acquire(root, "example.app")!!
        lease.close()
        check(DownloadLease.acquire(root, "example.app") == null)
        current.close()
        val child = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath, "-cp", System.getProperty("java.class.path"), "com.aurora.store.aurx.download.TransferJvmProbeKt", "hold", root.absolutePath).redirectErrorStream(true).start()
        try {
            check(child.inputStream.bufferedReader().readLine() == "ready")
            check(DownloadLease.acquire(root, "example.app") == null)
        } finally {
            child.destroyForcibly().waitFor()
        }
        DownloadLease.acquire(root, "example.app")!!.close()
        println("PASS duplicate close, cross-process exclusion and abrupt exit recovery")
    } finally {
        root.deleteRecursively()
    }
}
