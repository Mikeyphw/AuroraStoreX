/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

fun main() {
    val a = setOf("a".repeat(64))
    val b = setOf("b".repeat(64))
    val multi = a + b
    val p = HistoricalVersionPolicy
    val invalid = listOf("", "0", "-1", "+1", " 1", "1 ", "1 2", "1.0", "9223372036854775808", "١", "１２", "0".repeat(20))
    invalid.forEach { check(p.parse(it) == null) }
    for (version in listOf(1L, 2147483648L, Long.MAX_VALUE)) check(p.parse(version.toString()) == version)
    var cases = 0
    for (current in listOf(-1L, 0L, 1L, 2L, Long.MAX_VALUE)) for (requested in listOf(-1L, 0L, 1L, 2L, Long.MAX_VALUE)) {
        val expected = when {
            current <= 0 || requested <= 0 -> HistoricalVersionPolicy.Request.INVALID
            current == requested -> HistoricalVersionPolicy.Request.CURRENT
            else -> HistoricalVersionPolicy.Request.RESOLVE_EXACT
        }
        check(p.request(current,requested) == expected); cases++
    }
    val sets = listOf(emptySet(), a, b, multi, setOf("bad"))
    var admissionCases = 0
    for (requested in listOf(0L,1L,2L,Long.MAX_VALUE)) for (installed in listOf(null,0L,1L,2L,Long.MAX_VALUE)) for (candidate in sets) for (existing in listOf(null)+sets) {
        val expected = when {
            requested <= 0 || candidate.isEmpty() || candidate.any { it.length != 64 } -> HistoricalVersionPolicy.Admission.UNKNOWN
            installed == null -> if (existing == null) HistoricalVersionPolicy.Admission.FRESH else HistoricalVersionPolicy.Admission.UNKNOWN
            installed <= 0 || existing.isNullOrEmpty() || existing.any { it.length != 64 } -> HistoricalVersionPolicy.Admission.UNKNOWN
            candidate != existing -> HistoricalVersionPolicy.Admission.SIGNER_MISMATCH
            requested < installed -> HistoricalVersionPolicy.Admission.DOWNGRADE_REQUIRES_AUTHORIZATION
            requested == installed -> HistoricalVersionPolicy.Admission.REINSTALL
            else -> HistoricalVersionPolicy.Admission.UPGRADE
        }
        val result = p.admit(requested,candidate,installed,existing)
        check(result == expected)
        check(p.allowed(result) == (expected in setOf(HistoricalVersionPolicy.Admission.FRESH,HistoricalVersionPolicy.Admission.REINSTALL,HistoricalVersionPolicy.Admission.UPGRADE)))
        admissionCases++
    }
    println("PASS: ${invalid.size+3} version input cases, $cases exact request cases, $admissionCases installed admission cases")
}
