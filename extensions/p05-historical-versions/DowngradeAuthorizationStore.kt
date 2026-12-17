/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import android.content.Context
import android.util.AtomicFile
import com.aurora.store.aurx.download.TransferPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject
import javax.inject.Singleton

/** Private, non-backed-up durable state. Callers hold the exact package DownloadLease. */
@Singleton
class DowngradeAuthorizationStore @Inject constructor(@ApplicationContext private val context: Context) {
    private fun file(packageName: String): AtomicFile {
        require(TransferPolicy.validPackage(packageName))
        val root = File(context.noBackupFilesDir.canonicalFile, "aurx-downgrade-consent-v1")
        check((root.isDirectory || root.mkdirs()) && root.absoluteFile == root.canonicalFile)
        val path = File(root, "$packageName.bin")
        require(path.absoluteFile == path.canonicalFile)
        for (suffix in listOf(".new", ".bak")) {
            val sidecar = File(path.path + suffix)
            require(sidecar.absoluteFile == sidecar.canonicalFile)
        }
        return AtomicFile(path)
    }

    @Synchronized
    internal fun read(packageName: String): DowngradeAuthorizationPolicy.Record? {
        val atomic = file(packageName)
        val input = try { atomic.openRead() } catch (_: FileNotFoundException) {
            // Only an actually absent base and backup mean there is no record.
            check(!atomic.baseFile.exists() && !File(atomic.baseFile.path + ".bak").exists())
            return null
        }
        return DataInputStream(input).use { stream ->
            require(atomic.baseFile.length() in 1..512)
            require(stream.readUTF() == "aurx-downgrade-consent-v1")
            val record = DowngradeAuthorizationPolicy.Record(stream.readUTF(), stream.readUTF(), stream.readLong(),
                DowngradeAuthorizationPolicy.State.valueOf(stream.readUTF()), stream.readLong(), stream.readUTF())
            require(stream.read() == -1 && DowngradeAuthorizationPolicy.valid(record))
            record
        }
    }

    private fun persist(packageName: String, record: DowngradeAuthorizationPolicy.Record) {
        require(DowngradeAuthorizationPolicy.valid(record))
        val atomic = file(packageName)
        val stream = atomic.startWrite()
        try {
            val data = DataOutputStream(stream)
            data.writeUTF("aurx-downgrade-consent-v1"); data.writeUTF(record.fingerprint); data.writeUTF(record.nonce)
            data.writeLong(record.issuedAt); data.writeUTF(record.state.name); data.writeLong(record.generation); data.writeUTF(record.operationNonce)
            data.flush(); stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (failure: Throwable) {
            atomic.failWrite(stream)
            throw failure
        }
        check(read(packageName) == record) { "Downgrade consent write not verified" }
    }

    @Synchronized
    internal fun approve(challenge: DowngradeAuthorizationPolicy.Challenge, actual: DowngradeAuthorizationPolicy.Target, now: Long): Boolean {
        val record = DowngradeAuthorizationPolicy.approve(challenge, actual, now) ?: return false
        val previous = read(actual.packageName)
        // Do not resurrect a revoked/consumed challenge or supersede newer generations.
        if (previous != null && (previous.nonce == record.nonce || previous.generation > record.generation ||
                previous.issuedAt >= record.issuedAt)) return false
        persist(actual.packageName, record)
        return true
    }

    @Synchronized
    internal fun revoke(target: DowngradeAuthorizationPolicy.Target): Boolean {
        val record = DowngradeAuthorizationPolicy.revoke(read(target.packageName), target) ?: return false
        persist(target.packageName, record)
        return true
    }

    @Synchronized
    internal fun consume(target: DowngradeAuthorizationPolicy.Target, operationNonce: String, now: Long): Boolean {
        val record = DowngradeAuthorizationPolicy.consume(read(target.packageName), target, operationNonce, now) ?: return false
        persist(target.packageName, record)
        return true
    }
}
