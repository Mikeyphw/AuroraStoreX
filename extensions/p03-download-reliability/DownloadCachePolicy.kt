/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.File

internal object DownloadCachePolicy {
    private val protected = setOf(
        "QUEUED", "PURCHASING", "DOWNLOADING", "VERIFYING", "COMPLETED",
        "AWAITING_INSTALL", "INSTALLING"
    )

    fun retain(version: Long?, rowVersion: Long?, status: String?, clearAll: Boolean): Boolean =
        rowVersion != null && version == rowVersion && (clearAll || status in protected)

    fun expired(lastModified: Long, now: Long, maxAge: Long): Boolean =
        lastModified > 0 && now >= lastModified && now - lastModified > maxAge

    /** A directory mtime alone is not updated when an existing partial grows. */
    fun expiredTree(file: File, now: Long, maxAge: Long): Boolean {
        val pending = java.util.ArrayDeque<File>()
        pending.add(file)
        var visited = 0
        while (pending.isNotEmpty()) {
            val next = pending.removeLast()
            if (++visited > 65_536 || !next.isAbsolute || next.absoluteFile != next.canonicalFile ||
                !expired(next.lastModified(), now, maxAge)
            ) return false
            if (next.isDirectory) {
                val children = next.listFiles() ?: return false
                if (children.size > 65_536 - pending.size - visited) return false
                children.forEach { pending.add(it) }
            } else if (!next.isFile) return false
        }
        return true
    }

    /** Same APK suffix used by InstallerBase; reject aliases and stale APKs before handoff. */
    fun apkInventory(directory: File, expected: Set<String>, prune: Boolean = false): Boolean {
        if (!directory.isAbsolute || directory.absoluteFile != directory.canonicalFile ||
            !directory.isDirectory || expected.isEmpty() || expected.any { !TransferPolicy.validName(it) || !it.endsWith(".apk") }
        ) return false
        val entries = directory.listFiles() ?: return false
        val apks = entries.filter { it.name.endsWith(".apk", ignoreCase = true) }
        if (apks.any { it.absoluteFile != it.canonicalFile || !it.isFile }) return false
        val actual = HashSet<String>()
        for (file in apks) {
            if (file.name !in expected) {
                if (!prune || !file.delete()) return false
            } else {
                actual.add(file.name)
            }
        }
        // During transfer preparation, expected files may not have been downloaded yet.
        return prune || actual == expected
    }

    /** Delete only the exact tree, refusing traversal through aliases or inaccessible directories. */
    fun remove(file: File): Boolean {
        if (!file.isAbsolute || file.absoluteFile != file.canonicalFile) return false
        if (!file.exists()) return true
        if (file.isDirectory) {
            val children = file.listFiles() ?: return false
            for (child in children) {
                if (!remove(child)) return false
            }
        }
        return file.delete()
    }
}
