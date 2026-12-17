/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedInstallTest {
    private val policy = PrivilegedInstallPolicy
    private val artifacts = listOf(PrivilegedInstallPolicy.Artifact(null, 3), PrivilegedInstallPolicy.Artifact("split", 2))

    @Test
    fun exactCommandAcknowledgementsAndOrderedWrites() = runBlocking {
        val events = mutableListOf<String>()
        val actual = mutableListOf<List<Byte>>()
        val installed = policy.install(10, artifacts, { step, id ->
            events += "$step:$id"
            true
        }, { args, writer ->
            events += args[1]
            when (args[1]) {
                "install-create" -> PrivilegedInstallPolicy.Reply(0, "Success: created install session [17]\n")
                "install-write" -> {
                    val bytes = ByteArrayOutputStream().also { checkNotNull(writer)(it) }.toByteArray()
                    actual += bytes.toList()
                    PrivilegedInstallPolicy.Reply(0, "Success: streamed ${bytes.size} bytes")
                }
                "install-commit" -> PrivilegedInstallPolicy.Reply(0, "Success")
                else -> error("Unexpected command")
            }
        }, { split, out -> out.write(if (split == null) byteArrayOf(1, 2, 3) else byteArrayOf(4, 5)) })
        assertTrue(installed)
        assertEquals(listOf(listOf<Byte>(1, 2, 3), listOf<Byte>(4, 5)), actual)
        assertEquals(listOf("CREATING:null", "install-create", "WRITING:17", "install-write", "install-write",
            "COMMITTING:17", "install-commit", "COMMIT_ACK:17"), events)
        assertFalse(policy.written(PrivilegedInstallPolicy.Reply(0, "Success: streamed 2 bytes"), 3))
        assertEquals(null, policy.session(PrivilegedInstallPolicy.Reply(0, "arbitrary [17]")))
        assertEquals(null, policy.session(PrivilegedInstallPolicy.Reply(1, "Success: created install session [17]")))
    }

    @Test
    fun failedWriteAbandonsButUncertainCommitDoesNot() = runBlocking {
        for (failWrite in listOf(true, false)) {
            val events = mutableListOf<String>()
            val result = runCatching {
                policy.install(0, artifacts, { step, _ -> events += step.name; true }, { argv, writer ->
                    events += argv[1]
                    when (argv[1]) {
                        "install-create" -> PrivilegedInstallPolicy.Reply(0, "Success: created install session [23]")
                        "install-write" -> {
                            checkNotNull(writer)(ByteArrayOutputStream())
                            PrivilegedInstallPolicy.Reply(0, "Success: streamed ${argv[3]} bytes")
                        }
                        "install-commit" -> throw IOException("Unknown outcome")
                        "install-abandon" -> PrivilegedInstallPolicy.Reply(0, "Success")
                        else -> error("Unexpected command")
                    }
                }, { _, out: OutputStream -> if (failWrite) throw IOException("Digest mismatch") else out.write(1) })
            }
            assertTrue(result.isFailure)
            assertEquals(failWrite, "install-abandon" in events)
            assertEquals(failWrite, "ABANDONED" in events)
            assertEquals(!failWrite, "install-commit" in events)
            assertFalse("COMMIT_ACK" in events)
        }
    }

    @Test
    fun refusesUnboundOrUnrecordedCommit() = runBlocking {
        for (blocked in listOf(PrivilegedInstallPolicy.Step.CREATING, PrivilegedInstallPolicy.Step.WRITING,
            PrivilegedInstallPolicy.Step.COMMITTING)) {
            val commands = mutableListOf<String>()
            assertFalse(policy.install(0, artifacts, { step, _ -> step != blocked }, { args, writer ->
                commands += args[1]
                when (args[1]) {
                    "install-create" -> PrivilegedInstallPolicy.Reply(0, "Success: created install session [9]")
                    "install-write" -> {
                        checkNotNull(writer)(ByteArrayOutputStream())
                        PrivilegedInstallPolicy.Reply(0, "Success: streamed ${args[3]} bytes")
                    }
                    else -> error("Unexpected command")
                }
            }, { _, _ -> }))
            assertFalse("install-commit" in commands)
            if (blocked == PrivilegedInstallPolicy.Step.CREATING) assertTrue(commands.isEmpty())
            if (blocked == PrivilegedInstallPolicy.Step.WRITING) assertEquals(listOf("install-create"), commands)
        }
    }
    @Test
    fun onlyExactActiveUnsealedTaggedSessionCanBeRecovered() {
        val tag = PrivilegedInstallPolicy.RecoveryTag("com.example.lib", "a".repeat(32))
        val body = """
            Active install sessions:
              Active Session 19:
                userId=10 mOriginalInstallerUid=2000 mInstallerUid=2000 createdMillis=123
                appPackageName=com.example.lib referrerUri=${tag.uri}
                mCommitted=false mSealed=false mDestroyed=false
                params.isMultiPackage=false params.isStaged=false mParentSessionId=-1
            Historical install sessions:
        """.trimIndent()
        fun recover(dump: String, id: Int? = null) = policy.recoverableSession(PrivilegedInstallPolicy.Reply(0, dump), tag, 10, 2000, id)
        assertEquals(19, recover(body))
        assertEquals(19, recover(body, 19))
        assertEquals(null, recover(body, 20))
        for ((from, to) in listOf("userId=10" to "userId=0", "mInstallerUid=2000" to "mInstallerUid=0",
            "mCommitted=false" to "mCommitted=true", "mSealed=false" to "mSealed=true", "mDestroyed=false" to "mDestroyed=true",
            "params.isMultiPackage=false" to "params.isMultiPackage=true", "params.isStaged=false" to "params.isStaged=true",
            "mParentSessionId=-1" to "mParentSessionId=42", "appPackageName=com.example.lib" to "appPackageName=com.example.other",
            "referrerUri=${tag.uri}" to "referrerUri=aurx-install:${"b".repeat(32)}", "mOriginalInstallerUid=2000" to "",
            "Active install sessions:" to "Unknown sessions:")) {
            assertEquals(null, recover(body.replace(from, to)))
        }
        assertEquals(null, recover(body.replace("Historical install sessions:", "")))
        assertEquals(null, recover(body.replace("Historical install sessions:", body.substringAfter("Active install sessions:"))))
        assertEquals(null, recover("Active install sessions:\nHistorical install sessions:\n" + body.substringAfter("Active install sessions:").substringBefore("Historical install sessions:")))
    }

}
