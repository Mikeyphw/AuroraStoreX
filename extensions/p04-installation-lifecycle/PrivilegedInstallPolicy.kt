/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.OutputStream

/** Only exact, definitive command results authorize the next privileged side effect. */
internal object PrivilegedInstallPolicy {
    enum class Step { CREATING, WRITING, COMMITTING, COMMIT_ACK, ABANDONED, SERVICE_CALL, SERVICE_ACK, SERVICE_REJECTED }
    data class Reply(val exit: Int, val stdout: String, val stderr: String = "")
    data class Artifact(val split: String?, val bytes: Long)

    data class RecoveryTag(val packageName: String, val nonce: String) {
        init {
            require(packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+")) && packageName.length <= 255)
            require(nonce.matches(Regex("[0-9a-f]{32}")))
        }
        val uri: String get() = "aurx-install:$nonce"
        fun arguments(): List<String> = listOf("--pkg", packageName, "--referrer", uri)
    }

    /** Only an unambiguous active single-package session with our marker may be abandoned. */
    fun recoverableSession(reply: Reply, tag: RecoveryTag, user: Int, uid: Int, recordedId: Int?): Int? {
        if (reply.exit != 0 || reply.stderr.isNotBlank() || uid !in setOf(0, 2000) || user < 0 || reply.stdout.length > 2 * 1024 * 1024) return null
        val lines = reply.stdout.lineSequence().toList()
        val start = lines.indices.filter { lines[it].trim() == "Active install sessions:" }.singleOrNull() ?: return null
        val end = (start + 1 until lines.size).firstOrNull { lines[it].trim() in setOf(
            "Historical install sessions:", "Finalized install sessions:", "Orphaned install sessions:", "Legacy install sessions:") } ?: return null
        val active = lines.subList(start + 1, end).joinToString("\n")
        if (Regex("(?:^|\\s)referrerUri=" + Regex.escape(tag.uri) + "(?=\\s|$)").findAll(active).count() != 1) return null
        val header = Regex("^\\s*(?:Active )?Session ([0-9]+):\\s*$")
        val headers = (start + 1 until end).filter { header.matches(lines[it]) }
        val candidates = headers.mapIndexedNotNull { index, line ->
            val id = header.matchEntire(lines[line])?.groupValues?.get(1)?.toIntOrNull() ?: return@mapIndexedNotNull null
            val next = headers.getOrNull(index + 1) ?: end
            val body = lines.subList(line + 1, next).joinToString("\n")
            fun field(name: String): String? = Regex("(?:^|\\s)" + Regex.escape(name) + "=([^\\s]+)")
                .findAll(body).map { it.groupValues[1] }.toList().singleOrNull()
            if (field("referrerUri") != tag.uri) return@mapIndexedNotNull null
            // A matching but ambiguous or changed session must block recovery, not disappear.
            val matches = (recordedId == null || id == recordedId) && field("appPackageName") == tag.packageName &&
                field("userId") == user.toString() && field("mOriginalInstallerUid") == uid.toString() &&
                field("mInstallerUid") == uid.toString() && field("mCommitted") == "false" &&
                field("mSealed") == "false" && field("mDestroyed") == "false" &&
                field("params.isMultiPackage") == "false" && field("params.isStaged") == "false" &&
                field("mParentSessionId") == "-1"
            id to matches
        }
        // Duplicate markers, duplicate IDs, history-only matches or incomplete diagnostics are not authorization.
        val candidate = candidates.singleOrNull() ?: return null
        if (!candidate.second || headers.count { header.matchEntire(lines[it])?.groupValues?.get(1)?.toIntOrNull() == candidate.first } != 1) return null
        return candidate.first
    }

    fun allows(from: Step, to: Step): Boolean = when (from) {
        Step.CREATING -> to == Step.WRITING
        Step.WRITING -> to == Step.COMMITTING || to == Step.ABANDONED
        Step.COMMITTING -> to == Step.COMMIT_ACK
        Step.SERVICE_CALL -> to == Step.SERVICE_ACK || to == Step.SERVICE_REJECTED
        else -> false
    }

    fun session(reply: Reply): Int? = if (reply.exit == 0) {
        Regex("Success: created install session \\[(\\d+)]").matchEntire(reply.stdout.trim())
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it >= 0 }
    } else null

    fun written(reply: Reply, bytes: Long): Boolean = reply.exit == 0 &&
        reply.stdout.trim() == "Success: streamed $bytes bytes"

    fun succeeded(reply: Reply): Boolean = reply.exit == 0 && reply.stdout.trim() == "Success"

    /** persist returns only after the exact operation state has committed. Unknown commits are never retried. */
    suspend fun install(
        user: Int,
        artifacts: List<Artifact>,
        persist: suspend (Step, Int?) -> Boolean,
        command: (List<String>, ((OutputStream) -> Unit)?) -> Reply,
        writeVerified: (String?, OutputStream) -> Unit,
        recoveryTag: RecoveryTag? = null
    ): Boolean {
        require(user >= 0 && artifacts.size in 1..256 && artifacts.count { it.split == null } == 1)
        require(artifacts.map { it.split }.distinct().size == artifacts.size)
        require(artifacts.all { it.bytes in 1..8L * 1024 * 1024 * 1024 })
        val size = artifacts.sumOf { it.bytes }
        require(size <= 16L * 1024 * 1024 * 1024)
        if (!persist(Step.CREATING, null)) return false
        val create = listOf("pm", "install-create", "-i", "com.android.vending", "--user",
            user.toString(), "-r", "-S", size.toString()) + (recoveryTag?.arguments() ?: emptyList())
        val session = session(command(create, null)) ?: return false
        // If ID binding itself is uncertain, leave the creation claim for inspection.
        if (!persist(Step.WRITING, session)) return false
        var commitStarted = false
        try {
            for ((index, artifact) in artifacts.withIndex()) {
                val reply = command(listOf("pm", "install-write", "-S", artifact.bytes.toString(), session.toString(), "$index.apk", "-")) {
                    writeVerified(artifact.split, it)
                }
                check(written(reply, artifact.bytes)) { "APK write not acknowledged" }
            }
            // A suspended persistence call may commit and then throw. Do not abandon in that case.
            commitStarted = true
            if (!persist(Step.COMMITTING, session)) return false
            if (!succeeded(command(listOf("pm", "install-commit", session.toString()), null))) return false
            return persist(Step.COMMIT_ACK, session)
        } catch (failure: Exception) {
            if (!commitStarted) {
                // Only the live invocation that created and bound this session may abandon it.
                // An interruption after commit authorization is deliberately not retried.
                if (runCatching { succeeded(command(listOf("pm", "install-abandon", session.toString()), null)) }.getOrDefault(false)) {
                    persist(Step.ABANDONED, session)
                }
            }
            throw failure
        }
    }
}
