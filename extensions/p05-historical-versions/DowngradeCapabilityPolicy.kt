/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

/** Conservative capability evidence, not an override of Android package-manager policy. */
internal object DowngradeCapabilityPolicy {
    fun allows(backend: DowngradeAuthorizationPolicy.Backend, api: Int, user: Int,
        debuggable: Boolean, uid: Int?, help: String, users: String,
        debugBuild: Boolean = false): Boolean {
        if (api < 26 || user != 0 || (!debuggable && !debugBuild)) return false
        if (backend == DowngradeAuthorizationPolicy.Backend.ROOT && uid != 0 ||
            backend == DowngradeAuthorizationPolicy.Backend.SHIZUKU && uid !in setOf(0, 2000)) return false
        // Require the actual install-create option and a recoverable tagged session surface.
        if (help.length > 262144 || users.length > 16384) return false
        if (!Regex("(?m)^\\s*install-create\\b").containsMatchIn(help) ||
            !Regex("(?m)^\\s*-d(?:\\s|,|:).*downgrade", RegexOption.IGNORE_CASE).containsMatchIn(help) ||
            !help.contains("--referrer") || !help.contains("--pkg")) return false
        val lines = users.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        // Any additional, partial, or unrecognizable user record is a refusal.
        return lines.size == 2 && lines[0] == "Users:" &&
            Regex("UserInfo\\{0:[^{}\\r\\n]+:[0-9a-fA-F]+} *(?:running)?").matches(lines[1])
    }
}
