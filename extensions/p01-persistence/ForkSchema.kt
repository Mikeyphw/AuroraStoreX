/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.persistence

import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aurora.store.aurx.ForkIdentity
import java.util.Locale

/** Fork schema versions are independent of the upstream Room user_version. */
internal object ForkSchema {
    const val VERSION = 1
    const val META = "aurx_persistence_meta"
    const val ATTEMPT = "aurx_attempt"
    const val LEGACY = "play_delivery_evidence"
    const val ARCHIVE = "aurx_legacy_play_delivery_evidence"

    const val CREATE_META = """
        CREATE TABLE aurx_persistence_meta (
            singleton INTEGER NOT NULL PRIMARY KEY CHECK(singleton = 1),
            owner TEXT NOT NULL CHECK(owner = 'AuroraStoreX'),
            schema_version INTEGER NOT NULL CHECK(typeof(schema_version) = 'integer' AND schema_version > 0),
            last_generation INTEGER NOT NULL CHECK(typeof(last_generation) = 'integer' AND last_generation >= 0)
        )
    """

    const val CREATE_ATTEMPT = """
        CREATE TABLE aurx_attempt (
            package_name TEXT NOT NULL PRIMARY KEY CHECK(typeof(package_name) = 'text' AND length(package_name) BETWEEN 1 AND 255),
            version_code INTEGER NOT NULL CHECK(typeof(version_code) = 'integer' AND version_code > 0),
            upstream_generation INTEGER NOT NULL CHECK(typeof(upstream_generation) = 'integer' AND upstream_generation > 0),
            generation INTEGER NOT NULL UNIQUE CHECK(typeof(generation) = 'integer' AND generation > 0),
            revision INTEGER NOT NULL CHECK(typeof(revision) = 'integer' AND revision >= 0),
            phase TEXT NOT NULL CHECK(phase IN ('BOUND', 'TRANSFERRING', 'VERIFY_PENDING', 'RETIRED'))
        )
    """

    private data class Column(val name: String, val type: String, val notNull: Boolean, val pk: Int)

    private val legacyColumns = listOf(
        Column("packageName", "TEXT", true, 1),
        Column("versionCode", "INTEGER", true, 0),
        Column("attemptGeneration", "INTEGER", true, 0),
        Column("accountBinding", "TEXT", true, 0),
        Column("variant", "TEXT", true, 0),
        Column("state", "TEXT", true, 0),
        Column("verifiedApkVersion", "INTEGER", false, 0),
        Column("unavailableVersion", "INTEGER", false, 0),
        Column("resolvedFileCount", "INTEGER", true, 0)
    )

    private fun definition(db: SupportSQLiteDatabase, name: String): String? = db.query(
        "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?",
        arrayOf(name)
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun occupied(db: SupportSQLiteDatabase, name: String): Boolean = db.query(
        "SELECT 1 FROM sqlite_master WHERE name = ? COLLATE NOCASE",
        arrayOf(name)
    ).use { it.moveToFirst() }

    private fun normalized(sql: String): String = sql.trim().replace(Regex("\\s+"), " ")

    // Both known Room entity declarations use the same columns and table-level primary key.
    // Also accept SQLite's equivalent inline primary key form used by older local fixtures.
    private fun legacySql(sql: String): String = normalized(sql)
        .lowercase(Locale.ROOT)
        .replace(Regex("[`\"]"), "")
        .replace("create table if not exists ", "create table ")
        .replace(Regex("\\s*([(),])\\s*"), "$1")

    private fun checkLegacy(db: SupportSQLiteDatabase, table: String) {
        check(table == LEGACY || table == ARCHIVE)
        val actual = checkNotNull(definition(db, table)) { "Unknown legacy evidence object" }
        val fields = "packageName TEXT NOT NULL, versionCode INTEGER NOT NULL, " +
            "attemptGeneration INTEGER NOT NULL, accountBinding TEXT NOT NULL, variant TEXT NOT NULL, " +
            "state TEXT NOT NULL, verifiedApkVersion INTEGER, unavailableVersion INTEGER, resolvedFileCount INTEGER NOT NULL"
        val tableKey = "CREATE TABLE $table ($fields, PRIMARY KEY(packageName))"
        val inlineKey = "CREATE TABLE $table (${fields.replace("packageName TEXT NOT NULL", "packageName TEXT NOT NULL PRIMARY KEY")})"
        check(legacySql(actual) in setOf(legacySql(tableKey), legacySql(inlineKey))) {
            "Unrecognized legacy evidence definition"
        }
        val columns = db.query("PRAGMA table_info(`$table`)").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        Column(cursor.getString(1), cursor.getString(2), cursor.getInt(3) == 1, cursor.getInt(5))
                    )
                }
            }
        }
        check(columns == legacyColumns) { "Unrecognized legacy evidence schema" }
        check(!db.query("PRAGMA foreign_key_list(`$table`)").use { it.moveToFirst() })
        check(!db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'index' AND tbl_name = ? AND sql IS NOT NULL",
            arrayOf(table)
        ).use { it.moveToFirst() }) { "Unexpected legacy evidence index" }
        check(!db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND tbl_name = ?",
            arrayOf(table)
        ).use { it.moveToFirst() }) { "Unexpected legacy evidence trigger" }
    }

    /** Preserve all historical bytes in place; never reclassify legacy evidence as live proof. */
    private fun archiveLegacy(db: SupportSQLiteDatabase) {
        checkLegacy(db, LEGACY)
        check(!occupied(db, ARCHIVE)) { "Legacy archive destination already exists" }
        // Renaming a table can rewrite foreign keys, views and triggers belonging to other
        // objects on newer SQLite releases. None are part of the admitted legacy entity.
        check(!db.query(
            "SELECT 1 FROM sqlite_master WHERE tbl_name <> ? AND instr(lower(sql), ?) > 0",
            arrayOf(LEGACY, LEGACY)
        ).use { it.moveToFirst() }) { "Legacy evidence has external schema dependencies" }
        db.execSQL("ALTER TABLE play_delivery_evidence RENAME TO aurx_legacy_play_delivery_evidence")
        checkLegacy(db, ARCHIVE)
    }

    /** Room owns the surrounding transaction and validates its complete v16 entity schema. */
    val LEGACY_17_TO_16 = object : Migration(17, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            check(db.inTransaction()) { "Legacy migration must be atomic" }
            check(!occupied(db, META) && !occupied(db, ATTEMPT) && !occupied(db, ARCHIVE)) {
                "Legacy migration overlaps existing fork storage"
            }
            // Establish the namespace before archiving, within Room's migration transaction.
            ensure(db, legacyMigration = true)
            archiveLegacy(db)
        }
    }

    /** No destructive fallback. Unknown or partially created namespaces are refused. */
    private fun ensure(db: SupportSQLiteDatabase, legacyMigration: Boolean = false) {
        check(db.inTransaction())
        check(legacyMigration || !occupied(db, LEGACY)) { "Unmigrated legacy evidence namespace" }
        if (!occupied(db, META)) {
            check(!occupied(db, ATTEMPT) && !occupied(db, ARCHIVE)) { "Incomplete fork storage namespace" }
            db.execSQL(CREATE_META)
            db.execSQL(CREATE_ATTEMPT)
            db.execSQL(
                "INSERT INTO aurx_persistence_meta VALUES (1, ?, ?, 0)",
                arrayOf(ForkIdentity.STORAGE_OWNER, VERSION)
            )
        }
        check(definition(db, META)?.let(::normalized) == normalized(CREATE_META))
        check(definition(db, ATTEMPT)?.let(::normalized) == normalized(CREATE_ATTEMPT))
        db.query(
            "SELECT owner, schema_version, last_generation FROM aurx_persistence_meta WHERE singleton = 1"
        ).use {
            check(it.moveToFirst() && it.getString(0) == ForkIdentity.STORAGE_OWNER && it.getLong(1) == VERSION.toLong()) {
                "Unsupported fork persistence version"
            }
            check(it.getType(1) == android.database.Cursor.FIELD_TYPE_INTEGER)
            check(it.getType(2) == android.database.Cursor.FIELD_TYPE_INTEGER)
            val last = it.getLong(2)
            check(last >= 0 && !it.moveToNext())
            db.query("SELECT COALESCE(MAX(generation), 0) FROM aurx_attempt").use { max ->
                check(max.moveToFirst() && max.getLong(0) <= last) { "Fork generation sequence regressed" }
            }
        }
        check(!db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'trigger' AND tbl_name IN (?, ?)",
            arrayOf(META, ATTEMPT)
        ).use { it.moveToFirst() }) { "Unexpected fork persistence trigger" }
        check(!db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'index' AND tbl_name IN (?, ?) AND sql IS NOT NULL",
            arrayOf(META, ATTEMPT)
        ).use { it.moveToFirst() }) { "Unexpected fork persistence index" }
        if (occupied(db, ARCHIVE)) checkLegacy(db, ARCHIVE)
    }

    val CALLBACK = object : RoomDatabase.Callback() {
        override fun onOpen(db: SupportSQLiteDatabase) {
            super.onOpen(db)
            db.beginTransaction()
            try {
                ensure(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }
}
