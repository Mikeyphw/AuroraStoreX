/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.persistence

import org.junit.Test

class ForkAttemptPolicyTest {
    @Test
    fun exactTupleAdoption() = checkAdoption()

    @Test
    fun monotonicAllocationAndExhaustion() = checkAllocation()

    @Test
    fun transitionAndInstallerOwnership() = checkTransitions()

    internal companion object {
        fun checkAdoption() {
            val first = AttemptRecord("com.example.test", 1, 100, 1, 0, AttemptPhase.BOUND)
            val next = first.copy(versionCode = 2, upstreamGeneration = 101, generation = 2)
            check(ForkAttemptPolicy.adoption(null, 1, 100) == Adoption.ALLOCATE)
            check(ForkAttemptPolicy.adoption(first, 1, 100) == Adoption.REUSE)
            check(ForkAttemptPolicy.adoption(first, 2, 100) == Adoption.REFUSE)
            check(ForkAttemptPolicy.adoption(next, 1, 100) == Adoption.REFUSE)
            check(ForkAttemptPolicy.adoption(next, 2, 101) == Adoption.REUSE)
            check(ForkAttemptPolicy.adoption(next, 1, 102) == Adoption.ALLOCATE)
            check(runCatching { ForkAttemptPolicy.adoption(first, 0, 100) }.isFailure)
        }

        fun checkAllocation() {
            check(ForkAttemptPolicy.nextGeneration(0) == 1L)
            check(ForkAttemptPolicy.nextTimestamp(90, 100) == 101L)
            check(ForkAttemptPolicy.nextTimestamp(110, 100) == 110L)
            check(ForkAttemptPolicy.nextGeneration(Long.MAX_VALUE - 1) == Long.MAX_VALUE)
            check(runCatching { ForkAttemptPolicy.nextGeneration(Long.MAX_VALUE) }.isFailure)
            check(runCatching { ForkAttemptPolicy.nextGeneration(-1) }.isFailure)
            check(runCatching { ForkAttemptPolicy.nextTimestamp(0, 100) }.isFailure)
        }

        fun checkTransitions() {
            val allowed = setOf(
                AttemptPhase.BOUND to AttemptPhase.TRANSFERRING,
                AttemptPhase.BOUND to AttemptPhase.RETIRED,
                AttemptPhase.TRANSFERRING to AttemptPhase.VERIFY_PENDING,
                AttemptPhase.TRANSFERRING to AttemptPhase.RETIRED,
                AttemptPhase.VERIFY_PENDING to AttemptPhase.RETIRED
            )
            for (old in AttemptPhase.entries) {
                for (next in AttemptPhase.entries) {
                    check(ForkAttemptPolicy.mayAdvance(old, next) == ((old to next) in allowed))
                }
            }
            for (state in listOf("FAILED", "CANCELLED", "UNAVAILABLE", "COMPLETED", "INSTALLED")) {
                check(ForkAttemptPolicy.retryable(state))
            }
            for (state in listOf("QUEUED", "PURCHASING", "DOWNLOADING", "VERIFYING", "AWAITING_INSTALL", "INSTALLING", "UNKNOWN")) {
                check(!ForkAttemptPolicy.retryable(state))
            }
        }
    }
}
