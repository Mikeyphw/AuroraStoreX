/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalHandoffTest {
    @Test
    fun nativeAndExternalStateBoundaries() {
        val p = ExternalInstallPolicy
        for (api in 23..37) {
            assertEquals(api >= 24, p.supported(ExternalInstallPolicy.Backend.NATIVE, api, 1, 0))
            assertFalse(p.supported(ExternalInstallPolicy.Backend.NATIVE, api, 2, 0))
            assertTrue(p.supported(ExternalInstallPolicy.Backend.AM, api, 2, 0))
            assertTrue(p.supported(ExternalInstallPolicy.Backend.MICROG, api, 2, 0))
            assertFalse(p.supported(ExternalInstallPolicy.Backend.AM, api, 1, 1))
        }
        assertFalse(p.allows(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.FAILED))
        assertFalse(p.allows(ExternalInstallPolicy.Phase.CANCEL_REQUESTED, ExternalInstallPolicy.Phase.CANCELLED))
        assertTrue(p.allows(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.RECONCILED))
    }

    @Test
    fun recoveryRequiresBackendSpecificDispatchProof() {
        val p = ExternalInstallPolicy
        for (backend in ExternalInstallPolicy.Backend.entries) {
            for (step in listOf(null) + PrivilegedInstallPolicy.Step.entries) {
                val expected = when (backend) {
                    ExternalInstallPolicy.Backend.ROOT, ExternalInstallPolicy.Backend.SHIZUKU ->
                        step == null || step == PrivilegedInstallPolicy.Step.ABANDONED
                    ExternalInstallPolicy.Backend.SERVICE -> step == null
                    else -> false
                }
                assertEquals(expected, p.safeToRelease(backend, step))
            }
        }
    }

    @Test
    fun verifiedBundleAndNoNonceReuse() {
        val root = kotlin.io.path.createTempDirectory("aurx-handoff-").toFile()
        try {
            val data = mapOf(null to "base bytes".toByteArray(), "config.arm64" to "split bytes".toByteArray())
            val artifacts = data.map { (split, bytes) ->
                ExternalHandoffFiles.Artifact(split, bytes.size.toLong(), MessageDigest.getInstance("SHA-256")
                    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) })
            }
            val dir = File(root, "a".repeat(32))
            val bundle = ExternalHandoffFiles.materialize(dir, artifacts, true) { split, out -> out.write(data.getValue(split)) }.single()
            ZipFile(bundle).use { zip ->
                assertEquals(2, zip.size())
                assertEquals("base bytes", zip.getInputStream(zip.getEntry("base.apk")).bufferedReader().readText())
                assertEquals("split bytes", zip.getInputStream(zip.getEntry("split-1.apk")).bufferedReader().readText())
            }
            assertTrue(runCatching { ExternalHandoffFiles.materialize(dir, artifacts, true) { _, _ -> } }.isFailure)
            assertTrue(runCatching {
                ExternalHandoffFiles.materialize(File(root, "b".repeat(32)), artifacts, false) { _, out -> out.write(byteArrayOf(1)) }
            }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }
}
