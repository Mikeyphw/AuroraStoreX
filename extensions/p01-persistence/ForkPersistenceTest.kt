/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.persistence

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aurora.store.data.room.AuroraDatabase
import com.aurora.store.data.room.account.AccountConverter
import com.aurora.store.data.room.download.DownloadConverter
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Uses real on-device Room, SQLite and a file-backed database across close/reopen. */
@RunWith(AndroidJUnit4::class)
class ForkPersistenceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "aurx-test-${UUID.randomUUID()}.db"
    private lateinit var database: AuroraDatabase

    private fun open(): AuroraDatabase =
        Room.databaseBuilder(context, AuroraDatabase::class.java, name)
            .openHelperFactory(ForkOpenHelperFactory)
            .addTypeConverter(DownloadConverter(Json))
            .addTypeConverter(AccountConverter())
            .addMigrations(ForkSchema.LEGACY_17_TO_16)
            .addCallback(ForkSchema.CALLBACK)
            .build()

    @Before
    fun setup() {
        database = open()
    }

    @After
    fun cleanup() {
        database.close()
        context.deleteDatabase(name)
    }

    private fun addDownload(generation: Long, version: Long = 1) {
        database.openHelper.writableDatabase.execSQL(
            """
            INSERT OR REPLACE INTO download (
                packageName, versionCode, offerType, isInstalled, displayName, iconURL,
                size, id, downloadStatus, progress, speed, timeRemaining, totalFiles,
                downloadedFiles, fileList, sharedLibs, targetSdk, downloadedAt, requiresGMS
            ) VALUES ('com.example.test', ?, 0, 0, 'test', '', 0, 0, 'QUEUED', 0, 0, 0, 0, 0, '[]', '[]', 1, ?, 0)
            """.trimIndent(),
            arrayOf(version, generation)
        )
    }

    @Test
    fun sameAttemptSurvivesReopenAndRejectsStaleCallbacks() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val first = checkNotNull(store.bind("com.example.test", 1, 100))
        val transferring = checkNotNull(store.advance(first, AttemptPhase.TRANSFERRING))
        assertNull(store.advance(first, AttemptPhase.RETIRED))
        database.close()
        database = open()
        val reopened = ForkPersistence(database)
        assertEquals(transferring, reopened.bind("com.example.test", 1, 100))
        addDownload(101, 2)
        assertNull(reopened.readLive("com.example.test"))
        assertNull(reopened.advance(transferring, AttemptPhase.VERIFY_PENDING))
        val replacement = checkNotNull(reopened.bind("com.example.test", 2, 101))
        assertTrue(replacement.generation > first.generation)
        assertNull(reopened.advance(transferring, AttemptPhase.RETIRED))
    }

    @Test
    fun concurrentClaimsAndTransitionsAreSerialized() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val one = async { store.bind("com.example.test", 1, 100) }
        val two = async { store.bind("com.example.test", 1, 100) }
        val record = checkNotNull(one.await())
        assertEquals(record, two.await())
        val left = async { store.advance(record, AttemptPhase.TRANSFERRING) }
        val right = async { store.advance(record, AttemptPhase.RETIRED) }
        assertEquals(1, listOf(left.await(), right.await()).count { it != null })
    }

    @Test
    fun cancelledUpstreamCannotAdvanceOrBecomeLive() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val first = checkNotNull(store.bind("com.example.test", 1, 100))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE download SET downloadStatus = 'CANCELLED'"
        )
        assertNull(store.advance(first, AttemptPhase.TRANSFERRING))
        assertNull(store.readLive("com.example.test"))
        assertNotNull(store.advance(first, AttemptPhase.RETIRED))
        assertNull(store.bind("com.example.test", 1, 100))
    }

    private fun createLegacy(version: Int, identity: String) {
        addDownload(100)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use { db ->
            db.execSQL(
                """
                CREATE TABLE play_delivery_evidence (
                    packageName TEXT NOT NULL PRIMARY KEY, versionCode INTEGER NOT NULL,
                    attemptGeneration INTEGER NOT NULL, accountBinding TEXT NOT NULL,
                    variant TEXT NOT NULL, state TEXT NOT NULL, verifiedApkVersion INTEGER,
                    unavailableVersion INTEGER, resolvedFileCount INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                "INSERT INTO play_delivery_evidence VALUES " +
                    "('com.example.test', 1, 100, 'opaque', 'test', 'VERIFIED_SET', 1, NULL, 1)"
            )
            if (version == 16) {
                db.execSQL(
                    "CREATE TABLE exodus_tracker (id INTEGER NOT NULL PRIMARY KEY, " +
                        "name TEXT NOT NULL, " +
                        "url TEXT NOT NULL, signature TEXT NOT NULL, date TEXT NOT NULL, categories TEXT NOT NULL)"
                )
                db.execSQL("INSERT INTO exodus_tracker VALUES (1, 'tracker', '', '', '', '')")
            }
            db.execSQL("DROP TABLE aurx_attempt")
            db.execSQL("DROP TABLE aurx_persistence_meta")
            db.execSQL(
                "UPDATE room_master_table SET identity_hash = ? WHERE id = 42",
                arrayOf(identity)
            )
            db.version = version
        }
    }

    private fun assertMigrated() {
        database = open()
        val db = database.openHelper.writableDatabase
        assertEquals(16, db.version)
        db.query("SELECT state, verifiedApkVersion FROM aurx_legacy_play_delivery_evidence").use {
            assertTrue(it.moveToFirst())
            assertEquals("VERIFIED_SET", it.getString(0))
            assertEquals(1L, it.getLong(1))
        }
        db.query("SELECT downloadedAt FROM download WHERE packageName = 'com.example.test'").use {
            assertTrue(it.moveToFirst())
            assertEquals(100L, it.getLong(0))
        }
        db.query("SELECT COUNT(*) FROM aurx_attempt").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
    }

    @Test
    fun legacy17EvidenceIsArchivedWithoutChangingCoreData() {
        createLegacy(17, "legacy17-fixture")
        assertMigrated()
    }

    @Test
    fun exactLegacy16IdentityIsRevalidatedAndMigrated() {
        createLegacy(16, ForkOpenHelperFactory.LEGACY_V16_IDENTITY)
        assertMigrated()
        database.openHelper.writableDatabase.query(
            "SELECT identity_hash FROM room_master_table WHERE id = 42"
        ).use {
            assertTrue(it.moveToFirst())
            assertEquals(ForkOpenHelperFactory.UPSTREAM_V16_IDENTITY, it.getString(0))
        }
        database.openHelper.writableDatabase.query("SELECT name FROM exodus_tracker").use {
            assertTrue(it.moveToFirst())
            assertEquals("tracker", it.getString(0))
        }
    }

    @Test
    fun unknownLegacy16IdentityIsNotRewritten() {
        createLegacy(16, "unknown-fixture")
        database = open()
        assertTrue(runCatching { database.openHelper.writableDatabase }.isFailure)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use { db ->
            db.rawQuery("SELECT state FROM play_delivery_evidence", null).use {
                assertTrue(it.moveToFirst())
                assertEquals("VERIFIED_SET", it.getString(0))
            }
        }
    }

    @Test
    fun retryAllocatesNewTupleInTheSameTransaction() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val first = checkNotNull(store.bind("com.example.test", 1, 100))
        assertNull(store.retry(first, 90))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE download SET downloadStatus = 'FAILED'"
        )
        val next = checkNotNull(store.retry(first, 90))
        assertEquals(101L, next.upstreamGeneration)
        assertTrue(next.generation > first.generation)
        assertNull(store.bind("com.example.test", 1, 100))
        assertNull(store.retry(first, 102))
        assertEquals(next, store.readLive("com.example.test"))
    }

    @Test
    fun invalidCoreSchemaCannotBeAdmittedByLegacyBridge() {
        createLegacy(16, ForkOpenHelperFactory.LEGACY_V16_IDENTITY)
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use {
            it.execSQL("DROP TABLE notification")
        }
        database = open()
        assertTrue(runCatching { database.openHelper.writableDatabase }.isFailure)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use {
            it.rawQuery("SELECT state FROM play_delivery_evidence", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("VERIFIED_SET", cursor.getString(0))
            }
        }
    }

    @Test
    fun olderOrEqualReplacementTupleCannotBeRebound() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val first = checkNotNull(store.bind("com.example.test", 1, 100))
        addDownload(101, 2)
        val next = checkNotNull(store.bind("com.example.test", 2, 101))
        addDownload(100)
        assertNull(store.bind("com.example.test", 1, 100))
        assertNull(store.advance(first, AttemptPhase.TRANSFERRING))
        addDownload(101, 3)
        assertNull(store.bind("com.example.test", 3, 101))
        assertEquals(next, store.readRecorded("com.example.test"))
    }

    @Test
    fun previouslyUnboundFailedRowCanBeRecoveredAfterReopen() = runBlocking {
        addDownload(100)
        database.openHelper.writableDatabase.execSQL(
            "UPDATE download SET downloadStatus = 'FAILED'"
        )
        database.close()
        database = open()
        val store = ForkPersistence(database)
        assertNull(store.readLive("com.example.test"))
        assertNull(store.claimRetryable("com.example.test", 1, 99))
        val claim = checkNotNull(store.claimRetryable("com.example.test", 1, 100))
        assertEquals(claim, store.claimRetryable("com.example.test", 1, 100))
        val next = checkNotNull(store.retry(claim, 90))
        assertEquals(101L, next.upstreamGeneration)
    }

    @Test
    fun atomicEnqueueCannotReplaceActiveOrInstallerOwnedRows() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val template = database.downloadDao().getDownload("com.example.test")
        val first = checkNotNull(store.bind("com.example.test", 1, 100))
        assertNull(store.enqueue(template.copy(versionCode = 2), first, 90))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE download SET downloadStatus = 'AWAITING_INSTALL'"
        )
        assertNull(store.claimRetryable("com.example.test", 1, 100))
        assertNull(store.retry(first, 90))
        assertNull(store.enqueue(template.copy(versionCode = 2), first, 90))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE download SET downloadStatus = 'FAILED'"
        )
        val next = checkNotNull(store.enqueue(template.copy(versionCode = 2), first, 90))
        assertEquals(101L, next.upstreamGeneration)
        assertEquals(2L, next.versionCode)
        assertEquals(101L, database.downloadDao().getDownload("com.example.test").downloadedAt)
        assertNull(store.enqueue(template, first, 120))
        database.downloadDao().delete("com.example.test")
        val afterDelete = checkNotNull(store.enqueue(template, next, 90))
        assertEquals(102L, afterDelete.upstreamGeneration)
    }

    @Test
    fun exhaustedGenerationRollsBackEnqueueAndRetry() = runBlocking {
        addDownload(100)
        val store = ForkPersistence(database)
        val first = checkNotNull(store.bind("com.example.test", 1, 100))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE download SET downloadStatus = 'FAILED'"
        )
        database.openHelper.writableDatabase.execSQL(
            "UPDATE aurx_persistence_meta SET last_generation = 9223372036854775807"
        )
        val template = database.downloadDao().getDownload("com.example.test")
        assertTrue(
            runCatching { store.enqueue(template.copy(versionCode = 2), first, 90) }.isFailure
        )
        assertEquals(template, database.downloadDao().getDownload("com.example.test"))
        assertTrue(runCatching { store.retry(first, 90) }.isFailure)
        assertEquals(template, database.downloadDao().getDownload("com.example.test"))
        assertEquals(first, store.readRecorded("com.example.test"))
    }

    @Test
    fun legacyExternalViewRefusesMigrationWithoutRenaming() {
        createLegacy(16, ForkOpenHelperFactory.LEGACY_V16_IDENTITY)
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use {
            it.execSQL("CREATE VIEW legacy_view AS SELECT * FROM play_delivery_evidence")
        }
        database = open()
        assertTrue(runCatching { database.openHelper.writableDatabase }.isFailure)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use {
            it.rawQuery("SELECT state FROM legacy_view", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("VERIFIED_SET", cursor.getString(0))
            }
        }
    }

    @Test
    fun incompleteNamespaceCannotResetGenerationAuthority() {
        addDownload(100)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use {
            it.execSQL("DROP TABLE aurx_persistence_meta")
        }
        database = open()
        assertTrue(runCatching { database.openHelper.writableDatabase }.isFailure)
    }

    @Test
    fun unexpectedLegacyConstraintIsNotSilentlyAccepted() {
        createLegacy(17, "legacy17-fixture")
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        ).use {
            it.execSQL("CREATE INDEX unexpected_legacy_index ON play_delivery_evidence(state)")
        }
        database = open()
        assertTrue(runCatching { database.openHelper.writableDatabase }.isFailure)
        database.close()
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(name).path,
            null,
            SQLiteDatabase.OPEN_READONLY
        ).use {
            assertEquals(17, it.version)
            it.rawQuery("SELECT state FROM play_delivery_evidence", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("VERIFIED_SET", cursor.getString(0))
            }
        }
    }
}
