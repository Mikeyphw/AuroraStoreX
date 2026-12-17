/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aurora.store.aurx.installation.InstallAttemptPolicy.Phase
import com.aurora.store.aurx.persistence.ForkOpenHelperFactory
import com.aurora.store.aurx.persistence.ForkSchema
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.AuroraDatabase
import com.aurora.store.data.room.account.AccountConverter
import com.aurora.store.data.room.download.DownloadConverter
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstallLedgerAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val packageName = "com.example.aurxm06"
    private val identity = "a".repeat(64)
    private val digest = "b".repeat(64)

    @Test
    fun concurrentAdmissionRestartAndStaleCallback() = runBlocking(Dispatchers.IO) {
        val name = "aurx-m06-${UUID.randomUUID()}.db"

        fun open() = Room.databaseBuilder(context, AuroraDatabase::class.java, name)
            .openHelperFactory(ForkOpenHelperFactory)
            .addTypeConverter(DownloadConverter(Json))
            .addTypeConverter(AccountConverter())
            .addMigrations(ForkSchema.LEGACY_17_TO_16)
            .addCallback(ForkSchema.CALLBACK).build()
        var db = open()
        try {
            db.openHelper.writableDatabase.execSQL(
                """
                INSERT INTO download (packageName,versionCode,offerType,isInstalled,displayName,iconURL,size,id,
                downloadStatus,progress,speed,timeRemaining,totalFiles,downloadedFiles,fileList,sharedLibs,targetSdk,downloadedAt,requiresGMS)
                VALUES (?,1,0,0,'test','',0,0,'COMPLETED',100,0,0,1,1,'[]','[]',23,100,0)
                """.trimIndent(),
                arrayOf(packageName)
            )
            val ledger = InstallLedger(db)
            val row = checkNotNull(db.downloadDao().findDownload(packageName))
            val left = async { ledger.begin(row, identity, digest) }
            val right = async { ledger.begin(row, identity, digest) }
            val record = listOf(left.await(), right.await()).filterNotNull().single()
            assertEquals(
                DownloadStatus.INSTALLING,
                db.downloadDao().findDownload(packageName)?.status
            )
            val stage = checkNotNull(ledger.advance(record, Phase.STAGING, 42))
            val committing = checkNotNull(ledger.advance(stage, Phase.COMMITTING))
            db.close()
            db = open()
            val restored = InstallLedger(db)
            assertEquals(committing, restored.get(packageName))
            assertNull(restored.advance(stage, Phase.FAILED))
            assertNull(
                restored.acceptCallback(packageName, 1, 100, "f".repeat(32), 42, Phase.PENDING)
            )
            assertNull(
                restored.acceptCallback(packageName, 1, 100, committing.nonce, 43, Phase.PENDING)
            )
            val pending =
                checkNotNull(
                    restored.acceptCallback(
                        packageName,
                        1,
                        100,
                        committing.nonce,
                        42,
                        Phase.PENDING
                    )
                )
            assertNull(
                restored.acceptCallback(packageName, 1, 100, committing.nonce, 42, Phase.PENDING)
            )
            val current = checkNotNull(db.downloadDao().findDownload(packageName))
            assertEquals(DownloadStatus.AWAITING_INSTALL, current.status)
            assertEquals(0, restored.legacyTransition(current, DownloadStatus.INSTALLED))
            val failed =
                checkNotNull(
                    restored.acceptCallback(packageName, 1, 100, committing.nonce, 42, Phase.FAILED)
                )
            assertNull(restored.advance(pending, Phase.SUCCEEDED))
            assertTrue(!failed.phase.active)
            val retry = checkNotNull(restored.begin(current, identity, digest))
            assertNotEquals(failed.nonce, retry.nonce)
            assertNull(restored.advance(pending, Phase.SUCCEEDED))
            assertEquals(
                DownloadStatus.INSTALLING,
                db.downloadDao().findDownload(packageName)?.status
            )
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun childChainSurvivesDatabaseReopenAndBlocksPrematureParent() = runBlocking(Dispatchers.IO) {
        val name = "aurx-m06-chain-${UUID.randomUUID()}.db"

        fun open() = Room.databaseBuilder(context, AuroraDatabase::class.java, name)
            .openHelperFactory(ForkOpenHelperFactory)
            .addTypeConverter(DownloadConverter(Json))
            .addTypeConverter(AccountConverter())
            .addMigrations(ForkSchema.LEGACY_17_TO_16)
            .addCallback(ForkSchema.CALLBACK).build()
        var db = open()
        try {
            db.openHelper.writableDatabase.execSQL(
                """
                INSERT INTO download (packageName,versionCode,offerType,isInstalled,displayName,iconURL,size,id,
                downloadStatus,progress,speed,timeRemaining,totalFiles,downloadedFiles,fileList,sharedLibs,targetSdk,downloadedAt,requiresGMS)
                VALUES (?,1,0,0,'test','',0,0,'COMPLETED',100,0,0,1,1,'[]','[]',23,100,0)
                """.trimIndent(),
                arrayOf(packageName)
            )
            val ledger = InstallLedger(db)
            val row = checkNotNull(db.downloadDao().findDownload(packageName))
            val specs = listOf(
                InstallLedger.ChildSpec("com.example.libone", 2, identity, digest),
                InstallLedger.ChildSpec("com.example.libtwo", 3, identity, digest)
            )
            val parent = checkNotNull(ledger.begin(row, identity, digest, specs))
            val children = ledger.children(parent)
            assertNull(ledger.advance(parent, Phase.STAGING, 40))
            assertNull(ledger.advanceChild(parent, children[1], Phase.STAGING, 43))
            val first = checkNotNull(ledger.advanceChild(parent, children[0], Phase.STAGING, 41))
            val committed = checkNotNull(ledger.advanceChild(parent, first, Phase.COMMITTING))
            assertNull(
                ledger.acceptChildCallback(
                    packageName,
                    1,
                    101,
                    parent.nonce,
                    committed.nonce,
                    specs[0].packageName,
                    2,
                    41,
                    Phase.SUCCEEDED
                )
            )
            checkNotNull(
                ledger.acceptChildCallback(
                    packageName,
                    1,
                    100,
                    parent.nonce,
                    committed.nonce,
                    specs[0].packageName,
                    2,
                    41,
                    Phase.SUCCEEDED
                )
            )
            db.close()
            db = open()
            val restored = InstallLedger(db)
            assertEquals(parent, restored.get(packageName))
            val resumed = restored.children(parent)
            assertEquals(Phase.SUCCEEDED, resumed[0].phase)
            assertEquals(Phase.PREPARING, resumed[1].phase)
            assertNull(restored.advance(parent, Phase.STAGING, 40))
            val second = checkNotNull(restored.advanceChild(parent, resumed[1], Phase.STAGING, 42))
            val secondCommit = checkNotNull(restored.advanceChild(parent, second, Phase.COMMITTING))
            val pending =
                checkNotNull(
                    restored.acceptChildCallback(
                        packageName,
                        1,
                        100,
                        parent.nonce,
                        secondCommit.nonce,
                        specs[1].packageName,
                        3,
                        42,
                        Phase.PENDING
                    )
                )
            assertEquals(
                DownloadStatus.AWAITING_INSTALL,
                db.downloadDao().findDownload(packageName)?.status
            )
            assertTrue(!restored.cancelUnsubmitted(parent, pending))
            checkNotNull(
                restored.acceptChildCallback(
                    packageName,
                    1,
                    100,
                    parent.nonce,
                    pending.nonce,
                    specs[1].packageName,
                    3,
                    42,
                    Phase.SUCCEEDED
                )
            )
            assertEquals(
                DownloadStatus.INSTALLING,
                db.downloadDao().findDownload(packageName)?.status
            )
            val staged = checkNotNull(restored.advance(parent, Phase.STAGING, 40))
            assertTrue(restored.cancelUnsubmitted(staged, null))
            assertEquals(
                DownloadStatus.CANCELLED,
                db.downloadDao().findDownload(packageName)?.status
            )
            assertNull(
                restored.acceptChildCallback(
                    packageName,
                    1,
                    100,
                    parent.nonce,
                    pending.nonce,
                    specs[1].packageName,
                    3,
                    42,
                    Phase.SUCCEEDED
                )
            )
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun externalOwnershipSurvivesRestartAndRejectsSessionTakeover() = runBlocking(Dispatchers.IO) {
        val name = "aurx-m06-external-${UUID.randomUUID()}.db"

        fun open() = Room.databaseBuilder(context, AuroraDatabase::class.java, name)
            .openHelperFactory(ForkOpenHelperFactory)
            .addTypeConverter(DownloadConverter(Json))
            .addTypeConverter(AccountConverter())
            .addMigrations(ForkSchema.LEGACY_17_TO_16)
            .addCallback(ForkSchema.CALLBACK).build()
        var db = open()
        try {
            db.openHelper.writableDatabase.execSQL(
                """
                INSERT INTO download (packageName,versionCode,offerType,isInstalled,displayName,iconURL,size,id,
                downloadStatus,progress,speed,timeRemaining,totalFiles,downloadedFiles,fileList,sharedLibs,targetSdk,downloadedAt,requiresGMS)
                VALUES (?,1,0,0,'test','',0,0,'COMPLETED',100,0,0,1,1,'[]','[]',23,100,0)
                """.trimIndent(),
                arrayOf(packageName)
            )
            val ledger = InstallLedger(db)
            val row = checkNotNull(db.downloadDao().findDownload(packageName))
            val initial =
                checkNotNull(
                    ledger.beginExternal(row, ExternalInstallPolicy.Backend.AM, identity, digest)
                )
            assertNull(
                ledger.beginExternal(row, ExternalInstallPolicy.Backend.MICROG, identity, digest)
            )
            val submitted =
                checkNotNull(ledger.advanceExternal(initial, ExternalInstallPolicy.Phase.SUBMITTED))
            db.close()
            db = open()
            val restored = InstallLedger(db)
            val pending = checkNotNull(db.downloadDao().findDownload(packageName))
            assertEquals(submitted, restored.external(packageName))
            assertEquals(DownloadStatus.AWAITING_INSTALL, pending.status)
            assertTrue(restored.managed(pending))
            assertNull(restored.begin(pending, identity, digest))
            assertEquals(0, restored.legacyTransition(pending, DownloadStatus.INSTALLED))
            assertNull(restored.advanceExternal(initial, ExternalInstallPolicy.Phase.FAILED))
            val cancelled =
                checkNotNull(
                    restored.advanceExternal(
                        submitted,
                        ExternalInstallPolicy.Phase.CANCEL_REQUESTED
                    )
                )
            assertTrue(cancelled.phase.active)
            assertEquals(
                DownloadStatus.AWAITING_INSTALL,
                db.downloadDao().findDownload(packageName)?.status
            )
            // Only the coordinator calls this terminal transition after independent digest matching.
            assertEquals(
                ExternalInstallPolicy.Phase.RECONCILED,
                restored.advanceExternal(cancelled, ExternalInstallPolicy.Phase.RECONCILED)?.phase
            )
            assertEquals(
                DownloadStatus.INSTALLED,
                db.downloadDao().findDownload(packageName)?.status
            )
            assertNull(restored.advanceExternal(submitted, ExternalInstallPolicy.Phase.RECONCILED))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun privilegedOperationSurvivesRestartAndRejectsSessionSubstitution() =
        runBlocking(Dispatchers.IO) {
            val name = "aurx-m06-privileged-${UUID.randomUUID()}.db"

            fun open() = Room.databaseBuilder(context, AuroraDatabase::class.java, name)
                .openHelperFactory(ForkOpenHelperFactory)
                .addTypeConverter(DownloadConverter(Json))
                .addTypeConverter(AccountConverter())
                .addMigrations(ForkSchema.LEGACY_17_TO_16)
                .addCallback(ForkSchema.CALLBACK).build()
            var db = open()
            try {
                val sql = db.openHelper.writableDatabase
                // Exercise the exact previous activity-only schema rather than a fabricated version.
                sql.execSQL(
                    InstallLedger.CREATE_EXTERNAL.replace(
                        "'NATIVE','AM','MICROG','ROOT','SHIZUKU','SERVICE'",
                        "'NATIVE','AM','MICROG'"
                    )
                )
                sql.execSQL(
                    "INSERT INTO aurx_install_external_v1 VALUES (?,?,?,?,?,'SUBMITTED',?,?)",
                    arrayOf("com.example.activity", 1, 100, "c".repeat(32), "AM", identity, digest)
                )
                sql.execSQL(
                    """
                INSERT INTO download (packageName,versionCode,offerType,isInstalled,displayName,iconURL,size,id,
                downloadStatus,progress,speed,timeRemaining,totalFiles,downloadedFiles,fileList,sharedLibs,targetSdk,downloadedAt,requiresGMS)
                VALUES (?,1,0,0,'test','',0,0,'COMPLETED',100,0,0,1,1,'[]','[]',23,100,0)
                    """.trimIndent(),
                    arrayOf(packageName)
                )
                val ledger = InstallLedger(db)
                assertEquals(
                    ExternalInstallPolicy.Phase.SUBMITTED,
                    ledger.external("com.example.activity")?.phase
                )
                val row = checkNotNull(db.downloadDao().findDownload(packageName))
                val unstarted =
                    checkNotNull(
                        ledger.beginExternal(
                            row,
                            ExternalInstallPolicy.Backend.ROOT,
                            identity,
                            digest
                        )
                    )
                val unstartedSubmission =
                    checkNotNull(
                        ledger.advanceExternal(unstarted, ExternalInstallPolicy.Phase.SUBMITTED)
                    )
                val released =
                    checkNotNull(
                        ledger.advanceExternal(
                            unstartedSubmission,
                            ExternalInstallPolicy.Phase.FAILED
                        )
                    )
                assertTrue(
                    !ledger.recordOperation(
                        unstartedSubmission,
                        PrivilegedInstallPolicy.Step.CREATING
                    )
                )
                val initial =
                    checkNotNull(
                        ledger.beginExternal(
                            checkNotNull(db.downloadDao().findDownload(packageName)),
                            ExternalInstallPolicy.Backend.ROOT,
                            identity,
                            digest,
                            released
                        )
                    )
                val submitted =
                    checkNotNull(
                        ledger.advanceExternal(initial, ExternalInstallPolicy.Phase.SUBMITTED)
                    )
                assertTrue(ledger.recordOperation(submitted, PrivilegedInstallPolicy.Step.CREATING))
                assertNull(ledger.advanceExternal(submitted, ExternalInstallPolicy.Phase.FAILED))
                assertNull(ledger.advanceExternal(submitted, ExternalInstallPolicy.Phase.CANCELLED))
                assertTrue(
                    !ledger.recordOperation(submitted, PrivilegedInstallPolicy.Step.COMMITTING, 31)
                )
                assertTrue(
                    ledger.recordOperation(submitted, PrivilegedInstallPolicy.Step.WRITING, 31)
                )
                assertTrue(
                    !ledger.recordOperation(submitted, PrivilegedInstallPolicy.Step.COMMITTING, 32)
                )
                db.close()
                db = open()
                val restored = InstallLedger(db)
                assertEquals(31, restored.operation(submitted)?.session)
                assertEquals(
                    PrivilegedInstallPolicy.Step.WRITING,
                    restored.operation(submitted)?.step
                )
                assertTrue(
                    restored.recordOperation(submitted, PrivilegedInstallPolicy.Step.COMMITTING, 31)
                )
                assertTrue(
                    !restored.recordOperation(submitted, PrivilegedInstallPolicy.Step.ABANDONED, 31)
                )
                assertTrue(
                    restored.recordOperation(submitted, PrivilegedInstallPolicy.Step.COMMIT_ACK, 31)
                )
                // A returned commit success still does not mark the app installed.
                assertEquals(
                    DownloadStatus.AWAITING_INSTALL,
                    db.downloadDao().findDownload(packageName)?.status
                )
                assertEquals(
                    ExternalInstallPolicy.Phase.SUBMITTED,
                    restored.external(packageName)?.phase
                )
                assertTrue(
                    !restored.recordOperation(initial, PrivilegedInstallPolicy.Step.COMMIT_ACK, 31)
                )
            } finally {
                db.close()
                context.deleteDatabase(name)
            }
        }

    @Test
    fun externalChildRestartOrderingAndCancellation() = runBlocking(Dispatchers.IO) {
        val name = "aurx-m06-external-chain-${UUID.randomUUID()}.db"

        fun open() = Room.databaseBuilder(context, AuroraDatabase::class.java, name)
            .openHelperFactory(ForkOpenHelperFactory)
            .addTypeConverter(DownloadConverter(Json))
            .addTypeConverter(AccountConverter())
            .addMigrations(ForkSchema.LEGACY_17_TO_16)
            .addCallback(ForkSchema.CALLBACK).build()
        var db = open()
        try {
            db.openHelper.writableDatabase.execSQL(
                """
                INSERT INTO download (packageName,versionCode,offerType,isInstalled,displayName,iconURL,size,id,
                downloadStatus,progress,speed,timeRemaining,totalFiles,downloadedFiles,fileList,sharedLibs,targetSdk,downloadedAt,requiresGMS)
                VALUES (?,1,0,0,'test','',0,0,'COMPLETED',100,0,0,1,1,'[]','[]',23,100,0)
                """.trimIndent(),
                arrayOf(packageName)
            )
            val ledger = InstallLedger(db)
            val row = checkNotNull(db.downloadDao().findDownload(packageName))
            val specs = listOf(
                InstallLedger.ChildSpec("com.example.libone", 2, identity, digest),
                InstallLedger.ChildSpec("com.example.libtwo", 3, identity, digest)
            )
            val parent =
                checkNotNull(
                    ledger.beginExternal(
                        row,
                        ExternalInstallPolicy.Backend.ROOT,
                        identity,
                        digest,
                        children = specs
                    )
                )
            val children = ledger.externalChildren(parent)
            val submitted = ExternalInstallPolicy.Phase.SUBMITTED
            val reconciled = ExternalInstallPolicy.Phase.RECONCILED
            val cancelled = ExternalInstallPolicy.Phase.CANCELLED
            assertNull(ledger.advanceExternal(parent, submitted))
            assertNull(ledger.advanceExternalChild(parent, children[1], submitted))
            assertTrue(ledger.ownsTarget(specs[0].packageName))
            val first = checkNotNull(ledger.advanceExternalChild(parent, children[0], submitted))
            assertTrue(
                ledger.recordChildOperation(parent, first, PrivilegedInstallPolicy.Step.CREATING)
            )
            assertTrue(
                ledger.recordChildOperation(parent, first, PrivilegedInstallPolicy.Step.WRITING, 77)
            )
            assertTrue(
                ledger.recordChildOperation(
                    parent,
                    first,
                    PrivilegedInstallPolicy.Step.COMMITTING,
                    77
                )
            )
            assertTrue(
                ledger.recordChildOperation(
                    parent,
                    first,
                    PrivilegedInstallPolicy.Step.COMMIT_ACK,
                    77
                )
            )
            assertNull(ledger.advanceExternalChild(parent, first, cancelled))
            checkNotNull(ledger.advanceExternalChild(parent, first, reconciled))
            db.close()
            db = open()
            val recovered = InstallLedger(db)
            val restored = recovered.externalChildren(parent)
            assertEquals(reconciled, restored[0].phase)
            assertNotEquals(restored[0].nonce, restored[1].nonce)
            assertNull(recovered.advanceExternalChild(parent, first, reconciled))
            assertNull(recovered.advanceExternal(parent, submitted))
            assertTrue(recovered.ownsTarget(specs[0].packageName))
            val second =
                checkNotNull(recovered.advanceExternalChild(parent, restored[1], submitted))
            assertTrue(
                recovered.recordChildOperation(
                    parent,
                    second,
                    PrivilegedInstallPolicy.Step.CREATING
                )
            )
            val requested =
                checkNotNull(
                    recovered.advanceExternalChild(
                        parent,
                        second,
                        ExternalInstallPolicy.Phase.CANCEL_REQUESTED
                    )
                )
            assertNull(recovered.advanceExternal(parent, cancelled))
            assertNull(recovered.advanceExternalChild(parent, requested, cancelled))
            // Matching installed bytes can settle the child, but must not start the cancelled parent.
            checkNotNull(recovered.advanceExternalChild(parent, requested, reconciled))
            assertEquals(cancelled, recovered.external(packageName)?.phase)
            assertEquals(
                DownloadStatus.CANCELLED,
                db.downloadDao().findDownload(packageName)?.status
            )
            assertNull(recovered.advanceExternal(parent, submitted))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
