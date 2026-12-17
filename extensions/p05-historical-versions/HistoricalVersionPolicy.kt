/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

/** Exact manual requests and conservative, side-effect-free installation admission. */
internal object HistoricalVersionPolicy {
    private val digest = Regex("[0-9a-f]{64}")

    fun parse(text: String): Long? = text.takeIf {
        it.length in 1..19 && it.all { digit -> digit in '0'..'9' }
    }?.toLongOrNull()?.takeIf { it > 0 }

    enum class Request { CURRENT, RESOLVE_EXACT, INVALID }

    fun request(current: Long, requested: Long): Request = when {
        current <= 0 || requested <= 0 -> Request.INVALID
        current == requested -> Request.CURRENT
        else -> Request.RESOLVE_EXACT
    }

    enum class Admission { FRESH, REINSTALL, UPGRADE, DOWNGRADE_REQUIRES_AUTHORIZATION, SIGNER_MISMATCH, UNKNOWN }

    /** Null installedVersion means an authoritative package-not-found result, never a query error. */
    fun admit(requested: Long, requestedSigners: Set<String>, installedVersion: Long?, installedSigners: Set<String>?): Admission {
        if (requested <= 0 || requestedSigners.isEmpty() || !requestedSigners.all(digest::matches)) return Admission.UNKNOWN
        if (installedVersion == null) return if (installedSigners == null) Admission.FRESH else Admission.UNKNOWN
        if (installedVersion <= 0 || installedSigners.isNullOrEmpty() || !installedSigners.all(digest::matches)) return Admission.UNKNOWN
        if (installedSigners != requestedSigners) return Admission.SIGNER_MISMATCH
        return when {
            requested < installedVersion -> Admission.DOWNGRADE_REQUIRES_AUTHORIZATION
            requested == installedVersion -> Admission.REINSTALL
            else -> Admission.UPGRADE
        }
    }

    fun allowed(admission: Admission): Boolean = admission in setOf(Admission.FRESH, Admission.REINSTALL, Admission.UPGRADE)
}
