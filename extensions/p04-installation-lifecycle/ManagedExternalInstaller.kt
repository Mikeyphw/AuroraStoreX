/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import android.app.NotificationManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.core.content.FileProvider
import androidx.core.content.getSystemService
import com.aurora.store.AuroraApp
import com.aurora.store.BuildConfig
import com.aurora.store.R
import com.aurora.store.aurx.download.DownloadCachePolicy
import com.aurora.store.aurx.download.DownloadLease
import com.aurora.store.aurx.installation.ExternalInstallPolicy.Backend
import com.aurora.store.aurx.installation.ExternalInstallPolicy.Phase
import com.aurora.store.aurx.verification.VerifiedApkSet
import com.aurora.store.data.installer.AMInstaller
import com.aurora.store.data.installer.AppInstaller
import com.aurora.store.data.installer.MicroGInstaller
import com.aurora.store.data.installer.NativeInstaller
import com.aurora.store.data.installer.RootInstaller
import com.aurora.store.data.installer.ServiceInstaller
import com.aurora.store.data.installer.ShizukuInstaller
import com.aurora.store.data.installer.base.IInstaller
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.download.Download
import com.aurora.store.util.NotificationUtil
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Durable external handoff; no claim about another application's internal install transaction. */
@Singleton
class ManagedExternalInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val ledger: InstallLedger,
    private val proofs: ManagedSessionInstaller
) {
    internal fun backend(installer: IInstaller): Backend? = when (installer) {
        is NativeInstaller -> Backend.NATIVE
        is AMInstaller -> Backend.AM
        is MicroGInstaller -> Backend.MICROG
        is RootInstaller -> Backend.ROOT
        is ShizukuInstaller -> Backend.SHIZUKU
        is ServiceInstaller -> Backend.SERVICE
        else -> null
    }

    private fun directory(nonce: String): File {
        require(InstallAttemptPolicy.validNonce(nonce))
        val root = File(context.filesDir.canonicalFile, "aurx-install-handoffs")
        require(root.absoluteFile == root.canonicalFile)
        return File(root, nonce).also { require(it.absoluteFile == it.canonicalFile) }
    }

    private fun uri(file: File): Uri = FileProvider.getUriForFile(
        context, "${BuildConfig.APPLICATION_ID}.fileProvider", file
    )

    /** Never reuse a nonce directory. All published copies come directly from the M04 proof. */
    private fun materialize(record: InstallLedger.External, proof: VerifiedApkSet): List<File> =
        ExternalHandoffFiles.materialize(directory(record.nonce), proof.artifacts.map {
            ExternalHandoffFiles.Artifact(it.split, it.bytes, it.sha256)
        }, record.backend == Backend.AM, proof::writeVerified)

    private fun buildIntent(backend: Backend, files: List<File>): Intent {
        val uris = files.map(::uri)
        val intent = when (backend) {
            Backend.NATIVE -> {
                @Suppress("DEPRECATION")
                Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                    setDataAndType(uris.single(), "application/vnd.android.package-archive")
                    // Do not let an unrelated application intercept the APK install intent.
                    val candidates = context.packageManager.queryIntentActivities(this, PackageManager.MATCH_DEFAULT_ONLY)
                        .filter { it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                    val preferred = resolveActivity(context.packageManager)
                    val target = candidates.firstOrNull { preferred != null && it.activityInfo.packageName == preferred.packageName &&
                        it.activityInfo.name == preferred.className } ?: candidates.singleOrNull()
                    requireNotNull(target)
                    setClassName(target.activityInfo.packageName, target.activityInfo.name)
                }
            }
            Backend.AM -> Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/x-apks"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                val target = listOf(AMInstaller.AM_PACKAGE_NAME, AMInstaller.AM_DEBUG_PACKAGE_NAME).firstOrNull {
                    setPackage(it)
                    resolveActivity(context.packageManager) != null
                }
                setPackage(requireNotNull(target))
            }
            Backend.MICROG -> MicroGInstaller.buildMicroGInstallIntent(ArrayList(uris))
            else -> error("Selected backend is not an activity handoff")
        }
        val grants = ClipData.newRawUri("Verified APK artifacts", uris.first())
        uris.drop(1).forEach { grants.addItem(ClipData.Item(it)) }
        intent.clipData = grants
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        require(intent.resolveActivity(context.packageManager) != null)
        return intent
    }

    private fun digests(proof: VerifiedApkSet): String = proof.artifacts.map { it.sha256 }.sorted().joinToString(",")

    /** Caller owns the parent package lease. Every required target is recorded before dispatch. */
    internal suspend fun install(download: Download, backend: Backend): Boolean = withContext(Dispatchers.IO) {
        val previous = ledger.external(download.packageName)
        if (previous != null && (previous.phase.active || !cleanup(previous))) return@withContext false
        require(download.sharedLibs.size <= 64)
        val children = download.sharedLibs.map { lib ->
            proofs.proofFor(download, lib.packageName, lib.versionCode, lib.fileList).use { proof ->
                require(ExternalInstallPolicy.supported(backend, Build.VERSION.SDK_INT, proof.artifacts.size, 0))
                InstallLedger.ChildSpec(lib.packageName, lib.versionCode, proof.identity, digests(proof))
            }
        }
        val initial = proofs.proofFor(download, download.packageName, download.versionCode, download.fileList).use { proof ->
            require(ExternalInstallPolicy.supported(backend, Build.VERSION.SDK_INT, proof.artifacts.size, 0))
            ledger.beginExternal(download, backend, proofs.chainIdentity(proof.identity, children), digests(proof), previous, children) ?: return@withContext false
        }
        resumeChain(initial, download)
        ledger.external(download.packageName)?.let { it.nonce == initial.nonce && (it.phase.active || it.phase == Phase.RECONCILED) } == true
    }

    private suspend fun submit(record: InstallLedger.External, proof: VerifiedApkSet, files: List<File>, intent: Intent?,
        persist: suspend (PrivilegedInstallPolicy.Step, Int?, Int?) -> Boolean) {
        when {
            record.backend.privileged -> {
                PrivilegedInstallPolicy.install(
                    Process.myUid() / 100_000,
                    proof.artifacts.map { PrivilegedInstallPolicy.Artifact(it.split, it.bytes) },
                    { step, session -> persist(step, session, null) },
                    { argv, writer -> ManagedPrivilegedCommands.execute(record.backend, argv, writer) },
                    proof::writeVerified,
                    // Keep API 23–25 root creation compatible; recovery of untagged sessions remains conservative.
                    if (Build.VERSION.SDK_INT >= 26) PrivilegedInstallPolicy.RecoveryTag(record.packageName, record.nonce) else null
                )
            }
            record.backend == Backend.SERVICE -> {
                if (!persist(PrivilegedInstallPolicy.Step.SERVICE_CALL, null, null)) return
                val uris = files.map(::uri)
                uris.forEach { context.grantUriPermission(ServiceInstaller.PRIVILEGED_EXTENSION_PACKAGE_NAME,
                    it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                val status = ManagedServiceHandoff(context).submit(record.packageName, files, uris)
                if (status != null && status in 0..8) {
                    val step = if (status == 0) PrivilegedInstallPolicy.Step.SERVICE_ACK else PrivilegedInstallPolicy.Step.SERVICE_REJECTED
                    persist(step, null, status)
                }
            }
            else -> withContext(Dispatchers.Main) { context.startActivity(checkNotNull(intent)) }
        }
    }

    /** Only PREPARING may materialize bytes. A crash after SUBMITTED never authorizes relaunch. */
    private fun prepare(record: InstallLedger.External, proof: VerifiedApkSet): Pair<List<File>, Intent?> {
        require(record.phase == Phase.PREPARING && record.identity == proof.identity && record.digests == digests(proof))
        require(ExternalInstallPolicy.supported(record.backend, Build.VERSION.SDK_INT, proof.artifacts.size, 0))
        // A partial materialization before dispatch is private and was never granted.
        check(revoke(record) && DownloadCachePolicy.remove(directory(record.nonce)))
        val files = if (record.backend.privileged) emptyList() else materialize(record, proof)
        val intent = if (!record.backend.privileged && record.backend != Backend.SERVICE) buildIntent(record.backend, files) else null
        return files to intent
    }

    private suspend fun stageParent(initial: InstallLedger.External, download: Download) {
        try {
            proofs.proofFor(download, download.packageName, download.versionCode, download.fileList).use { proof ->
                val specs = ledger.externalChildren(initial).map { it.spec }
                require(initial.identity == proofs.chainIdentity(proof.identity, specs) && initial.digests == digests(proof))
                if (proofs.installedMatches(initial.packageName, initial.version, initial.digests)) {
                    val matched = ledger.advanceExternal(initial, Phase.RECONCILED) ?: return
                    cleanup(matched)
                    ledger.externalCurrent(matched)?.let { NotificationUtil.notifyInstalled(context, it.displayName, it.packageName) }
                    return
                }
                // Activity launches from a background process may be dropped by Android.
                if (requiresActivity(initial.backend) && !AuroraApp.isForeground) {
                    ledger.parkExternal(initial)
                    return
                }
                val (files, intent) = prepare(initial.copy(identity = proof.identity), proof)
                val submitted = ledger.advanceExternal(initial, Phase.SUBMITTED) ?: return
                submit(submitted, proof, files, intent) { step, session, status -> ledger.recordOperation(submitted, step, session, status) }
                finishIfKnown(submitted, download)
            }
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                val actual = ledger.external(download.packageName)
                if (actual?.nonce == initial.nonce) {
                    if (actual.phase == Phase.PREPARING) {
                        ledger.advanceExternal(actual, Phase.FAILED)?.let { cleanup(it) }
                        notifyFailure(download)
                    } else if (actual.phase == Phase.SUBMITTED) finishIfKnown(actual, download)
                }
            }
            if (failure is CancellationException) throw failure
        }
    }

    /** Recover only a positively identified, unsealed pre-commit session; no blind recommit or ID reuse. */
    private suspend fun recoverPrivileged(record: InstallLedger.External, operation: InstallLedger.Operation?,
        persist: suspend (PrivilegedInstallPolicy.Step, Int) -> Boolean) {
        if (!record.backend.privileged || operation == null || operation.backend != record.backend ||
            operation.step !in setOf(PrivilegedInstallPolicy.Step.CREATING, PrivilegedInstallPolicy.Step.WRITING)) return
        try {
            val backend = record.backend
            val uidReply = ManagedPrivilegedCommands.execute(backend, listOf("id", "-u"), null)
            val uid = uidReply.stdout.trim().toIntOrNull() ?: return
            if (uidReply.exit != 0 || uidReply.stderr.isNotBlank() || (backend == Backend.ROOT && uid != 0) || uid !in setOf(0, 2000)) return
            val tag = PrivilegedInstallPolicy.RecoveryTag(record.packageName, record.nonce)
            val user = Process.myUid() / 100_000
            fun inspect(id: Int?): Int? = PrivilegedInstallPolicy.recoverableSession(
                ManagedPrivilegedCommands.execute(backend, listOf("dumpsys", "package", "installs"), null), tag, user, uid, id)
            val id = inspect(operation.session) ?: return
            if (operation.step == PrivilegedInstallPolicy.Step.CREATING && !persist(PrivilegedInstallPolicy.Step.WRITING, id)) return
            // Re-read after binding: any ambiguity, sealed state or identity change defers recovery.
            if (inspect(id) != id) return
            val reply = ManagedPrivilegedCommands.execute(backend, listOf("pm", "install-abandon", id.toString()), null)
            if (PrivilegedInstallPolicy.succeeded(reply) && reply.stderr.isBlank()) persist(PrivilegedInstallPolicy.Step.ABANDONED, id)
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            // No negative acknowledgement is inferred from missing/unsupported diagnostics or a timeout.
        }
    }

    private suspend fun recoverParent(record: InstallLedger.External) {
        recoverPrivileged(record, ledger.operation(record)) { step, id -> ledger.recordOperation(record, step, id) }
    }

    private suspend fun recoverChild(parent: InstallLedger.External, child: InstallLedger.ExternalChild) {
        recoverPrivileged(child.target(parent), ledger.childOperation(parent, child)) { step, id -> ledger.recordChildOperation(parent, child, step, id) }
    }

    private suspend fun finishChild(parent: InstallLedger.External, child: InstallLedger.ExternalChild, download: Download): Boolean {
        val target = child.target(parent)
        val next = when {
            proofs.installedMatches(target.packageName, target.version, target.digests) -> Phase.RECONCILED
            child.phase in setOf(Phase.SUBMITTED, Phase.CANCEL_REQUESTED) &&
                ExternalInstallPolicy.safeToRelease(parent.backend, ledger.childOperation(parent, child)?.step) ->
                if (child.phase == Phase.CANCEL_REQUESTED) Phase.CANCELLED else Phase.FAILED
            else -> return false
        }
        val finished = ledger.advanceExternalChild(parent, child, next) ?: return false
        cleanupTarget(finished.target(parent))
        if (next == Phase.FAILED) notifyFailure(download)
        return next == Phase.RECONCILED && child.phase != Phase.CANCEL_REQUESTED
    }

    /** A chain advances only after the current step independently matches its installed bytes. */
    private suspend fun resumeChain(parent: InstallLedger.External, download: Download) {
        while (ledger.external(parent.packageName) == parent && parent.phase == Phase.PREPARING) {
            val children = ledger.externalChildren(parent)
            val ordinal = ExternalInstallPolicy.nextChild(children.map { it.phase })
            if (ordinal == null) {
                if (children.any { it.phase != Phase.RECONCILED }) return
                // Do not install the parent against replaced/uninspectable prerequisite bytes.
                if (children.any { !proofs.installedMatches(it.spec.packageName, it.spec.version, it.spec.digests) }) {
                    ledger.advanceExternal(parent, Phase.FAILED)?.let { cleanup(it) }
                    notifyFailure(download)
                    return
                }
                stageParent(parent, download)
                return
            }
            val child = children[ordinal]
            val lease = DownloadLease.acquire(context.noBackupFilesDir, child.spec.packageName) ?: return
            val proceed = lease.use {
                if (child.phase in setOf(Phase.SUBMITTED, Phase.CANCEL_REQUESTED) &&
                    !proofs.installedMatches(child.spec.packageName, child.spec.version, child.spec.digests)) recoverChild(parent, child)
                if (finishChild(parent, child, download)) return@use true
                if (ledger.external(parent.packageName) != parent || child.phase != Phase.PREPARING) return@use false
                if (requiresActivity(parent.backend) && !AuroraApp.isForeground) {
                    ledger.parkExternal(parent)
                    return@use false
                }
                val lib = download.sharedLibs.singleOrNull { it.packageName == child.spec.packageName && it.versionCode == child.spec.version }
                try {
                    requireNotNull(lib)
                    proofs.proofFor(download, lib.packageName, lib.versionCode, lib.fileList).use { proof ->
                        val (files, intent) = prepare(child.target(parent), proof)
                        val submitted = ledger.advanceExternalChild(parent, child, Phase.SUBMITTED) ?: return@use false
                        submit(submitted.target(parent), proof, files, intent) { step, session, status ->
                            ledger.recordChildOperation(parent, submitted, step, session, status)
                        }
                        finishChild(parent, submitted, download)
                    }
                } catch (failure: Exception) {
                    withContext(NonCancellable) {
                        if (ledger.external(parent.packageName) == parent) {
                            val actual = ledger.externalChildren(parent).getOrNull(ordinal)
                            if (actual?.nonce == child.nonce) {
                                if (actual.phase == Phase.PREPARING) {
                                    ledger.advanceExternalChild(parent, actual, Phase.FAILED)?.let { cleanupTarget(it.target(parent)) }
                                    notifyFailure(download)
                                } else if (actual.phase == Phase.SUBMITTED) finishChild(parent, actual, download)
                            }
                        }
                    }
                    if (failure is CancellationException) throw failure
                    false
                }
            }
            if (!proceed) return
        }
    }

    private fun requiresActivity(backend: Backend): Boolean = !backend.privileged && backend != Backend.SERVICE

    /** Called with exact owner lease by the manual pending-install entry point. */
    internal suspend fun resumePending(download: Download): Boolean = withContext(Dispatchers.IO) {
        val record = ledger.external(download.packageName) ?: return@withContext false
        if (!record.matches(download) || !record.phase.active) return@withContext false
        if (record.phase == Phase.PREPARING) resumeChain(record, download)
        else if (record.phase == Phase.SUBMITTED) finishIfKnown(record, download)
        ledger.external(record.packageName)?.let { it.nonce == record.nonce && (it.phase.active || it.phase == Phase.RECONCILED) } == true
    }

    private suspend fun finishIfKnown(record: InstallLedger.External, download: Download): Boolean? {
        if (proofs.installedMatches(record.packageName, record.version, record.digests)) {
            val terminal = ledger.advanceExternal(record, Phase.RECONCILED) ?: return null
            if (record.backend.privileged && ledger.operation(terminal)?.step == PrivilegedInstallPolicy.Step.COMMIT_ACK) {
                runCatching { AppInstaller.recordPlayAttributedInstall(context, record.packageName) }
            }
            cleanup(terminal)
            ledger.externalCurrent(terminal)?.let { NotificationUtil.notifyInstalled(context, it.displayName, it.packageName) }
            return true
        }
        val operation = ledger.operation(record)
        if (ExternalInstallPolicy.safeToRelease(record.backend, operation?.step)) {
            val failed = ledger.advanceExternal(record, Phase.FAILED) ?: return null
            cleanup(failed)
            notifyFailure(download)
            return false
        }
        return null
    }

    private fun notifyFailure(download: Download) {
        val notice = NotificationUtil.getDownloadNotification(context, download.copy(status = DownloadStatus.FAILED),
            message = context.getString(R.string.installer_status_failure))
        context.getSystemService<NotificationManager>()?.notify(download.packageName.hashCode(), notice)
        NotificationUtil.refreshGroupSummaries(context)
    }

    private fun revoke(record: InstallLedger.External): Boolean = runCatching {
        val dir = directory(record.nonce)
        if (dir.exists()) {
            require(dir.isDirectory)
            val files = requireNotNull(dir.listFiles())
            require(files.all { it.isFile && it.absoluteFile == it.canonicalFile })
            files.forEach { context.revokeUriPermission(uri(it), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        true
    }.getOrDefault(false)

    private fun cleanupTarget(record: InstallLedger.External): Boolean =
        revoke(record) && DownloadCachePolicy.remove(directory(record.nonce))

    private suspend fun cleanup(record: InstallLedger.External): Boolean =
        !record.phase.active && ledger.externalChildren(record).all { cleanupTarget(it.target(record)) } && cleanupTarget(record)

    internal suspend fun cancel(download: Download): Boolean = withContext(Dispatchers.IO) {
        val lease = DownloadLease.acquire(context.noBackupFilesDir, download.packageName) ?: return@withContext false
        lease.use {
            val record = ledger.external(download.packageName) ?: return@withContext false
            if (!record.matches(download) || !record.phase.active) return@withContext false
            if (record.phase == Phase.PREPARING) {
                val children = ledger.externalChildren(record)
                val child = ExternalInstallPolicy.nextChild(children.map { it.phase })?.let { children[it] }
                if (child != null) {
                    val targetLease = DownloadLease.acquire(context.noBackupFilesDir, child.spec.packageName) ?: return@withContext false
                    targetLease.use {
                        val requested = if (child.phase == Phase.SUBMITTED) ledger.advanceExternalChild(record, child, Phase.CANCEL_REQUESTED)
                            ?: return@withContext false else child
                        if (requested.phase == Phase.CANCEL_REQUESTED) recoverChild(record, requested)
                        val cancelled = ledger.advanceExternalChild(record, requested, Phase.CANCELLED)
                        if (cancelled == null) {
                            revoke(requested.target(record))
                            return@withContext false
                        }
                        ledger.external(record.packageName)?.let { cleanup(it) }
                        return@withContext true
                    }
                }
                val cancelled = ledger.advanceExternal(record, Phase.CANCELLED) ?: return@withContext false
                cleanup(cancelled)
                true
            } else {
                val requested = if (record.phase == Phase.SUBMITTED) {
                    ledger.advanceExternal(record, Phase.CANCEL_REQUESTED) ?: return@withContext false
                } else record
                // Absence of an obligatory dispatch record, or a durable pre-commit
                // abandon, is the only additional proof that cancellation is safe.
                recoverParent(requested)
                val cancelled = ledger.advanceExternal(requested, Phase.CANCELLED)
                if (cancelled != null) {
                    cleanup(cancelled)
                    true
                } else {
                    // Revocation cannot cancel an already opened FD or an external session.
                    revoke(requested)
                    false
                }
            }
        }
    }

    internal suspend fun reconcile() = withContext(Dispatchers.IO) {
        for (entry in ledger.externalRecords()) {
            val lease = DownloadLease.acquire(context.noBackupFilesDir, entry.packageName) ?: continue
            try {
                lease.use {
                    val record = ledger.external(entry.packageName) ?: return@use
                    if (record != entry) return@use
                    if (record.phase == Phase.PREPARING) {
                        val row = ledger.externalCurrent(record)
                        if (row != null && row.status in setOf(DownloadStatus.INSTALLING, DownloadStatus.AWAITING_INSTALL)) {
                            resumeChain(record, row)
                        } else {
                            // A removed or changed parent must not authorize any new child dispatch.
                            ledger.advanceExternal(record, Phase.FAILED)?.let { cleanup(it) }
                        }
                        return@use
                    }
                    if (record.phase in setOf(Phase.SUBMITTED, Phase.CANCEL_REQUESTED) &&
                        !proofs.installedMatches(record.packageName, record.version, record.digests)) recoverParent(record)
                    val terminal = when {
                        !record.phase.active -> record
                        proofs.installedMatches(record.packageName, record.version, record.digests) ->
                            ledger.advanceExternal(record, Phase.RECONCILED)
                        ExternalInstallPolicy.safeToRelease(record.backend, ledger.operation(record)?.step) ->
                            ledger.advanceExternal(record, if (record.phase == Phase.CANCEL_REQUESTED) Phase.CANCELLED else Phase.FAILED)
                        else -> null
                    }
                    if (terminal != null) {
                        if (record.phase.active) ledger.externalCurrent(terminal)?.let { row ->
                            if (terminal.phase == Phase.RECONCILED) {
                                if (terminal.backend.privileged && ledger.operation(terminal)?.step == PrivilegedInstallPolicy.Step.COMMIT_ACK) {
                                    runCatching { AppInstaller.recordPlayAttributedInstall(context, row.packageName) }
                                }
                                NotificationUtil.notifyInstalled(context, row.displayName, row.packageName)
                            }
                            else if (terminal.phase == Phase.FAILED) notifyFailure(row)
                        }
                        if (cleanup(terminal)) ledger.removeExternal(terminal)
                    } else if (record.phase == Phase.CANCEL_REQUESTED) revoke(record)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                android.util.Log.w("AurxExternalInstall", "External reconciliation deferred (${failure.javaClass.simpleName})")
            }
        }
    }
}
