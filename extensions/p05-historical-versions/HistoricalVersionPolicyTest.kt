/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoricalVersionPolicyTest {
    @Test fun exactRequests() {
        val p = HistoricalVersionPolicy
        for (invalid in listOf("", "0", "-1", "+1", " 1", "1 ", "1.0", "9223372036854775808", "١")) assertNull(p.parse(invalid))
        assertEquals(Long.MAX_VALUE, p.parse(Long.MAX_VALUE.toString()))
        assertEquals(HistoricalVersionPolicy.Request.CURRENT, p.request(10, 10))
        assertEquals(HistoricalVersionPolicy.Request.RESOLVE_EXACT, p.request(10, 9))
        assertEquals(HistoricalVersionPolicy.Request.INVALID, p.request(10, 0))
    }

    @Test fun admission() {
        val p = HistoricalVersionPolicy
        val a = setOf("a".repeat(64))
        val b = setOf("b".repeat(64))
        assertEquals(HistoricalVersionPolicy.Admission.FRESH, p.admit(9, a, null, null))
        assertEquals(HistoricalVersionPolicy.Admission.DOWNGRADE_REQUIRES_AUTHORIZATION, p.admit(9, a, 10, a))
        assertEquals(HistoricalVersionPolicy.Admission.SIGNER_MISMATCH, p.admit(9, b, 10, a))
        assertEquals(HistoricalVersionPolicy.Admission.UNKNOWN, p.admit(10, a, 10, null))
        assertEquals(HistoricalVersionPolicy.Admission.REINSTALL, p.admit(10, a, 10, a))
        assertEquals(HistoricalVersionPolicy.Admission.UPGRADE, p.admit(11, a, 10, a))
        assertFalse(p.allowed(HistoricalVersionPolicy.Admission.DOWNGRADE_REQUIRES_AUTHORIZATION))
        assertTrue(p.allowed(HistoricalVersionPolicy.Admission.UPGRADE))
    }
}
