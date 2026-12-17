/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import android.content.Context
import com.aurora.store.data.room.download.DownloadDao
import com.aurora.store.util.PackageUtil
import com.aurora.store.util.PathUtil
import com.aurora.store.util.Preferences
import com.aurora.store.util.Preferences.PREFERENCE_AUTO_DELETE
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** All cache mutation follows the worker -> package lock order; no stale Room snapshots. */
@Singleton
class DownloadCacheCleanup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: DownloadDao,
    private val ownership: DownloadInstallerOwnership
) {
    /** Caller holds the package lease, and has reconciled/deleted the exact row. */
    internal fun removeVersion(packageName: String, versionCode: Long): Boolean {
        if (!TransferPolicy.validPackage(packageName) || versionCode <= 0L) return false
        val expected = File(context.cacheDir.canonicalFile, "Downloads/$packageName/$versionCode")
        if (PathUtil.getAppDownloadDir(context, packageName, versionCode).canonicalFile != expected) return false
        return DownloadCachePolicy.remove(expected)
    }

    internal suspend fun sweep(clearAll: Boolean): Boolean = withContext(Dispatchers.IO) {
        val worker = DownloadLease.acquire(context.noBackupFilesDir) ?: return@withContext false
        worker.use {
            var complete = true
            val root = File(context.cacheDir.canonicalFile, "Downloads")
            if (PathUtil.getDownloadDirectory(context).canonicalFile != root) return@withContext false
            val packages = if (root.exists()) root.listFiles() ?: return@withContext false else emptyArray()
            val now = System.currentTimeMillis()
            val age = TimeUnit.HOURS.toMillis(6)
            // A failure to inspect sessions or rows must never be interpreted as absence.
            val sessions = context.packageManager.packageInstaller.mySessions
            for (packageDir in packages) {
                if (!TransferPolicy.validPackage(packageDir.name)) {
                    // Non-package orphans are not accessed by the validated transfer paths.
                    if (clearAll || DownloadCachePolicy.expiredTree(packageDir, now, age)) {
                        if (!DownloadCachePolicy.remove(packageDir)) complete = false
                    }
                    continue
                }
                val lease = DownloadLease.acquire(context.noBackupFilesDir, packageDir.name)
                if (lease == null) {
                    complete = false
                    continue
                }
                lease.use {
                    if (packageDir.absoluteFile != packageDir.canonicalFile) {
                        complete = false
                        return@use
                    }
                    val row = dao.findDownload(packageDir.name)
                    // For pending system sessions, including unassigned/multi-package sessions,
                    // retain all versions rather than guessing which staged bytes they consume.
                    if (ownership.owns(packageDir.name, row) || row?.status?.name in setOf("INSTALLING", "AWAITING_INSTALL")) return@use
                    val versions = packageDir.listFiles()
                    if (versions == null) {
                        if (packageDir.exists()) complete = false
                        return@use
                    }
                    for (version in versions) {
                        if (DownloadCachePolicy.retain(version.name.toLongOrNull(), row?.versionCode, row?.status?.name, clearAll)) continue
                        val empty = version.isDirectory && version.listFiles()?.isEmpty() == true
                        val autoDelete = row != null && row.status.name == "INSTALLED" && row.versionCode == version.name.toLongOrNull() &&
                            Preferences.getBoolean(context, PREFERENCE_AUTO_DELETE) &&
                            PackageUtil.isInstalled(context, row.packageName, row.versionCode)
                        if (clearAll || empty || autoDelete || DownloadCachePolicy.expiredTree(version, now, age)) {
                            if (!DownloadCachePolicy.remove(version)) complete = false
                        }
                    }
                    if (packageDir.listFiles()?.isEmpty() == true && row == null && !packageDir.delete()) complete = false
                }
            }
            // Legacy cache is obsolete, but keep it while any transfer/installer row or system
            // session might still refer to it. Never construct a relative path on absent storage.
            val rows = dao.downloads().first()
            if (sessions.isEmpty() && context.packageManager.packageInstaller.mySessions.isEmpty() && rows.none { DownloadCachePolicy.retain(it.versionCode, it.versionCode, it.status.name, false) }) {
                val old = listOfNotNull(File(context.filesDir.canonicalFile, "Downloads"), context.getExternalFilesDir(null)?.let { File(it.canonicalFile, "Downloads") })
                for (dir in old) if (!DownloadCachePolicy.remove(dir)) complete = false
            }
            complete
        }
    }
}
