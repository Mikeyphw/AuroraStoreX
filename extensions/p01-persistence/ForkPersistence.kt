/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.persistence

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.AuroraDatabase
import com.aurora.store.data.room.download.Download
import javax.inject.Inject
import javax.inject.Singleton

/** All checks and changes run on the same SQLite connection/transaction as upstream Room. */
@Singleton
internal class ForkPersistence @Inject constructor(private val database: AuroraDatabase) {
    private suspend fun <T> transaction(block: (SupportSQLiteDatabase) -> T): T =
        database.withTransaction { block(database.openHelper.writableDatabase) }

    private fun validate(packageName: String, versionCode: Long, upstreamGeneration: Long) {
        require(
            packageName.length in 1..255 &&
                packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*"))
        )
        require(versionCode > 0 && upstreamGeneration > 0)
    }

    private fun current(db: SupportSQLiteDatabase, packageName: String): AttemptRecord? = db.query(
        "SELECT version_code, upstream_generation, generation, revision, phase " +
            "FROM aurx_attempt WHERE package_name = ?",
        arrayOf(packageName)
    ).use {
        if (it.moveToFirst()) {
            AttemptRecord(
                packageName, it.getLong(0), it.getLong(1), it.getLong(2), it.getLong(3),
                AttemptPhase.valueOf(it.getString(4))
            )
        } else {
            null
        }
    }

    private fun live(
        db: SupportSQLiteDatabase,
        packageName: String,
        versionCode: Long,
        upstreamGeneration: Long
    ): Boolean = db.query(
        """
        SELECT 1 FROM download WHERE packageName = ? AND versionCode = ? AND downloadedAt = ?
        AND downloadStatus IN ('QUEUED', 'PURCHASING', 'DOWNLOADING', 'VERIFYING')
        """.trimIndent(),
        arrayOf(packageName, versionCode, upstreamGeneration)
    ).use { it.moveToFirst() }

    private data class UpstreamRow(val version: Long, val timestamp: Long, val status: String)

    private fun upstreamRow(db: SupportSQLiteDatabase, packageName: String): UpstreamRow? = db.query(
        "SELECT versionCode, downloadedAt, downloadStatus FROM download WHERE packageName = ?",
        arrayOf(packageName)
    ).use {
        if (it.moveToFirst()) UpstreamRow(it.getLong(0), it.getLong(1), it.getString(2)) else null
    }

    private fun UpstreamRow.matches(record: AttemptRecord): Boolean =
        version == record.versionCode && timestamp == record.upstreamGeneration

    private fun nextGeneration(db: SupportSQLiteDatabase): Long {
        val last = db.query("SELECT last_generation FROM aurx_persistence_meta WHERE singleton = 1").use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        val next = ForkAttemptPolicy.nextGeneration(last)
        db.execSQL("UPDATE aurx_persistence_meta SET last_generation = ? WHERE singleton = 1", arrayOf(next))
        return next
    }

    private fun allocate(
        db: SupportSQLiteDatabase,
        packageName: String,
        versionCode: Long,
        upstreamGeneration: Long
    ): AttemptRecord {
        val next = nextGeneration(db)
        db.execSQL("DELETE FROM aurx_attempt WHERE package_name = ?", arrayOf(packageName))
        db.execSQL(
            "INSERT INTO aurx_attempt VALUES (?, ?, ?, ?, 0, 'BOUND')",
            arrayOf(packageName, versionCode, upstreamGeneration, next)
        )
        return checkNotNull(current(db, packageName))
    }

    /** Existing upstream tuple adoption. Older/equal replacement timestamps are never rebound. */
    private fun adopt(db: SupportSQLiteDatabase, packageName: String, versionCode: Long, timestamp: Long): AttemptRecord? {
        val old = current(db, packageName)
        return when (ForkAttemptPolicy.adoption(old, versionCode, timestamp)) {
            Adoption.REUSE -> old
            Adoption.ALLOCATE -> allocate(db, packageName, versionCode, timestamp)
            Adoption.REFUSE -> null
        }
    }

    /** Idempotent after process death; never allocate for a stale or inactive upstream tuple. */
    suspend fun bind(packageName: String, versionCode: Long, upstreamGeneration: Long): AttemptRecord? {
        validate(packageName, versionCode, upstreamGeneration)
        return transaction { db ->
            if (!live(db, packageName, versionCode, upstreamGeneration)) return@transaction null
            adopt(db, packageName, versionCode, upstreamGeneration)?.takeUnless { it.phase == AttemptPhase.RETIRED }
        }
    }

    /** Recover the exact record for an explicit retry, even if it was never bound before failure. */
    suspend fun claimRetryable(packageName: String, versionCode: Long, upstreamGeneration: Long): AttemptRecord? {
        validate(packageName, versionCode, upstreamGeneration)
        return transaction { db ->
            val row = upstreamRow(db, packageName) ?: return@transaction null
            if (row.version != versionCode || row.timestamp != upstreamGeneration || !ForkAttemptPolicy.retryable(row.status)) {
                return@transaction null
            }
            adopt(db, packageName, versionCode, upstreamGeneration)
        }
    }

    /** Historical bookkeeping, not live authority. Needed to explicitly replace a removed row. */
    suspend fun readRecorded(packageName: String): AttemptRecord? = transaction { db -> current(db, packageName) }

    /**
     * Atomic insertion/replacement for future worker integration. The caller must supply the last
     * recorded revision, or null only for a genuinely new package. Processing/installer-owned rows
     * must first be cancelled/reconciled by their owner; this API cannot silently replace them.
     */
    suspend fun enqueue(download: Download, expected: AttemptRecord?, now: Long): AttemptRecord? {
        validate(download.packageName, download.versionCode, now)
        return database.withTransaction {
            val db = database.openHelper.writableDatabase
            val old = current(db, download.packageName)
            if (old != expected) return@withTransaction null
            val row = upstreamRow(db, download.packageName)
            if (row != null && (old == null || !row.matches(old) || !ForkAttemptPolicy.retryable(row.status))) {
                return@withTransaction null
            }
            val floor = maxOf(old?.upstreamGeneration ?: 0, row?.timestamp ?: 0)
            val timestamp = ForkAttemptPolicy.nextTimestamp(now, floor)
            database.downloadDao().insert(
                download.copy(
                    downloadedAt = timestamp,
                    status = DownloadStatus.QUEUED,
                    progress = 0,
                    speed = 0,
                    timeRemaining = 0,
                    totalFiles = 0,
                    downloadedFiles = 0
                )
            )
            check(live(db, download.packageName, download.versionCode, timestamp))
            allocate(db, download.packageName, download.versionCode, timestamp)
        }
    }

    /** Only the exact live generation and revision may advance. No stale resurrection. */
    suspend fun advance(expected: AttemptRecord, replacement: AttemptPhase): AttemptRecord? = transaction { db ->
        val old = current(db, expected.packageName)
        if (old == null || old != expected || old.phase == AttemptPhase.RETIRED) return@transaction null
        if (replacement != AttemptPhase.RETIRED &&
            !live(db, old.packageName, old.versionCode, old.upstreamGeneration)
        ) {
            return@transaction null
        }
        if (!ForkAttemptPolicy.mayAdvance(old.phase, replacement)) return@transaction null
        val revision = ForkAttemptPolicy.nextGeneration(old.revision)
        val changed = db.compileStatement(
            "UPDATE aurx_attempt SET revision = ?, phase = ? WHERE package_name = ? AND generation = ? AND revision = ?"
        ).use { statement ->
            statement.bindLong(1, revision)
            statement.bindString(2, replacement.name)
            statement.bindString(3, old.packageName)
            statement.bindLong(4, old.generation)
            statement.bindLong(5, old.revision)
            statement.executeUpdateDelete()
        }
        check(changed == 1) { "Fork revision update was not atomic" }
        current(db, old.packageName)
    }

    /**
     * Atomically allocate a new persisted upstream attempt on an explicit retry.
     * The worker integration must use this instead of reusing a timestamp/generation.
     */
    suspend fun retry(expected: AttemptRecord, now: Long): AttemptRecord? = transaction { db ->
        require(now > 0)
        val old = current(db, expected.packageName)
        if (old == null || old != expected) return@transaction null
        val timestamp = ForkAttemptPolicy.nextTimestamp(now, old.upstreamGeneration)
        val changed = db.compileStatement(
            """
            UPDATE download SET downloadedAt = ?, downloadStatus = 'QUEUED',
                progress = 0, speed = 0, timeRemaining = 0, totalFiles = 0, downloadedFiles = 0
            WHERE packageName = ? AND versionCode = ? AND downloadedAt = ?
            AND downloadStatus IN ('FAILED', 'CANCELLED', 'UNAVAILABLE', 'COMPLETED', 'INSTALLED')
            """.trimIndent()
        ).use { statement ->
            statement.bindLong(1, timestamp)
            statement.bindString(2, old.packageName)
            statement.bindLong(3, old.versionCode)
            statement.bindLong(4, old.upstreamGeneration)
            statement.executeUpdateDelete()
        }
        if (changed != 1) return@transaction null
        allocate(db, old.packageName, old.versionCode, timestamp)
    }

    suspend fun readLive(packageName: String): AttemptRecord? = transaction { db ->
        current(db, packageName)?.takeIf {
            it.phase != AttemptPhase.RETIRED && live(db, it.packageName, it.versionCode, it.upstreamGeneration)
        }
    }
}
