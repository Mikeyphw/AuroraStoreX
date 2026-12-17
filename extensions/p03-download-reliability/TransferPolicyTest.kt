/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferPolicyTest {
    @Test
    fun fullAndResumedResponses() {
        assertEquals(TransferPolicy.Plan(0, 8), TransferPolicy.plan(3, 200, null, 8, null, 8, 8))
        assertEquals(TransferPolicy.Plan(3, 8), TransferPolicy.plan(3, 206, "bytes 3-7/8", 5, "identity", 8, 8))
    }

    @Test
    fun invalidResponsesRefused() {
        for (range in listOf(null, "bytes 2-7/8", "bytes 3-6/8", "bytes 3-7/9", "bytes 3-7/*")) {
            assertTrue(runCatching { TransferPolicy.plan(3, 206, range, 5, null, 8, 8) }.exceptionOrNull() is TransferPolicy.InvalidResponse)
        }
        assertTrue(runCatching { TransferPolicy.plan(0, 200, null, 8, "gzip", 8, 8) }.isFailure)
    }

    @Test
    fun exactHeadersAndSafeNames() {
        assertEquals(null, TransferPolicy.singleHeader(emptyList()))
        assertEquals("bytes 3-7/8", TransferPolicy.singleHeader(listOf("bytes 3-7/8")))
        assertTrue(runCatching { TransferPolicy.singleHeader(listOf("a", "a")) }.exceptionOrNull() is TransferPolicy.InvalidResponse)
        assertTrue(TransferPolicy.validName("split_config.arm64-v8a.apk"))
        for (name in listOf("../base.apk", "foo\".apk", "foo`id`.apk", "foo${'$'}(id).apk", "foo bar.apk")) {
            assertTrue(!TransferPolicy.validName(name))
        }
    }

    @Test
    fun fixedWatchdogWindowAndFreshPartialCache() {
        val slow = SlowTransferWatchdog(0, 100, 64)
        slow.progress(90, 40)
        assertTrue(slow.stalled(100, 24))
        val complete = SlowTransferWatchdog(0, 100, 64)
        complete.progress(90, 5)
        assertTrue(!complete.stalled(100, 0))
        val directory = java.nio.file.Files.createTempDirectory("aurx-cache-test").toFile().canonicalFile
        try {
            val base = java.io.File(directory, "base.apk").apply { writeText("base") }
            val stale = java.io.File(directory, "stale.apk").apply { writeText("stale") }
            val partial = java.io.File(directory, "base.apk.tmp").apply { writeText("partial") }
            assertTrue(!DownloadCachePolicy.apkInventory(directory, setOf("base.apk")))
            assertTrue(DownloadCachePolicy.apkInventory(directory, setOf("base.apk"), prune = true))
            assertTrue(base.exists() && partial.exists() && !stale.exists())
            val now = System.currentTimeMillis()
            val old = now - 100_000L
            assertTrue(base.setLastModified(old) && directory.setLastModified(old))
            assertTrue(partial.setLastModified(now))
            assertTrue(!DownloadCachePolicy.expiredTree(directory, now, 50_000L))
            assertTrue(partial.setLastModified(old))
            assertTrue(DownloadCachePolicy.expiredTree(directory, now, 50_000L))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun copiesOnlyBoundedBytes() = runBlocking {
        val output = ByteArrayOutputStream()
        TransferPolicy.copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), output, TransferPolicy.Plan(2, 5), {}, {})
        assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
        val excess = ByteArrayOutputStream()
        assertTrue(runCatching { TransferPolicy.copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), excess, TransferPolicy.Plan(0, 2), {}, {}) }.isFailure)
        assertEquals(0, excess.size())
        Unit
    }
}
