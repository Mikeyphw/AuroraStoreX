/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ApplicationInfo
import android.os.Process
import com.aurora.store.aurx.verification.ApkSetVerifier
import java.io.File
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.aurora.store.aurx.verification.VerifiedApkSet
import com.aurora.store.aurx.verification.SigningLineagePolicy
import java.security.MessageDigest

/** Applies to the main application, not independently versioned static-library targets. */
internal object InstalledVersionGuard {
    @Suppress("DEPRECATION")
    private fun installed(context: Context, packageName: String): android.content.pm.PackageInfo? = try {
        context.packageManager.getPackageInfo(packageName,
            if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES)
    } catch (_: PackageManager.NameNotFoundException) { null }

    fun isDowngradeCandidate(context: Context, packageName: String, requested: Long): Boolean =
        installed(context, packageName)?.let { PackageInfoCompat.getLongVersionCode(it) > requested } == true

    @Suppress("DEPRECATION")
    private fun signers(info: android.content.pm.PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        require(!signatures.isNullOrEmpty())
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
        }.toSet().also { pins -> require(pins.size == signatures.size) }
    }

    private fun sameSnapshot(before: android.content.pm.PackageInfo, after: android.content.pm.PackageInfo): Boolean {
        val a = requireNotNull(before.applicationInfo); val b = requireNotNull(after.applicationInfo)
        return after.packageName == before.packageName && PackageInfoCompat.getLongVersionCode(after) == PackageInfoCompat.getLongVersionCode(before) &&
            signers(after) == signers(before) && after.lastUpdateTime == before.lastUpdateTime && after.firstInstallTime == before.firstInstallTime &&
            b.sourceDir == a.sourceDir && b.splitSourceDirs.orEmpty().contentEquals(a.splitSourceDirs.orEmpty()) &&
            b.flags == a.flags && before.sharedUserId == after.sharedUserId && b.uid == a.uid
    }

    private fun verifiedInstalled(context: Context, info: android.content.pm.PackageInfo): VerifiedApkSet {
        val app = requireNotNull(info.applicationInfo)
        val paths = listOf(requireNotNull(app.sourceDir)) + app.splitSourceDirs.orEmpty()
        require(paths.size in 1..256 && paths.distinct().size == paths.size)
        val splits = setOf("") + info.splitNames.orEmpty()
        require(splits.size == paths.size)
        val proof = ApkSetVerifier(context).verify(ApkSetVerifier.Request(info.packageName,
            PackageInfoCompat.getLongVersionCode(info), paths.map { File(it).let { file -> ApkSetVerifier.Input(file, file.length()) } },
            splits, signers(info)))
        try {
            require(sameSnapshot(info, requireNotNull(installed(context, info.packageName))))
            if (Build.VERSION.SDK_INT >= 28 && proof.signerSha256.size == 1) {
                val history = requireNotNull(info.signingInfo?.signingCertificateHistory).map { signature ->
                    MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                        .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
                }
                val verified = proof.signingEvidence.lineage.map { it.digest }.ifEmpty { proof.signerSha256.toList() }
                require(history == verified)
            }
            return proof
        } catch (failure: Throwable) { proof.close(); throw failure }
    }

    /** Snapshot exact installed bytes and verify the PM record did not change during hashing. */
    fun downgradeBaseline(context: Context, proof: VerifiedApkSet,
        expected: DowngradeAuthorizationPolicy.Baseline? = null): DowngradeAuthorizationPolicy.Baseline {
        val info = requireNotNull(installed(context, proof.packageName))
        require(info.packageName == proof.packageName && proof.packageName != context.packageName && info.sharedUserId == null)
        val app = requireNotNull(info.applicationInfo)
        require(app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0)
        val version = PackageInfoCompat.getLongVersionCode(info)
        val signerSet = signers(info)
        require(version > proof.versionCode)
        return verifiedInstalled(context, info).use { previous ->
            require(SigningLineagePolicy.permits(Build.VERSION.SDK_INT, previous.signingEvidence, proof.signingEvidence, true))
            val baseline = DowngradeAuthorizationPolicy.Baseline(version, signerSet.sorted(), previous.artifacts.map { it.sha256 }.sorted(),
                info.firstInstallTime, info.lastUpdateTime, Process.myUid() / 100_000)
            require(expected == null || expected == baseline)
            require(sameSnapshot(info, requireNotNull(installed(context, proof.packageName))))
            baseline
        }
    }

    @Suppress("DEPRECATION")
    fun requireAllowed(context: Context, proof: VerifiedApkSet) {
        val info = installed(context, proof.packageName)
        val installedVersion = info?.let(PackageInfoCompat::getLongVersionCode)
        val installedSigners = info?.let { require(it.packageName == proof.packageName); signers(it) }
        val admission = HistoricalVersionPolicy.admit(proof.versionCode, proof.signerSha256, installedVersion, installedSigners)
        if (HistoricalVersionPolicy.allowed(admission)) return
        // No unsigned metadata, certificate membership, or reverse rotation admits a normal install.
        check(admission == HistoricalVersionPolicy.Admission.SIGNER_MISMATCH && info != null &&
            installedVersion != null && proof.versionCode > installedVersion && info.sharedUserId == null &&
            requireNotNull(info.applicationInfo).flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0)
        verifiedInstalled(context, info).use { previous ->
            check(SigningLineagePolicy.direction(Build.VERSION.SDK_INT, previous.signingEvidence, proof.signingEvidence) ==
                SigningLineagePolicy.Direction.FORWARD) { "Historical installation refused: signer lineage" }
        }
    }
}
