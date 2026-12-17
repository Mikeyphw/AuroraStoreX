/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.persistence

/** Local bookkeeping only: a phase never authorizes installation or proves artifact integrity. */
internal enum class AttemptPhase {
    BOUND,
    TRANSFERRING,
    VERIFY_PENDING,
    RETIRED
}

internal data class AttemptRecord(
    val packageName: String,
    val versionCode: Long,
    val upstreamGeneration: Long,
    val generation: Long,
    val revision: Long,
    val phase: AttemptPhase
)

internal enum class Adoption {
    REUSE,
    ALLOCATE,
    REFUSE
}

/** Pure policy shared by the actual transaction path and JVM regression tests. */
internal object ForkAttemptPolicy {
    fun adoption(old: AttemptRecord?, versionCode: Long, timestamp: Long): Adoption {
        require(versionCode > 0 && timestamp > 0)
        if (old == null) return Adoption.ALLOCATE
        if (old.versionCode == versionCode && old.upstreamGeneration == timestamp) return Adoption.REUSE
        return if (timestamp > old.upstreamGeneration) Adoption.ALLOCATE else Adoption.REFUSE
    }

    fun nextGeneration(last: Long): Long {
        check(last >= 0 && last < Long.MAX_VALUE) { "Fork generation exhausted or invalid" }
        return last + 1
    }

    fun nextTimestamp(now: Long, floor: Long): Long {
        require(now > 0 && floor >= 0)
        return maxOf(now, nextGeneration(floor))
    }

    fun retryable(status: String): Boolean = status in setOf(
        "FAILED", "CANCELLED", "UNAVAILABLE", "COMPLETED", "INSTALLED"
    )

    fun mayAdvance(old: AttemptPhase, replacement: AttemptPhase): Boolean = when (old) {
        AttemptPhase.BOUND -> replacement in setOf(AttemptPhase.TRANSFERRING, AttemptPhase.RETIRED)
        AttemptPhase.TRANSFERRING -> replacement in setOf(AttemptPhase.VERIFY_PENDING, AttemptPhase.RETIRED)
        AttemptPhase.VERIFY_PENDING -> replacement == AttemptPhase.RETIRED
        AttemptPhase.RETIRED -> false
    }
}
