/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.verification

/** Capabilities extracted only from a successful APK cryptographic verification. */
internal object SigningLineagePolicy {
    data class Node(val digest: String, val installedData: Boolean, val rollback: Boolean)
    data class Evidence(val active: Set<String>, val lineage: List<Node> = emptyList())
    enum class Direction { SAME, FORWARD, REVERSE, REFUSED }
    private val hash = Regex("[0-9a-f]{64}")
    private fun valid(e: Evidence): Boolean = e.active.isNotEmpty() && e.active.all(hash::matches) &&
        (e.lineage.isEmpty() || (e.active.size == 1 && e.lineage.size <= 64 &&
            e.lineage.map { it.digest }.distinct().size == e.lineage.size && e.lineage.all { hash.matches(it.digest) } &&
            e.lineage.last().digest == e.active.single()))
    private fun prefix(older: Evidence, newer: Evidence): Boolean {
        val old = older.lineage.map { it.digest }.ifEmpty { older.active.toList() }
        val new = newer.lineage.map { it.digest }
        // A one-key APK need not contain a historical lineage; an existing lineage must be an
        // exact prefix, not just have a certificate somewhere in common.
        return old.size < new.size && new.take(old.size) == old
    }
    fun direction(api: Int, installed: Evidence, candidate: Evidence): Direction {
        if (!valid(installed) || !valid(candidate)) return Direction.REFUSED
        if (installed.active == candidate.active) return Direction.SAME
        if (api < 28 || installed.active.size != 1 || candidate.active.size != 1) return Direction.REFUSED
        if (prefix(installed, candidate) && candidate.lineage.single { it.digest == installed.active.single() }.installedData)
            return Direction.FORWARD
        if (prefix(candidate, installed) && installed.lineage.single { it.digest == candidate.active.single() }.rollback)
            return Direction.REVERSE
        return Direction.REFUSED
    }
    fun permits(api: Int, installed: Evidence, candidate: Evidence, downgrade: Boolean): Boolean =
        when (direction(api, installed, candidate)) {
            Direction.SAME -> true
            Direction.FORWARD -> !downgrade
            // The original APK set must also be eligible for a later forward recovery.
            Direction.REVERSE -> downgrade && direction(api, candidate, installed) == Direction.FORWARD
            Direction.REFUSED -> false
        }
}
