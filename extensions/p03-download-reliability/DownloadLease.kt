/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/** Lock files remain in private storage; never unlink a lock that another process may hold. */
internal class DownloadLease private constructor(
    private val key: String,
    private val handle: RandomAccessFile,
    private val lock: FileLock
) : Closeable {
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        synchronized(Companion) {
            try {
                lock.release()
            } finally {
                try {
                    handle.close()
                } finally {
                    held.remove(key)
                }
            }
        }
    }

    companion object {
        private val held = HashSet<String>()

        @Synchronized
        fun acquire(root: File, name: String = "worker"): DownloadLease? {
            require(name == "worker" || TransferPolicy.validPackage(name))
            val file = File(root, "aurx-download-$name.lock")
            val key = file.canonicalPath
            // Do not open/close a second descriptor to an inode locked by this process.
            if (!held.add(key)) return null
            try {
                val handle = RandomAccessFile(file, "rw")
                try {
                    val lock = try {
                        handle.channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                    if (lock != null) return DownloadLease(key, handle, lock)
                } catch (failure: Throwable) {
                    handle.close()
                    throw failure
                }
                handle.close()
            } catch (failure: Throwable) {
                held.remove(key)
                throw failure
            }
            held.remove(key)
            return null
        }
    }
}
