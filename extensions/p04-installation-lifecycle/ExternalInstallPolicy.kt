/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

/** An external activity launch is not an installation completion acknowledgement. */
internal object ExternalInstallPolicy {
    enum class Backend { NATIVE, AM, MICROG, ROOT, SHIZUKU, SERVICE;

        val privileged: Boolean get() = this == ROOT || this == SHIZUKU
    }

    enum class Phase {
        PREPARING, SUBMITTED, CANCEL_REQUESTED, RECONCILED, FAILED, CANCELLED;

        val active: Boolean get() = this in setOf(PREPARING, SUBMITTED, CANCEL_REQUESTED)
    }

    fun allows(from: Phase, to: Phase): Boolean = when (from) {
        Phase.PREPARING -> to in setOf(Phase.SUBMITTED, Phase.RECONCILED, Phase.FAILED, Phase.CANCELLED)
        Phase.SUBMITTED -> to in setOf(Phase.CANCEL_REQUESTED, Phase.RECONCILED)
        Phase.CANCEL_REQUESTED -> to == Phase.RECONCILED
        Phase.RECONCILED, Phase.FAILED, Phase.CANCELLED -> false
    }

    /** Absence of a dispatch receipt is meaningful only for backends that require one before dispatch.
     * An acknowledged pre-commit abandon is also definitive. A service result is never such proof.
     */
    fun safeToRelease(backend: Backend, step: PrivilegedInstallPolicy.Step?): Boolean =
        when (backend) {
            Backend.ROOT, Backend.SHIZUKU -> step == null || step == PrivilegedInstallPolicy.Step.ABANDONED
            Backend.SERVICE -> step == null
            else -> false
        }

    /** Exactly one unfinished step may have been authorized; never skip a failed prerequisite. */
    fun nextChild(phases: List<Phase>): Int? {
        val first = phases.indexOfFirst { it != Phase.RECONCILED }
        if (first < 0) return null
        check(phases.drop(first + 1).all { it == Phase.PREPARING })
        return first.takeIf { phases[it].active }
    }

    // Native installation cannot install a split set. External dependencies must be handled
    // by a separately qualified chain, not by silently dropping a library or opening many UIs.
    fun supported(backend: Backend, api: Int, apks: Int, libraries: Int): Boolean =
        api >= 23 && apks in 1..256 && libraries == 0 &&
            (backend != Backend.NATIVE || (api >= 24 && apks == 1)) &&
            (backend != Backend.SHIZUKU || api >= 26)
}
