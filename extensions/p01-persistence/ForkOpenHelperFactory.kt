/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.persistence

import android.database.sqlite.SQLiteDatabaseCorruptException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

/** Repair only the known legacy v16 collision, using Room's own migration/validation callback. */
internal object ForkOpenHelperFactory : SupportSQLiteOpenHelper.Factory {
    const val LEGACY_V16_IDENTITY = "daa8dbc1dc7b57377b22b569846b7c85"
    const val UPSTREAM_V16_IDENTITY = "f65ba0d37b1f92e464f095e617ff09e1"

    private fun identity(db: SupportSQLiteDatabase): String? {
        val exists = db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'room_master_table'"
        ).use { it.moveToFirst() }
        if (!exists) return null
        return db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val delegate = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(delegate.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) = delegate.onConfigure(db)
            override fun onCreate(db: SupportSQLiteDatabase) = delegate.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                delegate.onUpgrade(db, oldVersion, newVersion)

            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                delegate.onDowngrade(db, oldVersion, newVersion)

            override fun onOpen(db: SupportSQLiteDatabase) {
                if (delegate.version == 16 && db.version == 16 && identity(db) == LEGACY_V16_IDENTITY) {
                    db.beginTransaction()
                    try {
                        // Re-read under the write lock in case another connection repaired it.
                        when (identity(db)) {
                            LEGACY_V16_IDENTITY -> {
                                // Reuse the registered bridge, including Room's generated schema
                                // validation and identity update; do not forge an identity hash.
                                delegate.onDowngrade(db, 17, 16)
                                check(identity(db) == UPSTREAM_V16_IDENTITY)
                            }
                            UPSTREAM_V16_IDENTITY -> Unit
                            else -> error("Unexpected database identity during legacy migration")
                        }
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
                delegate.onOpen(db)
            }

            override fun onCorruption(db: SupportSQLiteDatabase) {
                // Keep the damaged database available for explicit recovery.
                throw SQLiteDatabaseCorruptException("AuroraStoreX database corruption; automatic deletion refused")
            }
        }
        val safe = SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name)
            .callback(callback)
            .noBackupDirectory(configuration.useNoBackupDirectory)
            .allowDataLossOnRecovery(false)
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(safe)
    }
}
