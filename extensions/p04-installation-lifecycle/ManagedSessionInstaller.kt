/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.content.IntentCompat
import androidx.core.content.getSystemService
import androidx.core.content.pm.PackageInfoCompat
import com.aurora.Constants
import com.aurora.gplayapi.model.AppFile
import com.aurora.store.R
import com.aurora.store.data.activity.InstallActivity
import com.aurora.store.aurx.download.DownloadLease
import com.aurora.store.aurx.download.DownloadVerification
import com.aurora.store.aurx.installation.InstallAttemptPolicy.Phase
import com.aurora.store.aurx.verification.ApkSetVerifier
import com.aurora.store.aurx.verification.VerifiedApkSet
import com.aurora.store.data.installer.AppInstaller.Companion.ACTION_INSTALL_STATUS
import com.aurora.store.data.installer.AppInstaller.Companion.EXTRA_DISPLAY_NAME
import com.aurora.store.data.installer.AppInstaller.Companion.EXTRA_PACKAGE_NAME
import com.aurora.store.data.installer.AppInstaller.Companion.EXTRA_VERSION_CODE
import com.aurora.store.data.receiver.InstallerStatusReceiver
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.download.Download
import com.aurora.store.util.NotificationUtil
import com.aurora.store.util.PackageUtil
import com.aurora.store.util.PathUtil
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Managed application sessions and durable ordered static-library prerequisites. */
@Singleton
class ManagedSessionInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val ledger: InstallLedger,
    private val verification: DownloadVerification,
    private val verifier: ApkSetVerifier
) {
    private val installer get() = context.packageManager.packageInstaller

    internal suspend fun proofFor(download: Download, target: String, version: Long, files: List<AppFile>): VerifiedApkSet {
        val apks = files.filter { it.type == AppFile.Type.BASE || it.type == AppFile.Type.SPLIT }
        require(apks.count { it.type == AppFile.Type.BASE } == 1)
        val inputs = apks.map { file ->
            val source = PathUtil.getLocalFile(context, file, download)
            val hash = if (file.sha256.isNotBlank()) {
                file.sha256.lowercase(java.util.Locale.ROOT)
            } else {
                // Bind both digests to one read. The staging verifier then checks the same SHA-256.
                val sha1 = MessageDigest.getInstance("SHA-1")
                val sha256 = MessageDigest.getInstance("SHA-256")
                var total = 0L
                source.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= file.size)
                        sha1.update(buffer, 0, count)
                        sha256.update(buffer, 0, count)
                    }
                }
                require(total == file.size && hex(sha1.digest()).equals(file.sha1, true))
                hex(sha256.digest())
            }
            ApkSetVerifier.Input(source, file.size, hash)
        }
        return verifier.verify(ApkSetVerifier.Request(target, version, inputs))
    }

    private fun digests(proof: VerifiedApkSet): String = proof.artifacts.map { it.sha256 }.sorted().joinToString(",")

    /** Bind the ordered chain to the parent identity, including its exact required targets. */
    internal fun chainIdentity(parent: String, children: List<InstallLedger.ChildSpec>): String =
        if (children.isEmpty()) parent else hex(MessageDigest.getInstance("SHA-256").digest(
            (listOf("aurx-install-chain-v1", parent) + children.flatMap {
                listOf(it.packageName, it.version.toString(), it.identity, it.digests)
            }).joinToString("\n").toByteArray(Charsets.UTF_8)
        ))

    /** Caller holds the package's transfer lease. No mutable cache path is handed to the session. */
    internal suspend fun install(download: Download): Boolean = withContext(Dispatchers.IO) {
        require(download.sharedLibs.size <= 64)
        verification.validatePaths(context, download)
        val children = download.sharedLibs.map { lib ->
            proofFor(download, lib.packageName, lib.versionCode, lib.fileList).use { proof ->
                InstallLedger.ChildSpec(lib.packageName, lib.versionCode, proof.identity, digests(proof))
            }
        }
        val record = proofFor(download, download.packageName, download.versionCode, download.fileList).use { proof ->
            val admitted = ledger.begin(download, chainIdentity(proof.identity, children), digests(proof), children)
                ?: return@withContext false
            if (children.isEmpty()) return@withContext stageParent(download, admitted, proof)
            admitted
        }
        resumeChain(record, download)
        ledger.get(record.packageName)?.let { it.nonce == record.nonce && (it.phase.active || it.phase in setOf(Phase.SUCCEEDED, Phase.RECONCILED)) } == true
    }

    private suspend fun stageParent(download: Download, initial: InstallLedger.Record, proof: VerifiedApkSet): Boolean {
        var record = initial
        var created: Int? = null
        var committing = false
        return try {
            currentCoroutineContext().ensureActive()
            val parameters = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(download.packageName)
                setSize(proof.artifacts.sumOf { it.bytes })
                setInstallLocation(PackageInfo.INSTALL_LOCATION_AUTO)
                if (Build.VERSION.SDK_INT >= 24) setOriginatingUid(Process.myUid())
                if (Build.VERSION.SDK_INT >= 26) setInstallReason(PackageManager.INSTALL_REASON_USER)
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
                if (Build.VERSION.SDK_INT >= 34) {
                    setInstallerPackageName(context.packageName)
                    setRequestUpdateOwnership(true)
                    setApplicationEnabledSettingPersistent()
                }
            }
            val sessionId = installer.createSession(parameters)
            created = sessionId
            record = checkNotNull(ledger.advance(record, Phase.STAGING, sessionId))
            installer.openSession(sessionId).use { session ->
                proof.artifacts.forEachIndexed { index, artifact ->
                    currentCoroutineContext().ensureActive()
                    session.openWrite("$index.apk", 0, artifact.bytes).use { output ->
                        proof.writeVerified(artifact.split, output)
                        session.fsync(output)
                    }
                }
                currentCoroutineContext().ensureActive()
                val callback = callback(download, record)
                // Once persisted, commit may have reached the OS even if the process dies or
                // the binder throws. Never abandon or submit it twice on this uncertain path.
                record = checkNotNull(ledger.advance(record, Phase.COMMITTING))
                committing = true
                session.commit(callback.intentSender)
            }
            true
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                // Cancellation may arrive after the transaction committed but before its
                // suspended result was assigned. Re-read the durable phase first.
                val actual = ledger.get(download.packageName)
                if (actual?.nonce == record.nonce) {
                    record = actual
                    committing = committing || actual.phase in setOf(Phase.COMMITTING, Phase.PENDING, Phase.SUCCEEDED, Phase.RECONCILED)
                }
                if (!committing && record.phase.active) {
                    val abandoned = created == null || runCatching {
                        installer.abandonSession(checkNotNull(created))
                        installer.getSessionInfo(checkNotNull(created)) == null
                    }.getOrDefault(false)
                    if (abandoned) ledger.advance(record, Phase.FAILED)?.let { notifyFailure(it) }
                }
            }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            // A commit with unknown outcome remains owned until callback/reconciliation.
            committing
        }
    }

    /** Re-enter only under the owner lease. The child nonce is distinct from the parent nonce. */
    private suspend fun resumeChain(record: InstallLedger.Record, download: Download) {
        verification.validatePaths(context, download)
        val children = ledger.children(record)
        if (record.phase != Phase.PREPARING || children.isEmpty()) return
        val next = InstallAttemptPolicy.nextChild(children.map { it.phase })?.let { children[it] }
        if (next == null) {
            // Parent staging is permitted only after every recorded prerequisite completed.
            if (installer.mySessions.any { it.appPackageName == null || it.appPackageName == record.packageName }) return
            try {
                proofFor(download, download.packageName, download.versionCode, download.fileList).use { proof ->
                    require(record.identity == chainIdentity(proof.identity, children.map { it.spec }) && record.digests == digests(proof))
                    stageParent(download, record, proof)
                }
            } catch (failure: kotlinx.coroutines.CancellationException) {
                throw failure
            } catch (_: Exception) {
                // Re-read after a possible commit; never overwrite an uncertain session.
                if (ledger.get(record.packageName) == record) interrupted(record)
            }
            return
        }
        val targetLease = DownloadLease.acquire(context.noBackupFilesDir, next.spec.packageName) ?: return
        targetLease.use {
            if (ledger.external(next.spec.packageName)?.phase?.active == true) return@use
            when (next.phase) {
                Phase.PREPARING -> {
                    // A platform session may have been created before its durable ID was saved.
                    // Never claim or abandon an unknown session by package name.
                    if (installer.mySessions.any { it.appPackageName == null || it.appPackageName == next.spec.packageName }) return@use
                    val lib = download.sharedLibs.singleOrNull { it.packageName == next.spec.packageName && it.versionCode == next.spec.version }
                    if (lib == null) {
                        // The original Room roster must still be available for unfinished steps.
                        ledger.advanceChild(record, next, Phase.INTERRUPTED)
                        notifyChainFailure(record)
                        return@use
                    }
                    try {
                        proofFor(download, lib.packageName, lib.versionCode, lib.fileList).use { proof ->
                            require(proof.identity == next.spec.identity && digests(proof) == next.spec.digests)
                            stageChild(download, record, next, proof)
                        }
                    } catch (failure: kotlinx.coroutines.CancellationException) {
                        throw failure
                    } catch (_: Exception) {
                        if (ledger.get(record.packageName) == record && ledger.children(record).getOrNull(next.position) == next) {
                            ledger.advanceChild(record, next, Phase.FAILED)
                            notifyChainFailure(record)
                        }
                    }
                }
                Phase.STAGING, Phase.COMMITTING, Phase.PENDING -> {
                    val id = checkNotNull(next.session)
                    val info = installer.getSessionInfo(id)
                    if (info != null) {
                        if (next.phase == Phase.STAGING && info.appPackageName == next.spec.packageName) {
                            installer.abandonSession(id)
                            if (installer.getSessionInfo(id) == null) {
                                ledger.advanceChild(record, next, Phase.INTERRUPTED)
                                notifyChainFailure(record)
                            }
                        }
                    } else if (next.phase != Phase.STAGING && installedMatches(next.spec.packageName, next.spec.version, next.spec.digests)) {
                        if (ledger.advanceChild(record, next, Phase.RECONCILED) != null) clearConfirmation(childCallbackUri(record, next))
                    } else if (next.phase == Phase.STAGING || System.currentTimeMillis() - next.updatedAt >= 60_000L) {
                        if (ledger.advanceChild(record, next, Phase.INTERRUPTED) != null) clearConfirmation(childCallbackUri(record, next))
                        notifyChainFailure(record)
                    }
                }
                else -> error("Invalid unfinished child state")
            }
        }
    }

    private suspend fun stageChild(download: Download, record: InstallLedger.Record, initial: InstallLedger.Child, proof: VerifiedApkSet) {
        var child = initial
        var created: Int? = null
        var committing = false
        try {
            currentCoroutineContext().ensureActive()
            val parameters = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(initial.spec.packageName)
                setSize(proof.artifacts.sumOf { it.bytes })
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_STORE)
            }
            val sessionId = installer.createSession(parameters)
            created = sessionId
            child = checkNotNull(ledger.advanceChild(record, child, Phase.STAGING, sessionId))
            installer.openSession(sessionId).use { session ->
                proof.artifacts.forEachIndexed { index, artifact ->
                    currentCoroutineContext().ensureActive()
                    session.openWrite("$index.apk", 0, artifact.bytes).use { output ->
                        proof.writeVerified(artifact.split, output)
                        session.fsync(output)
                    }
                }
                currentCoroutineContext().ensureActive()
                val intent = Intent(context, InstallerStatusReceiver::class.java).apply {
                    action = ACTION_INSTALL_STATUS
                    setPackage(context.packageName)
                    data = childCallbackUri(record, child)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    putExtra(EXTRA_PACKAGE_NAME, child.spec.packageName)
                    putExtra(EXTRA_VERSION_CODE, child.spec.version)
                    putExtra(EXTRA_DISPLAY_NAME, download.displayName)
                }
                val callback = checkNotNull(PendingIntentCompat.getBroadcast(context, sessionId, intent, PendingIntent.FLAG_UPDATE_CURRENT, true))
                child = checkNotNull(ledger.advanceChild(record, child, Phase.COMMITTING))
                committing = true
                session.commit(callback.intentSender)
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                if (ledger.get(record.packageName) == record) {
                    val actual = ledger.children(record).getOrNull(initial.position)
                    if (actual?.nonce == initial.nonce) {
                        child = actual
                        committing = committing || child.phase in setOf(Phase.COMMITTING, Phase.PENDING, Phase.SUCCEEDED, Phase.RECONCILED)
                        if (!committing && child.phase.active) {
                            val abandoned = created == null || runCatching {
                                installer.abandonSession(checkNotNull(created))
                                installer.getSessionInfo(checkNotNull(created)) == null
                            }.getOrDefault(false)
                            if (abandoned) {
                                ledger.advanceChild(record, child, Phase.FAILED)
                                notifyChainFailure(record)
                            }
                        }
                    }
                }
            }
            if (failure is kotlinx.coroutines.CancellationException) throw failure
        }
    }

    private fun childCallbackUri(record: InstallLedger.Record, child: InstallLedger.Child): Uri =
        Uri.Builder().scheme(SCHEME).authority("child").appendPath(record.packageName).appendPath(record.version.toString())
            .appendPath(record.generation.toString()).appendPath(record.nonce).appendPath(child.nonce)
            .appendPath(child.spec.packageName).appendPath(child.spec.version.toString()).appendPath(checkNotNull(child.session).toString()).build()

    private suspend fun handleChild(intent: Intent, data: Uri): Boolean {
        val parts = data.pathSegments
        if (parts.size != 8) return false
        val owner = parts[0]
        val version = parts[1].toLongOrNull() ?: return false
        val generation = parts[2].toLongOrNull() ?: return false
        val parentNonce = parts[3]
        val childNonce = parts[4]
        val target = parts[5]
        val targetVersion = parts[6].toLongOrNull() ?: return false
        val session = parts[7].toIntOrNull() ?: return false
        if (version <= 0 || generation <= 0 || targetVersion <= 0 || session < 0 ||
            !InstallAttemptPolicy.validNonce(parentNonce) || !InstallAttemptPolicy.validNonce(childNonce) ||
            !com.aurora.store.aurx.download.TransferPolicy.validPackage(owner) || !com.aurora.store.aurx.download.TransferPolicy.validPackage(target) ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != session ||
            intent.getStringExtra(EXTRA_PACKAGE_NAME) != target || intent.getLongExtra(EXTRA_VERSION_CODE, -1) != targetVersion) return false
        val record = ledger.get(owner) ?: return false
        if (record.version != version || record.generation != generation || record.nonce != parentNonce || record.phase != Phase.PREPARING) return false
        val child = ledger.children(record).firstOrNull { it.nonce == childNonce } ?: return false
        if (child.session != session || data != childCallbackUri(record, child)) return false
        val next = when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> Phase.PENDING
            PackageInstaller.STATUS_SUCCESS -> Phase.SUCCEEDED
            PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_BLOCKED, PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE, PackageInstaller.STATUS_FAILURE_TIMEOUT -> Phase.FAILED
            else -> return false
        }
        val accepted = ledger.acceptChildCallback(owner, version, generation, parentNonce, childNonce, target, targetVersion, session, next)
        if (next == Phase.PENDING) {
            publishConfirmation(intent, data)
            return accepted != null
        }
        if (accepted == null) return false
        clearConfirmation(data)
        if (accepted.phase == Phase.FAILED) notifyChainFailure(record)
        // The existing download heartbeat drives the next child/parent from the durable state.
        return false
    }

    /** Only a current, owned pending session may reopen the OS-provided confirmation. */
    private suspend fun pendingOwner(uri: Uri): InstallLedger.Record? {
        if (uri.scheme != SCHEME) return null
        val parts = uri.pathSegments
        val owner = parts.firstOrNull() ?: return null
        if (!com.aurora.store.aurx.download.TransferPolicy.validPackage(owner)) return null
        val record = ledger.get(owner) ?: return null
        if (ledger.current(record)?.status != DownloadStatus.AWAITING_INSTALL) return null
        val session = if (uri.authority == "status" && parts.size == 5) {
            if (record.phase != Phase.PENDING || record.session == null ||
                uri != callbackUri(owner, record.version, record.generation, record.nonce, record.session)) return null
            checkNotNull(record.session) to owner
        } else if (uri.authority == "child" && parts.size == 8 && record.phase == Phase.PREPARING) {
            val child = ledger.children(record).firstOrNull { it.nonce == parts[4] } ?: return null
            if (child.phase != Phase.PENDING || child.session == null || uri != childCallbackUri(record, child)) return null
            checkNotNull(child.session) to child.spec.packageName
        } else return null
        return record.takeIf { installer.getSessionInfo(session.first)?.appPackageName == session.second }
    }

    private fun confirmationTag(uri: Uri): String = "aurx-confirmation:$uri"

    private fun clearConfirmation(uri: Uri) {
        context.getSystemService<NotificationManager>()?.cancel(confirmationTag(uri), 0)
    }

    /** The immutable PendingIntent retains Android's actual confirmation token in the OS. */
    private suspend fun publishConfirmation(intent: Intent, uri: Uri) {
        val record = pendingOwner(uri) ?: return
        val row = ledger.current(record) ?: return
        val confirmation = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
        val wrapper = Intent(context, InstallActivity::class.java).apply {
            action = CONFIRM_ACTION
            data = uri
            putExtra(Intent.EXTRA_INTENT, confirmation)
        }
        val pending = PendingIntentCompat.getActivity(context, 0, wrapper, PendingIntent.FLAG_UPDATE_CURRENT, false) ?: return
        val notification = NotificationCompat.Builder(context, Constants.NOTIFICATION_CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_aurora).setContentTitle(row.displayName)
            .setContentText(context.getString(R.string.notification_install_prompt_pending))
            .setContentIntent(pending).setAutoCancel(false)
            .addAction(R.drawable.ic_install, context.getString(R.string.action_install), pending).build()
        context.getSystemService<NotificationManager>()?.notify(confirmationTag(uri), 0, notification)
    }

    internal suspend fun confirmation(intent: Intent): Intent? = withContext(Dispatchers.IO) {
        if (intent.action != CONFIRM_ACTION) return@withContext null
        val uri = intent.data ?: return@withContext null
        if (pendingOwner(uri) == null) {
            clearConfirmation(uri)
            return@withContext null
        }
        IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let { original ->
            Intent(original).apply {
                putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
                putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, context.packageName)
            }
        }
    }

    /** Reopen an existing system confirmation token, never reconstruct or recommit the session. */
    internal suspend fun reopenPending(download: Download): Boolean {
        val record = ledger.get(download.packageName) ?: return false
        if (record.version != download.versionCode || record.generation != download.downloadedAt) return false
        val uri = if (record.phase == Phase.PENDING && record.session != null) {
            callbackUri(record.packageName, record.version, record.generation, record.nonce, record.session)
        } else if (record.phase == Phase.PREPARING) {
            val child = ledger.children(record).firstOrNull { it.phase == Phase.PENDING } ?: return false
            childCallbackUri(record, child)
        } else return false
        if (pendingOwner(uri) == null) return false
        val wrapper = Intent(context, InstallActivity::class.java).apply { action = CONFIRM_ACTION; data = uri }
        val token = PendingIntentCompat.getActivity(context, 0, wrapper, PendingIntent.FLAG_NO_CREATE, false) ?: return false
        return runCatching { token.send(); true }.getOrDefault(false)
    }

    /** An exact user cancellation may abandon an unsubmitted session; uncertain commits stay owned. */
    internal suspend fun cancel(download: Download): Boolean = withContext(Dispatchers.IO) {
        val lease = DownloadLease.acquire(context.noBackupFilesDir, download.packageName) ?: return@withContext false
        lease.use {
            val record = ledger.get(download.packageName) ?: return@withContext false
            if (record.version != download.versionCode || record.generation != download.downloadedAt || !record.phase.active || ledger.current(record) == null) return@withContext false
            val child = if (record.phase == Phase.PREPARING) ledger.children(record).firstOrNull {
                it.phase !in setOf(Phase.SUCCEEDED, Phase.RECONCILED)
            } else null
            val phase = child?.phase ?: record.phase
            val session = child?.session ?: record.session
            val target = child?.spec?.packageName ?: record.packageName
            if (phase == Phase.COMMITTING) return@withContext false
            if (phase == Phase.PENDING) {
                // Explicit request to abandon only this known pending session. A terminal platform
                // callback or digest reconciliation still owns the final result if commit wins.
                if (session != null && installer.getSessionInfo(session)?.appPackageName == target) {
                    runCatching { installer.abandonSession(session) }
                }
                return@withContext false
            }
            if (phase !in setOf(Phase.PREPARING, Phase.STAGING)) return@withContext false
            val targetLease = if (child == null) null else DownloadLease.acquire(context.noBackupFilesDir, target)
            if (child != null && targetLease == null) return@withContext false
            try {
                if (session == null) {
                    if (installer.mySessions.any { it.appPackageName == null || it.appPackageName == target }) return@withContext false
                } else {
                    val info = installer.getSessionInfo(session)
                    if (info != null) {
                        if (info.appPackageName != target) return@withContext false
                        installer.abandonSession(session)
                        if (installer.getSessionInfo(session) != null) return@withContext false
                    }
                }
                ledger.cancelUnsubmitted(record, child)
            } finally {
                targetLease?.close()
            }
        }
    }

    private fun callback(download: Download, record: InstallLedger.Record): PendingIntent {
        val session = checkNotNull(record.session)
        val intent = Intent(context, InstallerStatusReceiver::class.java).apply {
            action = ACTION_INSTALL_STATUS
            setPackage(context.packageName)
            data = callbackUri(record.packageName, record.version, record.generation, record.nonce, session)
            putExtra(PackageInstaller.EXTRA_SESSION_ID, session)
            putExtra(EXTRA_PACKAGE_NAME, download.packageName)
            putExtra(EXTRA_VERSION_CODE, download.versionCode)
            putExtra(EXTRA_DISPLAY_NAME, download.displayName)
        }
        return checkNotNull(PendingIntentCompat.getBroadcast(context, session, intent, PendingIntent.FLAG_UPDATE_CURRENT, true))
    }

    /** Status callbacks are accepted only against the persisted generation, nonce and session ID. */
    internal suspend fun handle(intent: Intent): Boolean {
        val data = intent.data ?: return false
        if (data.scheme == SCHEME && data.authority == "child") return handleChild(intent, data)
        val parts = data.pathSegments
        if (data.scheme != SCHEME || data.authority != "status" || parts.size != 5) return false
        val packageName = parts[0]
        val version = parts[1].toLongOrNull() ?: return false
        val generation = parts[2].toLongOrNull() ?: return false
        val nonce = parts[3]
        val session = parts[4].toIntOrNull() ?: return false
        if (!com.aurora.store.aurx.download.TransferPolicy.validPackage(packageName) || version <= 0 || generation <= 0 || session < 0 ||
            !InstallAttemptPolicy.validNonce(nonce) || data != callbackUri(packageName, version, generation, nonce, session) ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != session ||
            intent.getStringExtra(EXTRA_PACKAGE_NAME) != packageName || intent.getLongExtra(EXTRA_VERSION_CODE, -1) != version
        ) return false
        return when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // A duplicate prompt for the same session is not delivered again.
                val accepted = ledger.acceptCallback(packageName, version, generation, nonce, session, Phase.PENDING)
                publishConfirmation(intent, data)
                accepted != null
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // The exact session received only verified staged bytes. Do not infer success
                // from a package-only event or even from an installed version alone.
                ledger.acceptCallback(packageName, version, generation, nonce, session, Phase.SUCCEEDED)?.let { record ->
                    clearConfirmation(data)
                    ledger.current(record)?.let { NotificationUtil.notifyInstalled(context, it.displayName, it.packageName) }
                }
                false
            }
            PackageInstaller.STATUS_FAILURE, PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_BLOCKED, PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE, PackageInstaller.STATUS_FAILURE_TIMEOUT -> {
                ledger.acceptCallback(packageName, version, generation, nonce, session, Phase.FAILED)?.let {
                    clearConfirmation(data)
                    notifyFailure(it)
                }
                false
            }
            else -> false
        }
    }

    private suspend fun notifyChainFailure(owner: InstallLedger.Record) {
        val current = ledger.get(owner.packageName) ?: return
        if (current.nonce == owner.nonce && current.phase in setOf(Phase.FAILED, Phase.INTERRUPTED)) notifyFailure(current)
    }

    private suspend fun notifyFailure(record: InstallLedger.Record) {
        val row = ledger.current(record) ?: return
        val notice = NotificationUtil.getDownloadNotification(context, row.copy(status = DownloadStatus.FAILED),
            message = context.getString(com.aurora.store.R.string.installer_status_failure))
        context.getSystemService<NotificationManager>()?.notify(row.packageName.hashCode(), notice)
        NotificationUtil.refreshGroupSummaries(context)
    }

    private suspend fun interrupted(record: InstallLedger.Record) {
        val retired = ledger.advance(record, Phase.INTERRUPTED)
        if (retired != null) notifyFailure(retired) else ledger.retireOrphan(record)
    }

    /** Restart reconciliation never blindly recommits a session or claims success by version alone. */
    internal suspend fun reconcile() = withContext(Dispatchers.IO) {
        for (entry in ledger.records()) {
            val lease = DownloadLease.acquire(context.noBackupFilesDir, entry.packageName) ?: continue
            try {
                lease.use {
                    val record = ledger.get(entry.packageName) ?: return@use
                    if (record != entry) return@use
                    if (record.phase == Phase.PREPARING && ledger.children(record).isNotEmpty()) {
                        val row = ledger.current(record)
                        if (row != null && row.status in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) {
                            resumeChain(record, row)
                        } else {
                            // Unknown OS operations are preserved; never stage against a removed/replaced generation.
                            val children = ledger.children(record)
                            val targets = setOf(record.packageName) + children.map { it.spec.packageName }
                            if (children.none { it.phase in setOf(Phase.STAGING, Phase.COMMITTING, Phase.PENDING) } &&
                                installer.mySessions.none { it.appPackageName == null || it.appPackageName in targets }) {
                                ledger.retireOrphan(record)
                            }
                        }
                        return@use
                    }
                    val id = record.session
                    val sessions = installer.mySessions
                    if (id == null) {
                        // createSession and durable ID binding are not atomic. Preserve any unknown
                        // matching session instead of abandoning another backend's work.
                        if (sessions.none { it.appPackageName == null || it.appPackageName == record.packageName }) {
                            interrupted(record)
                        }
                        return@use
                    }
                    val info = installer.getSessionInfo(id)
                    if (info != null) {
                        if (record.phase == Phase.STAGING && info.appPackageName == record.packageName) {
                            installer.abandonSession(id)
                            if (installer.getSessionInfo(id) == null) interrupted(record)
                        }
                        return@use
                    }
                    val success = record.phase in setOf(Phase.COMMITTING, Phase.PENDING) && installedMatches(record)
                    if (success) {
                        val completed = ledger.advance(record, Phase.RECONCILED)
                        if (completed == null) ledger.retireOrphan(record)
                        else {
                            clearConfirmation(callbackUri(record.packageName, record.version, record.generation, record.nonce, id))
                            ledger.current(completed)?.let { NotificationUtil.notifyInstalled(context, it.displayName, it.packageName) }
                        }
                    } else if (record.phase !in setOf(Phase.COMMITTING, Phase.PENDING) ||
                        System.currentTimeMillis() - record.updatedAt >= 60_000L
                    ) interrupted(record)
                }
            } catch (failure: kotlinx.coroutines.CancellationException) {
                throw failure
            } catch (failure: Exception) {
                android.util.Log.w("AurxInstall", "Reconciliation deferred (${failure.javaClass.simpleName})")
            }
        }
    }

    private fun installedMatches(record: InstallLedger.Record): Boolean = installedMatches(record.packageName, record.version, record.digests)

    internal fun installedMatches(packageName: String, version: Long, expectedDigests: String): Boolean = runCatching {
        // Static library versions may coexist. Query the exact package version where public APIs support it.
        val info = if (Build.VERSION.SDK_INT >= 28) {
            context.packageManager.getPackageInfo(VersionedPackage(packageName, version), 0)
        } else if (Build.VERSION.SDK_INT >= 26 && version <= Int.MAX_VALUE) {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(VersionedPackage(packageName, version.toInt()), 0)
        } else PackageUtil.getPackageInfo(context, packageName)
        if (PackageInfoCompat.getLongVersionCode(info) != version) return@runCatching false
        val app = requireNotNull(info.applicationInfo)
        val paths = listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty().filterNotNull()
        paths.isNotEmpty() && paths.size <= 256 && paths.map { ApkSetVerifier.digest(File(it)) }
            .sorted().joinToString(",") == expectedDigests
    }.getOrDefault(false)

    companion object {
        internal const val SCHEME = "aurx-install-session"
        internal const val CONFIRM_ACTION = "com.aurora.store.aurx.CONFIRM_INSTALL"

        internal fun callbackUri(packageName: String, version: Long, generation: Long, nonce: String, session: Int): Uri =
            Uri.Builder().scheme(SCHEME).authority("status").appendPath(packageName).appendPath(version.toString())
                .appendPath(generation.toString()).appendPath(nonce).appendPath(session.toString()).build()

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
