/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import androidx.room.withTransaction
import com.aurora.store.aurx.persistence.AttemptPhase
import com.aurora.store.aurx.persistence.AttemptRecord
import com.aurora.store.aurx.persistence.ForkPersistence
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.AuroraDatabase
import com.aurora.store.data.room.download.Download
import javax.inject.Inject
import javax.inject.Singleton

/** Bridges the upstream Room row to the persistent fork attempt authority. */
@Singleton
class DownloadCoordinator @Inject constructor(private val database: AuroraDatabase) {
    private val persistence = ForkPersistence(database)
    private val dao = database.downloadDao()

    internal suspend fun enqueue(download: Download): Boolean = database.withTransaction {
        val existing = dao.findDownload(download.packageName)
        val expected = if (existing == null) {
            persistence.readRecorded(download.packageName)
        } else {
            val normalized = normalize(existing) ?: return@withTransaction false
            persistence.claimRetryable(normalized.packageName, normalized.versionCode, normalized.downloadedAt)
                ?: return@withTransaction false
        }
        persistence.enqueue(download, expected, System.currentTimeMillis()) != null
    }

    internal suspend fun retry(download: Download): Boolean = database.withTransaction {
        val normalized = normalize(download) ?: return@withTransaction false
        val expected = persistence.claimRetryable(normalized.packageName, normalized.versionCode, normalized.downloadedAt)
            ?: return@withTransaction false
        persistence.retry(expected, System.currentTimeMillis()) != null
    }

    private class RetryRefused : RuntimeException()

    /** Missing pending files: transition and allocate a replacement in one Room transaction. */
    internal suspend fun retryMissing(download: Download): Boolean = try {
        database.withTransaction {
            val current = dao.findDownload(download.packageName) ?: return@withTransaction false
            if (current.versionCode != download.versionCode || current.downloadedAt != download.downloadedAt ||
                current.status != download.status || current.status !in setOf(
                    DownloadStatus.COMPLETED,
                    DownloadStatus.AWAITING_INSTALL
                )
            ) return@withTransaction false
            val normalized = normalize(current) ?: return@withTransaction false
            val failed = DownloadStatus.FAILED
            if (dao.transitionAttempt(normalized.packageName, normalized.versionCode, normalized.downloadedAt,
                    normalized.status, failed) != 1
            ) throw RetryRefused()
            val expected = persistence.claimRetryable(normalized.packageName, normalized.versionCode, normalized.downloadedAt)
                ?: throw RetryRefused()
            if (persistence.retry(expected, System.currentTimeMillis()) == null) throw RetryRefused()
            true
        }
    } catch (_: RetryRefused) {
        false
    }

    /** Older standalone downloads had a zero timestamp; only normalize an exact existing row. */
    internal suspend fun normalize(download: Download): Download? = database.withTransaction {
        val current = dao.findDownload(download.packageName) ?: return@withTransaction null
        if (current.versionCode != download.versionCode || current.downloadedAt != download.downloadedAt) {
            return@withTransaction null
        }
        if (current.downloadedAt > 0) return@withTransaction current
        if (current.downloadedAt != 0L || persistence.readRecorded(current.packageName) != null) {
            return@withTransaction null
        }
        val timestamp = System.currentTimeMillis().coerceAtLeast(1L)
        if (dao.normalizeLegacyGeneration(current.packageName, current.versionCode, current.status, timestamp) != 1) {
            return@withTransaction null
        }
        dao.findDownload(current.packageName)
    }

    internal suspend fun bind(download: Download): AttemptRecord? {
        val record = persistence.bind(download.packageName, download.versionCode, download.downloadedAt) ?: return null
        return when (record.phase) {
            AttemptPhase.BOUND -> persistence.advance(record, AttemptPhase.TRANSFERRING)
            AttemptPhase.TRANSFERRING, AttemptPhase.VERIFY_PENDING -> record
            AttemptPhase.RETIRED -> null
        }
    }

    internal suspend fun live(record: AttemptRecord): Boolean = persistence.readLive(record.packageName) == record

    internal suspend fun verifying(record: AttemptRecord): AttemptRecord? =
        if (record.phase == AttemptPhase.VERIFY_PENDING && live(record)) record
        else persistence.advance(record, AttemptPhase.VERIFY_PENDING)

    internal suspend fun retire(record: AttemptRecord) {
        persistence.advance(record, AttemptPhase.RETIRED)
    }
}
