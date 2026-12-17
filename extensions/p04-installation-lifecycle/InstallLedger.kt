/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.aurora.store.aurx.download.TransferPolicy
import com.aurora.store.aurx.installation.InstallAttemptPolicy.Phase
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.AuroraDatabase
import com.aurora.store.data.room.download.Download
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Independent schema, same database transaction as the upstream download status. */
@Singleton
class InstallLedger @Inject constructor(private val database: AuroraDatabase) {
    internal data class Record(
        val packageName: String,
        val version: Long,
        val generation: Long,
        val nonce: String,
        val phase: Phase,
        val session: Int?,
        val identity: String,
        val digests: String,
        val updatedAt: Long
    )

    private val dao = database.downloadDao()

    private fun ensure(db: SupportSQLiteDatabase) {
        check(db.inTransaction())
        val definition = db.query("SELECT sql FROM sqlite_master WHERE name = 'aurx_install_v1'").use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (definition == null) db.execSQL(CREATE)
        else check(definition.trim().replace(Regex("\\s+"), " ") == CREATE.trim().replace(Regex("\\s+"), " ")) {
            "Unsupported installation ledger schema"
        }
        val childDefinition = db.query("SELECT sql FROM sqlite_master WHERE name = 'aurx_install_child_v1'").use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (childDefinition == null) db.execSQL(CREATE_CHILD)
        else check(childDefinition.trim().replace(Regex("\\s+"), " ") == CREATE_CHILD.trim().replace(Regex("\\s+"), " "))
        val externalDefinition = db.query("SELECT sql FROM sqlite_master WHERE name = 'aurx_install_external_v1'").use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (externalDefinition == null) db.execSQL(CREATE_EXTERNAL)
        else {
            fun normalized(sql: String) = sql.trim().replace(Regex("\\s+"), " ")
            val old = CREATE_EXTERNAL.replace("'NATIVE','AM','MICROG','ROOT','SHIZUKU','SERVICE'", "'NATIVE','AM','MICROG'")
            if (normalized(externalDefinition) == normalized(old)) {
                // Upgrade the unpublished activity-only ledger without discarding its ownership.
                check(!db.query("SELECT 1 FROM sqlite_master WHERE tbl_name='aurx_install_external_v1' AND (type='trigger' OR (type='index' AND sql IS NOT NULL))").use { it.moveToFirst() })
                check(!db.query("SELECT 1 FROM sqlite_master WHERE name='aurx_install_external_upgrade'").use { it.moveToFirst() })
                check(!db.query("SELECT 1 FROM sqlite_master WHERE name<>'aurx_install_external_v1' AND sql IS NOT NULL AND lower(sql) LIKE '%aurx_install_external_v1%'").use { it.moveToFirst() })
                db.execSQL("ALTER TABLE aurx_install_external_v1 RENAME TO aurx_install_external_upgrade")
                db.execSQL(CREATE_EXTERNAL)
                db.execSQL("INSERT INTO aurx_install_external_v1 SELECT * FROM aurx_install_external_upgrade")
                db.execSQL("DROP TABLE aurx_install_external_upgrade")
            } else check(normalized(externalDefinition) == normalized(CREATE_EXTERNAL))
        }
        val opDefinition = db.query("SELECT sql FROM sqlite_master WHERE name = 'aurx_install_operation_v1'").use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (opDefinition == null) db.execSQL(CREATE_OPERATION)
        else check(opDefinition.trim().replace(Regex("\\s+"), " ") == CREATE_OPERATION.trim().replace(Regex("\\s+"), " "))
        val chainDefinition = db.query("SELECT sql FROM sqlite_master WHERE name='aurx_install_external_child_v1'").use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (chainDefinition == null) db.execSQL(CREATE_EXTERNAL_CHILD)
        else check(chainDefinition.trim().replace(Regex("\\s+"), " ") == CREATE_EXTERNAL_CHILD.trim().replace(Regex("\\s+"), " "))
        check(!db.query("SELECT 1 FROM sqlite_master WHERE tbl_name IN ('aurx_install_v1','aurx_install_child_v1','aurx_install_external_v1','aurx_install_operation_v1','aurx_install_external_child_v1') AND (type='trigger' OR (type='index' AND sql IS NOT NULL))").use { it.moveToFirst() })
    }

    private fun read(db: SupportSQLiteDatabase, packageName: String): Record? = db.query(
        "SELECT package_name,version_code,generation,nonce,phase,session_id,identity,digests,updated_at FROM aurx_install_v1 WHERE package_name=?",
        arrayOf(packageName)
    ).use {
        if (!it.moveToFirst()) null else Record(it.getString(0), it.getLong(1), it.getLong(2), it.getString(3),
            Phase.valueOf(it.getString(4)), if (it.isNull(5)) null else it.getInt(5), it.getString(6), it.getString(7), it.getLong(8))
    }

    internal suspend fun get(packageName: String): Record? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        read(db, packageName)
    }

    internal suspend fun records(): List<Record> = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        val names = db.query("SELECT package_name FROM aurx_install_v1 WHERE phase IN ('PREPARING','STAGING','COMMITTING','PENDING')").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        names.map { checkNotNull(read(db, it)) }
    }

    internal suspend fun managed(download: Download): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        read(db, download.packageName)?.let {
            it.version == download.versionCode && it.generation == download.downloadedAt
        } == true || readExternal(db, download.packageName)?.matches(download) == true
    }

    internal suspend fun current(record: Record): Download? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (read(db, record.packageName) != record) return@withTransaction null
        dao.findDownload(record.packageName)?.takeIf {
            it.versionCode == record.version && it.downloadedAt == record.generation
        }
    }

    internal suspend fun managedCurrent(packageName: String): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        val row = dao.findDownload(packageName) ?: return@withTransaction false
        val record = read(db, packageName)
        (record != null && record.version == row.versionCode && record.generation == row.downloadedAt) ||
            readExternal(db, packageName)?.matches(row) == true
    }

    /** Legacy events must never change a row claimed by a durable managed session. */
    internal suspend fun legacyTransition(download: Download, replacement: DownloadStatus): Int = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        val record = read(db, download.packageName)
        if ((record != null && record.version == download.versionCode && record.generation == download.downloadedAt) ||
            readExternal(db, download.packageName)?.matches(download) == true) return@withTransaction 0
        dao.transitionAttempt(download.packageName, download.versionCode, download.downloadedAt, download.status, replacement)
    }

    /** Only invoked after observing that the recorded session is absent. No replacement row is touched. */
    internal suspend fun retireOrphan(record: Record): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (read(db, record.packageName) != record || !record.phase.active) return@withTransaction false
        if (readChildren(db, record).any { it.phase in setOf(Phase.STAGING, Phase.COMMITTING, Phase.PENDING) }) return@withTransaction false
        val row = dao.findDownload(record.packageName)
        if (row != null && row.versionCode == record.version && row.downloadedAt == record.generation &&
            row.status in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) return@withTransaction false
        db.execSQL("UPDATE aurx_install_v1 SET phase='INTERRUPTED', updated_at=? WHERE package_name=? AND nonce=? AND phase=?",
            arrayOf(System.currentTimeMillis().coerceAtLeast(1L), record.packageName, record.nonce, record.phase.name))
        read(db, record.packageName)?.phase == Phase.INTERRUPTED
    }

    internal suspend fun begin(download: Download, identity: String, digests: String, children: List<ChildSpec> = emptyList()): Record? = database.withTransaction {
        require(children.size <= 64 && children.map { it.packageName }.distinct().size == children.size)
        require(children.all { it.packageName != download.packageName && TransferPolicy.validPackage(it.packageName) &&
            it.version > 0 && it.identity.matches(Regex("[0-9a-f]{64}")) && InstallAttemptPolicy.validDigests(it.digests) })
        require(TransferPolicy.validPackage(download.packageName) && download.versionCode > 0 && download.downloadedAt > 0)
        require(identity.matches(Regex("[0-9a-f]{64}")) && InstallAttemptPolicy.validDigests(digests))
        val db = database.openHelper.writableDatabase
        ensure(db)
        val old = read(db, download.packageName)
        if (readExternal(db, download.packageName)?.phase?.active == true || ownsTarget(download.packageName)) return@withTransaction null
        for (child in children) {
            if (read(db, child.packageName)?.phase?.active == true || readExternal(db, child.packageName)?.phase?.active == true ||
                ownsTarget(child.packageName)) return@withTransaction null
        }
        if (old?.phase?.active == true || (old != null && old.generation > download.downloadedAt)) return@withTransaction null
        val current = dao.findDownload(download.packageName) ?: return@withTransaction null
        if (current.versionCode != download.versionCode || current.downloadedAt != download.downloadedAt ||
            current.status !in setOf(DownloadStatus.COMPLETED, DownloadStatus.AWAITING_INSTALL)) return@withTransaction null
        val nonce = UUID.randomUUID().toString().replace("-", "")
        check(dao.transitionAttempt(current.packageName, current.versionCode, current.downloadedAt,
            current.status, DownloadStatus.INSTALLING) == 1)
        db.execSQL("DELETE FROM aurx_install_child_v1 WHERE owner=?", arrayOf(current.packageName))
        db.execSQL("DELETE FROM aurx_install_v1 WHERE package_name=?", arrayOf(current.packageName))
        db.execSQL("INSERT INTO aurx_install_v1 VALUES (?,?,?,?, 'PREPARING', NULL,?,?,?)",
            arrayOf(current.packageName, current.versionCode, current.downloadedAt, nonce, identity, digests, System.currentTimeMillis().coerceAtLeast(1L)))
        children.forEachIndexed { ordinal, child ->
            db.execSQL("INSERT INTO aurx_install_child_v1 VALUES (?,?,?,?,?,?,?,?,'PREPARING',NULL,?)",
                arrayOf(current.packageName, nonce, ordinal, child.packageName, child.version, child.identity, child.digests,
                    UUID.randomUUID().toString().replace("-", ""), System.currentTimeMillis().coerceAtLeast(1L)))
        }
        checkNotNull(read(db, current.packageName))
    }

    internal data class ChildSpec(val packageName: String, val version: Long, val identity: String, val digests: String)

    internal data class Child(
        val owner: String,
        val parentNonce: String,
        val position: Int,
        val spec: ChildSpec,
        val nonce: String,
        val phase: Phase,
        val session: Int?,
        val updatedAt: Long
    )

    private fun readChildren(db: SupportSQLiteDatabase, record: Record): List<Child> = db.query(
        "SELECT ordinal,target_package,target_version,identity,digests,nonce,phase,session_id,updated_at FROM aurx_install_child_v1 WHERE owner=? AND parent_nonce=? ORDER BY ordinal",
        arrayOf(record.packageName, record.nonce)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(Child(record.packageName, record.nonce, cursor.getInt(0),
                ChildSpec(cursor.getString(1), cursor.getLong(2), cursor.getString(3), cursor.getString(4)),
                cursor.getString(5), Phase.valueOf(cursor.getString(6)),
                if (cursor.isNull(7)) null else cursor.getInt(7), cursor.getLong(8)))
        }.also { rows ->
            check(rows.map { it.position } == rows.indices.toList())
            check(rows.all { InstallAttemptPolicy.validDigests(it.spec.digests) })
            InstallAttemptPolicy.nextChild(rows.map { it.phase })
        }
    }

    internal suspend fun children(record: Record): List<Child> = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        check(read(db, record.packageName) == record)
        readChildren(db, record)
    }

    /** Child CAS and parent download status are committed together. A failed child stops the chain. */
    internal suspend fun advanceChild(record: Record, child: Child, next: Phase, session: Int? = child.session): Child? = database.withTransaction {
        require(InstallAttemptPolicy.allows(child.phase, next))
        if (next == Phase.STAGING) require(child.session == null && session != null && session >= 0)
        else require(session == child.session)
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (read(db, record.packageName) != record || record.phase != Phase.PREPARING) return@withTransaction null
        val row = dao.findDownload(record.packageName) ?: return@withTransaction null
        if (row.versionCode != record.version || row.downloadedAt != record.generation ||
            row.status !in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) return@withTransaction null
        val children = readChildren(db, record)
        if (InstallAttemptPolicy.nextChild(children.map { it.phase }) != child.position || children.getOrNull(child.position) != child) return@withTransaction null
        if (next == Phase.STAGING && db.query(
            "SELECT session_id FROM aurx_install_v1 WHERE session_id=? AND phase IN ('STAGING','COMMITTING','PENDING') UNION ALL SELECT session_id FROM aurx_install_child_v1 WHERE session_id=? AND phase IN ('STAGING','COMMITTING','PENDING')",
            arrayOf(session, session)
        ).use { it.moveToFirst() }) return@withTransaction null
        db.execSQL("UPDATE aurx_install_child_v1 SET phase=?,session_id=?,updated_at=? WHERE owner=? AND parent_nonce=? AND nonce=? AND phase=?",
            arrayOf(next.name, session, System.currentTimeMillis().coerceAtLeast(1L), child.owner, child.parentNonce, child.nonce, child.phase.name))
        val updated = readChildren(db, record)[child.position]
        check(updated.phase == next && updated.session == session)
        if (next in setOf(Phase.FAILED, Phase.INTERRUPTED)) {
            // The child has reached a known terminal state; no other child has started.
            checkNotNull(advance(record, next))
        } else {
            val status = if (next == Phase.PENDING) DownloadStatus.AWAITING_INSTALL else DownloadStatus.INSTALLING
            if (row.status != status) check(dao.transitionAttempt(record.packageName, record.version, record.generation, row.status, status) == 1)
        }
        updated
    }

    internal suspend fun acceptChildCallback(owner: String, version: Long, generation: Long, parentNonce: String,
        childNonce: String, target: String, targetVersion: Long, session: Int, next: Phase): Child? = database.withTransaction {
        require(next in setOf(Phase.PENDING, Phase.SUCCEEDED, Phase.FAILED))
        val db = database.openHelper.writableDatabase
        ensure(db)
        val record = read(db, owner) ?: return@withTransaction null
        if (record.version != version || record.generation != generation || record.nonce != parentNonce || record.phase != Phase.PREPARING) return@withTransaction null
        val child = readChildren(db, record).firstOrNull { it.nonce == childNonce } ?: return@withTransaction null
        if (child.spec.packageName != target || child.spec.version != targetVersion ||
            !InstallAttemptPolicy.acceptsCallback(child.phase, child.session, session) || !InstallAttemptPolicy.allows(child.phase, next)) return@withTransaction null
        advanceChild(record, child, next)
    }

    internal suspend fun ownsTarget(packageName: String): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        db.query("SELECT 1 FROM aurx_install_child_v1 AS c JOIN aurx_install_v1 AS p ON c.owner=p.package_name AND c.parent_nonce=p.nonce WHERE c.target_package=? AND p.phase='PREPARING' AND c.phase IN ('PREPARING','STAGING','COMMITTING','PENDING')",
            arrayOf(packageName)).use { it.moveToFirst() } || db.query(
            "SELECT 1 FROM aurx_install_external_child_v1 AS c JOIN aurx_install_external_v1 AS p ON c.owner=p.package_name AND c.parent_nonce=p.nonce WHERE c.target_package=? AND p.phase IN ('PREPARING','SUBMITTED','CANCEL_REQUESTED')",
            arrayOf(packageName)).use { it.moveToFirst() }
    }

    /** Called under the package lease only after no unbound or committed OS operation is possible. */
    internal suspend fun cancelUnsubmitted(record: Record, child: Child?): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (read(db, record.packageName) != record) return@withTransaction false
        if (child == null) {
            if (record.phase !in setOf(Phase.PREPARING, Phase.STAGING)) return@withTransaction false
            if (readChildren(db, record).any { it.phase !in setOf(Phase.SUCCEEDED, Phase.RECONCILED) }) return@withTransaction false
            if (advance(record, Phase.INTERRUPTED) == null) return@withTransaction false
        } else {
            if (child.phase !in setOf(Phase.PREPARING, Phase.STAGING) || advanceChild(record, child, Phase.INTERRUPTED) == null) return@withTransaction false
        }
        check(dao.transitionAttempt(record.packageName, record.version, record.generation, DownloadStatus.AWAITING_INSTALL, DownloadStatus.CANCELLED) == 1)
        true
    }

    /** Resolve a callback inside the transaction, not against an earlier phase snapshot. */
    internal suspend fun acceptCallback(
        packageName: String, version: Long, generation: Long, nonce: String, session: Int, next: Phase
    ): Record? = database.withTransaction {
        require(next in setOf(Phase.PENDING, Phase.SUCCEEDED, Phase.FAILED))
        val db = database.openHelper.writableDatabase
        ensure(db)
        val record = read(db, packageName) ?: return@withTransaction null
        if (record.version != version || record.generation != generation || record.nonce != nonce ||
            !InstallAttemptPolicy.acceptsCallback(record.phase, record.session, session) ||
            !InstallAttemptPolicy.allows(record.phase, next)) return@withTransaction null
        advance(record, next)
    }

    /** Exact CAS: callback, recovery and staging compete on the same persisted record. */
    internal suspend fun advance(record: Record, next: Phase, session: Int? = record.session): Record? = database.withTransaction {
        require(InstallAttemptPolicy.allows(record.phase, next))
        if (next == Phase.STAGING) require(record.session == null && session != null && session >= 0)
        else require(session == record.session)
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (read(db, record.packageName) != record) return@withTransaction null
        val row = dao.findDownload(record.packageName) ?: return@withTransaction null
        if (row.versionCode != record.version || row.downloadedAt != record.generation ||
            row.status !in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) return@withTransaction null
        val children = readChildren(db, record)
        if (next == Phase.STAGING && (children.any { it.phase !in setOf(Phase.SUCCEEDED, Phase.RECONCILED) } || db.query(
            "SELECT session_id FROM aurx_install_v1 WHERE session_id=? AND phase IN ('STAGING','COMMITTING','PENDING') UNION ALL SELECT session_id FROM aurx_install_child_v1 WHERE session_id=? AND phase IN ('STAGING','COMMITTING','PENDING')",
            arrayOf(session, session)
        ).use { it.moveToFirst() })) return@withTransaction null
        if (next in setOf(Phase.FAILED, Phase.INTERRUPTED) && children.any { it.phase in setOf(Phase.STAGING, Phase.COMMITTING, Phase.PENDING) }) return@withTransaction null
        val status = when (next) {
            Phase.PENDING, Phase.FAILED, Phase.INTERRUPTED -> DownloadStatus.AWAITING_INSTALL
            Phase.SUCCEEDED, Phase.RECONCILED -> DownloadStatus.INSTALLED
            else -> DownloadStatus.INSTALLING
        }
        if (row.status != status) check(dao.transitionAttempt(record.packageName, record.version, record.generation, row.status, status) == 1)
        db.execSQL("UPDATE aurx_install_v1 SET phase=?, session_id=?, updated_at=? WHERE package_name=? AND nonce=? AND phase=?",
            arrayOf(next.name, session, System.currentTimeMillis().coerceAtLeast(1L), record.packageName, record.nonce, record.phase.name))
        checkNotNull(read(db, record.packageName)).also { check(it.phase == next && it.session == session) }
    }

    internal data class External(
        val packageName: String,
        val version: Long,
        val generation: Long,
        val nonce: String,
        val backend: ExternalInstallPolicy.Backend,
        val phase: ExternalInstallPolicy.Phase,
        val identity: String,
        val digests: String
    ) {
        fun matches(row: Download): Boolean = packageName == row.packageName &&
            version == row.versionCode && generation == row.downloadedAt
    }

    private fun readExternal(db: SupportSQLiteDatabase, packageName: String): External? = db.query(
        "SELECT package_name,version_code,generation,nonce,backend,phase,identity,digests FROM aurx_install_external_v1 WHERE package_name=?",
        arrayOf(packageName)
    ).use {
        if (!it.moveToFirst()) null else External(it.getString(0), it.getLong(1), it.getLong(2), it.getString(3),
            ExternalInstallPolicy.Backend.valueOf(it.getString(4)), ExternalInstallPolicy.Phase.valueOf(it.getString(5)),
            it.getString(6), it.getString(7))
    }

    internal suspend fun external(packageName: String): External? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        readExternal(db, packageName)
    }

    internal suspend fun externalCurrent(record: External): Download? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (readExternal(db, record.packageName) != record) return@withTransaction null
        dao.findDownload(record.packageName)?.takeIf { record.matches(it) }
    }

    internal suspend fun externalRecords(): List<External> = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        val names = db.query("SELECT package_name FROM aurx_install_external_v1").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        names.map { checkNotNull(readExternal(db, it)) }
    }

    internal suspend fun beginExternal(
        download: Download, backend: ExternalInstallPolicy.Backend, identity: String, digests: String,
        replacing: External? = null, children: List<ChildSpec> = emptyList()
    ): External? = database.withTransaction {
        require(children.size <= 64 && children.map { it.packageName }.distinct().size == children.size)
        require(children.all { it.packageName != download.packageName && TransferPolicy.validPackage(it.packageName) &&
            it.version > 0 && it.identity.matches(Regex("[0-9a-f]{64}")) && InstallAttemptPolicy.validDigests(it.digests) })
        require(TransferPolicy.validPackage(download.packageName) && download.versionCode > 0 && download.downloadedAt > 0)
        require(identity.matches(Regex("[0-9a-f]{64}")) && InstallAttemptPolicy.validDigests(digests))
        val db = database.openHelper.writableDatabase
        ensure(db)
        val old = readExternal(db, download.packageName)
        if (old != replacing || old?.phase?.active == true || (old != null && old.generation > download.downloadedAt) ||
            read(db, download.packageName)?.phase?.active == true) return@withTransaction null
        if (ownsTarget(download.packageName)) return@withTransaction null
        for (child in children) {
            if (read(db, child.packageName)?.phase?.active == true || readExternal(db, child.packageName)?.phase?.active == true ||
                ownsTarget(child.packageName)) return@withTransaction null
        }
        // AuroraService's implementation stores a service-wide mutable callback. Do not
        // submit two AuroraX requests concurrently; callbacks still are not session proof.
        if (backend == ExternalInstallPolicy.Backend.SERVICE && db.query("SELECT 1 FROM aurx_install_external_v1 WHERE backend='SERVICE' AND phase IN ('PREPARING','SUBMITTED','CANCEL_REQUESTED')").use { it.moveToFirst() }) return@withTransaction null
        val row = dao.findDownload(download.packageName) ?: return@withTransaction null
        if (row.versionCode != download.versionCode || row.downloadedAt != download.downloadedAt ||
            row.status !in setOf(DownloadStatus.COMPLETED, DownloadStatus.AWAITING_INSTALL)) return@withTransaction null
        val nonce = UUID.randomUUID().toString().replace("-", "")
        check(dao.transitionAttempt(row.packageName, row.versionCode, row.downloadedAt, row.status, DownloadStatus.INSTALLING) == 1)
        if (old != null) {
            deleteExternalChildren(db, old)
            db.execSQL("DELETE FROM aurx_install_operation_v1 WHERE nonce=?", arrayOf(old.nonce))
            db.execSQL("DELETE FROM aurx_install_external_v1 WHERE package_name=? AND nonce=?", arrayOf(old.packageName, old.nonce))
        }
        db.execSQL("INSERT INTO aurx_install_external_v1 VALUES (?,?,?,?,?,'PREPARING',?,?)",
            arrayOf(row.packageName, row.versionCode, row.downloadedAt, nonce, backend.name, identity, digests))
        for ((index, child) in children.withIndex()) {
            db.execSQL("INSERT INTO aurx_install_external_child_v1 VALUES (?,?,?,?,?,?,?,?,'PREPARING')",
                arrayOf(row.packageName, nonce, index, child.packageName, child.version, child.identity, child.digests,
                    UUID.randomUUID().toString().replace("-", "")))
        }
        checkNotNull(readExternal(db, row.packageName))
    }

    internal data class ExternalChild(val owner: String, val parentNonce: String, val ordinal: Int,
        val spec: ChildSpec, val nonce: String, val phase: ExternalInstallPolicy.Phase) {
        fun target(parent: External) = External(spec.packageName, spec.version, parent.generation,
            nonce, parent.backend, phase, spec.identity, spec.digests)
    }

    private fun readExternalChildren(db: SupportSQLiteDatabase, parent: External): List<ExternalChild> = db.query(
        "SELECT ordinal,target_package,target_version,identity,digests,nonce,phase FROM aurx_install_external_child_v1 WHERE owner=? AND parent_nonce=? ORDER BY ordinal",
        arrayOf(parent.packageName, parent.nonce)
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(ExternalChild(parent.packageName, parent.nonce, cursor.getInt(0),
                ChildSpec(cursor.getString(1), cursor.getLong(2), cursor.getString(3), cursor.getString(4)),
                cursor.getString(5), ExternalInstallPolicy.Phase.valueOf(cursor.getString(6))))
        }.also { rows ->
            check(rows.map { it.ordinal } == rows.indices.toList() && rows.all { InstallAttemptPolicy.validDigests(it.spec.digests) })
            ExternalInstallPolicy.nextChild(rows.map { it.phase })
        }
    }

    internal suspend fun externalChildren(parent: External): List<ExternalChild> = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        check(readExternal(db, parent.packageName) == parent)
        readExternalChildren(db, parent)
    }

    private fun activeChild(db: SupportSQLiteDatabase, parent: External, child: ExternalChild): Boolean {
        if (readExternal(db, parent.packageName) != parent || parent.phase != ExternalInstallPolicy.Phase.PREPARING) return false
        val rows = readExternalChildren(db, parent)
        return ExternalInstallPolicy.nextChild(rows.map { it.phase }) == child.ordinal && rows.getOrNull(child.ordinal) == child
    }

    internal suspend fun childOperation(parent: External, child: ExternalChild): Operation? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        check(activeChild(db, parent, child))
        operation(db, child.nonce)
    }

    internal suspend fun recordChildOperation(parent: External, child: ExternalChild, next: PrivilegedInstallPolicy.Step,
        session: Int? = null, serviceStatus: Int? = null): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (!activeChild(db, parent, child) || !operationPhaseAllows(child.phase, next) ||
            dao.findDownload(parent.packageName)?.let { parent.matches(it) && it.status in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL) } != true) return@withTransaction false
        recordOperationFor(db, child.target(parent), next, session, serviceStatus)
    }

    internal suspend fun parkExternal(parent: External): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (readExternal(db, parent.packageName) != parent || parent.phase != ExternalInstallPolicy.Phase.PREPARING) return@withTransaction false
        val row = dao.findDownload(parent.packageName) ?: return@withTransaction false
        if (!parent.matches(row)) return@withTransaction false
        if (row.status == DownloadStatus.AWAITING_INSTALL) return@withTransaction true
        row.status == DownloadStatus.INSTALLING && dao.transitionAttempt(row.packageName, row.versionCode, row.downloadedAt,
            DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL) == 1
    }

    /** Child transition and owner release are one transaction. No later child may start after cancellation. */
    internal suspend fun advanceExternalChild(parent: External, child: ExternalChild,
        next: ExternalInstallPolicy.Phase): ExternalChild? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (!activeChild(db, parent, child)) return@withTransaction null
        val row = dao.findDownload(parent.packageName) ?: return@withTransaction null
        if (!parent.matches(row) || row.status !in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) return@withTransaction null
        val op = operation(db, child.nonce)
        val safe = child.phase in setOf(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.CANCEL_REQUESTED) &&
            next in setOf(ExternalInstallPolicy.Phase.FAILED, ExternalInstallPolicy.Phase.CANCELLED) &&
            (op == null || op.backend == parent.backend) && ExternalInstallPolicy.safeToRelease(parent.backend, op?.step)
        if (!ExternalInstallPolicy.allows(child.phase, next) && !safe) return@withTransaction null
        db.execSQL("UPDATE aurx_install_external_child_v1 SET phase=? WHERE owner=? AND parent_nonce=? AND nonce=? AND phase=?",
            arrayOf(next.name, parent.packageName, parent.nonce, child.nonce, child.phase.name))
        val updated = readExternalChildren(db, parent)[child.ordinal]
        check(updated.phase == next)
        val terminal = when {
            next == ExternalInstallPolicy.Phase.FAILED -> ExternalInstallPolicy.Phase.FAILED
            next == ExternalInstallPolicy.Phase.CANCELLED || (child.phase == ExternalInstallPolicy.Phase.CANCEL_REQUESTED && next == ExternalInstallPolicy.Phase.RECONCILED) -> ExternalInstallPolicy.Phase.CANCELLED
            else -> null
        }
        if (terminal != null) checkNotNull(advanceExternal(parent, terminal))
        else {
            val status = if (next in setOf(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.CANCEL_REQUESTED)) DownloadStatus.AWAITING_INSTALL else DownloadStatus.INSTALLING
            if (row.status != status) check(dao.transitionAttempt(row.packageName, row.versionCode, row.downloadedAt, row.status, status) == 1)
        }
        updated
    }

    private fun deleteExternalChildren(db: SupportSQLiteDatabase, parent: External) {
        db.execSQL("DELETE FROM aurx_install_operation_v1 WHERE nonce IN (SELECT nonce FROM aurx_install_external_child_v1 WHERE owner=? AND parent_nonce=?)",
            arrayOf(parent.packageName, parent.nonce))
        db.execSQL("DELETE FROM aurx_install_external_child_v1 WHERE owner=? AND parent_nonce=?", arrayOf(parent.packageName, parent.nonce))
    }

    internal data class Operation(val nonce: String, val backend: ExternalInstallPolicy.Backend,
        val step: PrivilegedInstallPolicy.Step, val session: Int?, val serviceStatus: Int?)

    private fun operation(db: SupportSQLiteDatabase, nonce: String): Operation? = db.query(
        "SELECT backend,step,session_id,service_status FROM aurx_install_operation_v1 WHERE nonce=?", arrayOf(nonce)
    ).use {
        if (!it.moveToFirst()) null else Operation(nonce, ExternalInstallPolicy.Backend.valueOf(it.getString(0)),
            PrivilegedInstallPolicy.Step.valueOf(it.getString(1)), if (it.isNull(2)) null else it.getInt(2),
            if (it.isNull(3)) null else it.getInt(3))
    }

    internal suspend fun operation(record: External): Operation? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (readExternal(db, record.packageName) != record) return@withTransaction null
        operation(db, record.nonce)
    }

    /** The exact external nonce must still own this generation. Session identity is immutable once bound. */
    internal suspend fun recordOperation(record: External, next: PrivilegedInstallPolicy.Step,
        session: Int? = null, serviceStatus: Int? = null): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (readExternal(db, record.packageName) != record || !operationPhaseAllows(record.phase, next) ||
            dao.findDownload(record.packageName)?.let { record.matches(it) && it.status in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL) } != true) return@withTransaction false
        recordOperationFor(db, record, next, session, serviceStatus)
    }

    private fun operationPhaseAllows(phase: ExternalInstallPolicy.Phase, next: PrivilegedInstallPolicy.Step): Boolean =
        phase == ExternalInstallPolicy.Phase.SUBMITTED || (phase == ExternalInstallPolicy.Phase.CANCEL_REQUESTED &&
            next in setOf(PrivilegedInstallPolicy.Step.WRITING, PrivilegedInstallPolicy.Step.ABANDONED))

    private fun recordOperationFor(db: SupportSQLiteDatabase, record: External, next: PrivilegedInstallPolicy.Step,
        session: Int?, serviceStatus: Int?): Boolean {
        val previous = operation(db, record.nonce)
        if (previous == null) {
            if (session != null || serviceStatus != null || !(record.backend.privileged && next == PrivilegedInstallPolicy.Step.CREATING ||
                    record.backend == ExternalInstallPolicy.Backend.SERVICE && next == PrivilegedInstallPolicy.Step.SERVICE_CALL)) return false
            db.execSQL("INSERT INTO aurx_install_operation_v1 VALUES (?,?,?,?,?)", arrayOf(record.nonce, record.backend.name, next.name, null, null))
        } else {
            if (previous.backend != record.backend || !PrivilegedInstallPolicy.allows(previous.step, next) ||
                (previous.session != null && previous.session != session)) return false
            db.execSQL("UPDATE aurx_install_operation_v1 SET step=?,session_id=?,service_status=? WHERE nonce=? AND step=?",
                arrayOf(next.name, session, serviceStatus, record.nonce, previous.step.name))
        }
        return operation(db, record.nonce)?.let { it.step == next && it.session == session && it.serviceStatus == serviceStatus } == true
    }

    /** An external receipt is never terminal simply because a launch returned or timed out. */
    internal suspend fun advanceExternal(record: External, next: ExternalInstallPolicy.Phase): External? = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (readExternal(db, record.packageName) != record) return@withTransaction null
        val children = readExternalChildren(db, record)
        if (next in setOf(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.RECONCILED) &&
            children.any { it.phase != ExternalInstallPolicy.Phase.RECONCILED }) return@withTransaction null
        if (next in setOf(ExternalInstallPolicy.Phase.FAILED, ExternalInstallPolicy.Phase.CANCELLED) &&
            children.any { it.phase in setOf(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.CANCEL_REQUESTED) }) return@withTransaction null
        val operation = operation(db, record.nonce)
        val safeRelease = record.phase in setOf(ExternalInstallPolicy.Phase.SUBMITTED, ExternalInstallPolicy.Phase.CANCEL_REQUESTED) &&
            next in setOf(ExternalInstallPolicy.Phase.FAILED, ExternalInstallPolicy.Phase.CANCELLED) &&
            (operation == null || operation.backend == record.backend) &&
            ExternalInstallPolicy.safeToRelease(record.backend, operation?.step)
        // Recheck the dispatch record in the same transaction as the terminal CAS. In
        // particular, a stale no-operation observation cannot release a submitted attempt.
        if (!ExternalInstallPolicy.allows(record.phase, next) && !safeRelease) return@withTransaction null
        val row = dao.findDownload(record.packageName)
        if (row != null && record.matches(row)) {
            if (row.status !in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) return@withTransaction null
            val status = when (next) {
                ExternalInstallPolicy.Phase.RECONCILED -> DownloadStatus.INSTALLED
                ExternalInstallPolicy.Phase.CANCELLED -> DownloadStatus.CANCELLED
                else -> DownloadStatus.AWAITING_INSTALL
            }
            if (row.status != status) check(dao.transitionAttempt(row.packageName, row.versionCode, row.downloadedAt, row.status, status) == 1)
        } else if (next.active) return@withTransaction null
        db.execSQL("UPDATE aurx_install_external_v1 SET phase=? WHERE package_name=? AND nonce=? AND phase=?",
            arrayOf(next.name, record.packageName, record.nonce, record.phase.name))
        checkNotNull(readExternal(db, record.packageName)).also { check(it.phase == next) }
    }

    /** Caller has revoked all grants and removed the nonce directory under the package lease. */
    internal suspend fun removeExternal(record: External): Boolean = database.withTransaction {
        val db = database.openHelper.writableDatabase
        ensure(db)
        if (record.phase.active || readExternal(db, record.packageName) != record) return@withTransaction false
        // Keep the terminal receipt while this generation still exists, so legacy events cannot
        // turn an unrelated or late callback into a successful install.
        val row = dao.findDownload(record.packageName)
        if (row != null && record.matches(row)) return@withTransaction false
        deleteExternalChildren(db, record)
        db.execSQL("DELETE FROM aurx_install_operation_v1 WHERE nonce=?", arrayOf(record.nonce))
        db.execSQL("DELETE FROM aurx_install_external_v1 WHERE package_name=? AND nonce=? AND phase=?",
            arrayOf(record.packageName, record.nonce, record.phase.name))
        readExternal(db, record.packageName) == null
    }

    companion object {
        internal const val CREATE_EXTERNAL_CHILD = """
            CREATE TABLE aurx_install_external_child_v1 (
                owner TEXT NOT NULL CHECK(length(owner) BETWEEN 1 AND 255),
                parent_nonce TEXT NOT NULL CHECK(length(parent_nonce)=32 AND parent_nonce NOT GLOB '*[^0-9a-f]*'),
                ordinal INTEGER NOT NULL CHECK(typeof(ordinal)='integer' AND ordinal BETWEEN 0 AND 63),
                target_package TEXT NOT NULL CHECK(length(target_package) BETWEEN 1 AND 255 AND target_package<>owner),
                target_version INTEGER NOT NULL CHECK(typeof(target_version)='integer' AND target_version>0),
                identity TEXT NOT NULL CHECK(length(identity)=64 AND identity NOT GLOB '*[^0-9a-f]*'),
                digests TEXT NOT NULL CHECK(length(digests) BETWEEN 64 AND 16639),
                nonce TEXT NOT NULL UNIQUE CHECK(length(nonce)=32 AND nonce NOT GLOB '*[^0-9a-f]*'),
                phase TEXT NOT NULL CHECK(phase IN ('PREPARING','SUBMITTED','CANCEL_REQUESTED','RECONCILED','FAILED','CANCELLED')),
                PRIMARY KEY(owner,parent_nonce,ordinal), UNIQUE(owner,parent_nonce,target_package)
            )
        """
        internal const val CREATE_OPERATION = """
            CREATE TABLE aurx_install_operation_v1 (
                nonce TEXT NOT NULL PRIMARY KEY CHECK(length(nonce)=32 AND nonce NOT GLOB '*[^0-9a-f]*'),
                backend TEXT NOT NULL CHECK(backend IN ('ROOT','SHIZUKU','SERVICE')),
                step TEXT NOT NULL CHECK(step IN ('CREATING','WRITING','COMMITTING','COMMIT_ACK','ABANDONED','SERVICE_CALL','SERVICE_ACK','SERVICE_REJECTED')),
                session_id INTEGER CHECK(session_id IS NULL OR (typeof(session_id)='integer' AND session_id BETWEEN 0 AND 2147483647)),
                service_status INTEGER CHECK(service_status IS NULL OR typeof(service_status)='integer'),
                CHECK((backend='SERVICE' AND step IN ('SERVICE_CALL','SERVICE_ACK','SERVICE_REJECTED') AND session_id IS NULL) OR
                    (backend IN ('ROOT','SHIZUKU') AND step IN ('CREATING','WRITING','COMMITTING','COMMIT_ACK','ABANDONED') AND service_status IS NULL)),
                CHECK((step IN ('CREATING','SERVICE_CALL','SERVICE_ACK','SERVICE_REJECTED') AND session_id IS NULL) OR
                    (step IN ('WRITING','COMMITTING','COMMIT_ACK','ABANDONED') AND session_id IS NOT NULL)),
                CHECK((step='SERVICE_ACK' AND service_status IS NOT NULL AND service_status=0) OR
                    (step='SERVICE_REJECTED' AND service_status IS NOT NULL AND service_status BETWEEN 1 AND 8) OR
                    (step NOT IN ('SERVICE_ACK','SERVICE_REJECTED') AND service_status IS NULL))
            )
        """
        internal const val CREATE_EXTERNAL = """
            CREATE TABLE aurx_install_external_v1 (
                package_name TEXT NOT NULL PRIMARY KEY CHECK(length(package_name) BETWEEN 1 AND 255),
                version_code INTEGER NOT NULL CHECK(typeof(version_code)='integer' AND version_code>0),
                generation INTEGER NOT NULL CHECK(typeof(generation)='integer' AND generation>0),
                nonce TEXT NOT NULL UNIQUE CHECK(length(nonce)=32 AND nonce NOT GLOB '*[^0-9a-f]*'),
                backend TEXT NOT NULL CHECK(backend IN ('NATIVE','AM','MICROG','ROOT','SHIZUKU','SERVICE')),
                phase TEXT NOT NULL CHECK(phase IN ('PREPARING','SUBMITTED','CANCEL_REQUESTED','RECONCILED','FAILED','CANCELLED')),
                identity TEXT NOT NULL CHECK(length(identity)=64 AND identity NOT GLOB '*[^0-9a-f]*'),
                digests TEXT NOT NULL CHECK(length(digests) BETWEEN 64 AND 16639)
            )
        """
        internal const val CREATE = """
            CREATE TABLE aurx_install_v1 (
                package_name TEXT NOT NULL PRIMARY KEY CHECK(length(package_name) BETWEEN 1 AND 255),
                version_code INTEGER NOT NULL CHECK(typeof(version_code)='integer' AND version_code>0),
                generation INTEGER NOT NULL CHECK(typeof(generation)='integer' AND generation>0),
                nonce TEXT NOT NULL UNIQUE CHECK(length(nonce)=32 AND nonce NOT GLOB '*[^0-9a-f]*'),
                phase TEXT NOT NULL CHECK(phase IN ('PREPARING','STAGING','COMMITTING','PENDING','SUCCEEDED','RECONCILED','FAILED','INTERRUPTED')),
                session_id INTEGER CHECK(session_id IS NULL OR (typeof(session_id)='integer' AND session_id>=0 AND session_id<=2147483647)),
                identity TEXT NOT NULL CHECK(length(identity)=64 AND identity NOT GLOB '*[^0-9a-f]*'),
                digests TEXT NOT NULL CHECK(length(digests) BETWEEN 64 AND 16639),
                updated_at INTEGER NOT NULL CHECK(typeof(updated_at)='integer' AND updated_at>0),
                CHECK(phase<>'PREPARING' OR session_id IS NULL),
                CHECK(phase NOT IN ('STAGING','COMMITTING','PENDING','SUCCEEDED','RECONCILED') OR session_id IS NOT NULL)
            )
        """
        internal const val CREATE_CHILD = """
            CREATE TABLE aurx_install_child_v1 (
                owner TEXT NOT NULL CHECK(length(owner) BETWEEN 1 AND 255),
                parent_nonce TEXT NOT NULL CHECK(length(parent_nonce)=32 AND parent_nonce NOT GLOB '*[^0-9a-f]*'),
                ordinal INTEGER NOT NULL CHECK(typeof(ordinal)='integer' AND ordinal BETWEEN 0 AND 63),
                target_package TEXT NOT NULL CHECK(length(target_package) BETWEEN 1 AND 255 AND target_package<>owner),
                target_version INTEGER NOT NULL CHECK(typeof(target_version)='integer' AND target_version>0),
                identity TEXT NOT NULL CHECK(length(identity)=64 AND identity NOT GLOB '*[^0-9a-f]*'),
                digests TEXT NOT NULL CHECK(length(digests) BETWEEN 64 AND 16639),
                nonce TEXT NOT NULL UNIQUE CHECK(length(nonce)=32 AND nonce NOT GLOB '*[^0-9a-f]*'),
                phase TEXT NOT NULL CHECK(phase IN ('PREPARING','STAGING','COMMITTING','PENDING','SUCCEEDED','RECONCILED','FAILED','INTERRUPTED')),
                session_id INTEGER CHECK(session_id IS NULL OR (typeof(session_id)='integer' AND session_id BETWEEN 0 AND 2147483647)),
                updated_at INTEGER NOT NULL CHECK(typeof(updated_at)='integer' AND updated_at>0),
                PRIMARY KEY(owner,parent_nonce,ordinal),
                UNIQUE(owner,parent_nonce,target_package),
                CHECK(phase<>'PREPARING' OR session_id IS NULL),
                CHECK(phase NOT IN ('STAGING','COMMITTING','PENDING','SUCCEEDED','RECONCILED') OR session_id IS NOT NULL)
            )
        """
    }
}
