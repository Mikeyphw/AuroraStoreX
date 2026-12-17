/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.UUID

/** Process-owned private staging. OS locks are released even after abrupt process death. */
internal object ApkStaging {
    private const val LEASE = "lease.lock"
    private val active = HashSet<File>()
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    class Lease internal constructor(
        val directory: File,
        private val handle: RandomAccessFile,
        private val lock: FileLock
    ) : Closeable {
        private var closed = false

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            release(directory, handle, lock)
        }
    }

    @Synchronized
    private fun release(directory: File, handle: RandomAccessFile, lock: FileLock) {
        try {
            remove(directory)
        } finally {
            try {
                lock.release()
            } finally {
                try {
                    handle.close()
                } finally {
                    active.remove(directory)
                }
            }
        }
    }

    /** Serialize lease creation and orphan discovery across threads and processes. */
    @Synchronized
    fun create(privateRoot: File): Lease {
        val root = File(privateRoot.canonicalFile, "aurx-apk-verification")
        check((root.isDirectory || root.mkdir() || root.isDirectory) && root.canonicalFile == root.absoluteFile)
        val mutex = File(root, "root.lock")
        check(mutex.canonicalFile == mutex.absoluteFile)
        RandomAccessFile(mutex, "rw").use { handle ->
            handle.channel.lock().use {
                root.listFiles()?.forEach { directory ->
                    if (directory !in active && uuid.matches(directory.name) && directory.isDirectory &&
                        directory.canonicalFile == directory.absoluteFile
                    ) recover(directory)
                }
                val stage = File(root, UUID.randomUUID().toString())
                check(stage.mkdir())
                val leaseFile = File(stage, LEASE)
                val lease = RandomAccessFile(leaseFile, "rw")
                try {
                    val lock = lease.channel.lock()
                    active.add(stage)
                    return Lease(stage, lease, lock)
                } catch (failure: Exception) {
                    lease.close()
                    remove(stage)
                    throw failure
                }
            }
        }
    }

    private fun recover(directory: File) {
        val file = File(directory, LEASE)
        if (file.canonicalFile != file.absoluteFile) return
        // An absent lease can only belong to an interrupted creation (root lock held).
        if (!file.exists()) {
            remove(directory)
            return
        }
        if (!file.isFile) return
        RandomAccessFile(file, "rw").use { handle ->
            val lock = try {
                handle.channel.tryLock()
            } catch (failure: OverlappingFileLockException) {
                null
            }
            if (lock != null) lock.use { remove(directory) }
        }
    }

    private fun remove(directory: File) {
        // No recursive traversal; unknown non-flat content is preserved, not followed.
        if (directory.canonicalFile != directory.absoluteFile) return
        val children = directory.listFiles() ?: return
        children.filter { it.name != LEASE && it.name.matches(Regex("[0-9]+\\.apk")) && !it.isDirectory }
            .forEach { it.delete() }
        if (directory.listFiles()?.all { it.name == LEASE } == true) {
            File(directory, LEASE).delete()
            directory.delete()
        }
    }
}
