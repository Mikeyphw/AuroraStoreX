/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

/** A download generation can have several install attempts, each with a distinct callback nonce. */
internal object InstallAttemptPolicy {
    enum class Phase {
        PREPARING, STAGING, COMMITTING, PENDING, SUCCEEDED, RECONCILED, FAILED, INTERRUPTED;

        val active: Boolean get() = this in setOf(PREPARING, STAGING, COMMITTING, PENDING)
    }

    fun allows(from: Phase, to: Phase): Boolean = when (from) {
        Phase.PREPARING -> to in setOf(Phase.STAGING, Phase.FAILED, Phase.INTERRUPTED)
        Phase.STAGING -> to in setOf(Phase.COMMITTING, Phase.FAILED, Phase.INTERRUPTED)
        Phase.COMMITTING -> to in setOf(Phase.PENDING, Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED)
        Phase.PENDING -> to in setOf(Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED)
        Phase.SUCCEEDED, Phase.RECONCILED, Phase.FAILED, Phase.INTERRUPTED -> false
    }

    /** Only a completed prefix followed by one unfinished child and untouched suffix is legal. */
    fun nextChild(phases: List<Phase>): Int? {
        require(phases.size <= 64)
        val first = phases.indexOfFirst { it !in setOf(Phase.SUCCEEDED, Phase.RECONCILED) }
        if (first < 0) return null
        require(phases.drop(first + 1).all { it == Phase.PREPARING })
        return first
    }

    fun validNonce(nonce: String): Boolean = nonce.matches(Regex("[0-9a-f]{32}"))

    fun validDigests(digests: String): Boolean {
        val values = digests.split(',')
        return values.size in 1..256 && values == values.sorted() &&
            values.size == values.distinct().size && values.all { it.matches(Regex("[0-9a-f]{64}")) }
    }

    fun acceptsCallback(phase: Phase, expectedSession: Int?, receivedSession: Int): Boolean =
        expectedSession != null && expectedSession >= 0 && expectedSession == receivedSession &&
            phase in setOf(Phase.COMMITTING, Phase.PENDING)
}
