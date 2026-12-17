/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import com.aurora.store.aurx.installation.InstallAttemptPolicy.Phase

fun main() {
    val edges = mapOf(
        Phase.PREPARING to setOf(Phase.STAGING, Phase.FAILED, Phase.INTERRUPTED),
        Phase.STAGING to setOf(Phase.COMMITTING, Phase.FAILED, Phase.INTERRUPTED),
        Phase.COMMITTING to setOf(Phase.PENDING, Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED),
        Phase.PENDING to setOf(Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED)
    )
    for (from in Phase.entries) for (to in Phase.entries) {
        check(InstallAttemptPolicy.allows(from, to) == (to in edges[from].orEmpty()))
    }
    println("PASS: ${Phase.entries.size * Phase.entries.size} exact production transition pairs")
    for (phase in Phase.entries) {
        check(InstallAttemptPolicy.acceptsCallback(phase, 10, 10) == (phase in setOf(Phase.COMMITTING, Phase.PENDING)))
        check(!InstallAttemptPolicy.acceptsCallback(phase, 10, 11))
        check(!InstallAttemptPolicy.acceptsCallback(phase, null, 10))
        check(!InstallAttemptPolicy.acceptsCallback(phase, -1, -1))
    }
    println("PASS: ${Phase.entries.size * 4} production callback phase/session checks")
    val a = "a".repeat(64)
    val b = "b".repeat(64)
    check(InstallAttemptPolicy.validDigests(a))
    check(InstallAttemptPolicy.validDigests("$a,$b"))
    check(!InstallAttemptPolicy.validDigests("$b,$a"))
    check(!InstallAttemptPolicy.validDigests("$a,$a"))
    check(!InstallAttemptPolicy.validDigests("$a,"))
    check(!InstallAttemptPolicy.validDigests(""))
    check(InstallAttemptPolicy.validNonce("f".repeat(32)))
    check(!InstallAttemptPolicy.validNonce("F".repeat(32)))
    check(!InstallAttemptPolicy.validNonce("f".repeat(31)))
    println("PASS: canonical proof digest inventory and nonce admission")
    // Exercise the exact production ordering function for every three-child phase tuple.
    var chains = 0
    for (a in Phase.entries) for (b in Phase.entries) for (c in Phase.entries) {
        val phases = listOf(a,b,c)
        val completed = setOf(Phase.SUCCEEDED, Phase.RECONCILED)
        val first = phases.takeWhile { it in completed }.size
        val legal = first == phases.size || phases.drop(first+1).all { it == Phase.PREPARING }
        val result = runCatching { InstallAttemptPolicy.nextChild(phases) }
        check(result.isSuccess == legal)
        if (legal) check(result.getOrThrow() == first.takeIf { it < phases.size })
        chains++
    }
    println("PASS: $chains production ordered-chain phase tuples")

}
