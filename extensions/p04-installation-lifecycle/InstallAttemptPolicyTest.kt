/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import com.aurora.store.aurx.installation.InstallAttemptPolicy.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallAttemptPolicyTest {
    @Test
    fun terminalAndEarlyPhasesCannotAcceptCallbacks() {
        for (phase in Phase.entries) {
            assertEquals(phase in setOf(Phase.COMMITTING, Phase.PENDING),
                InstallAttemptPolicy.acceptsCallback(phase, 17, 17))
            assertFalse(InstallAttemptPolicy.acceptsCallback(phase, 17, 18))
            assertFalse(InstallAttemptPolicy.acceptsCallback(phase, null, 17))
            assertFalse(InstallAttemptPolicy.acceptsCallback(phase, -1, -1))
        }
    }

    @Test
    fun exhaustiveTransitions() {
        val expected = mapOf(
            Phase.PREPARING to setOf(Phase.STAGING, Phase.FAILED, Phase.INTERRUPTED),
            Phase.STAGING to setOf(Phase.COMMITTING, Phase.FAILED, Phase.INTERRUPTED),
            Phase.COMMITTING to setOf(Phase.PENDING, Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED),
            Phase.PENDING to setOf(Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED)
        )
        for (from in Phase.entries) for (to in Phase.entries) {
            assertEquals(to in expected[from].orEmpty(), InstallAttemptPolicy.allows(from, to))
        }
    }

    @Test
    fun identityIsCanonical() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertTrue(InstallAttemptPolicy.validDigests("$a,$b"))
        assertFalse(InstallAttemptPolicy.validDigests("$b,$a"))
        assertFalse(InstallAttemptPolicy.validDigests("$a,$a"))
        assertFalse(InstallAttemptPolicy.validDigests("$a,"))
        assertTrue(InstallAttemptPolicy.validNonce("f".repeat(32)))
        assertFalse(InstallAttemptPolicy.validNonce("F".repeat(32)))
    }
    @Test
    fun orderedLibraryCompletionAndRestart() {
        assertEquals(0, InstallAttemptPolicy.nextChild(listOf(Phase.PREPARING, Phase.PREPARING)))
        assertEquals(1, InstallAttemptPolicy.nextChild(listOf(Phase.SUCCEEDED, Phase.PENDING, Phase.PREPARING)))
        assertEquals(null, InstallAttemptPolicy.nextChild(listOf(Phase.SUCCEEDED, Phase.RECONCILED)))
        assertEquals(null, InstallAttemptPolicy.nextChild(emptyList()))
        assertTrue(runCatching { InstallAttemptPolicy.nextChild(listOf(Phase.PENDING, Phase.SUCCEEDED)) }.isFailure)
        assertTrue(runCatching { InstallAttemptPolicy.nextChild(listOf(Phase.STAGING, Phase.COMMITTING)) }.isFailure)
        assertTrue(runCatching { InstallAttemptPolicy.nextChild(List(65) { Phase.PREPARING }) }.isFailure)
    }

}
