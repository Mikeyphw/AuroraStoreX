/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Local cryptographic and structural proof only. Not an installation authorization, publisher
 * reputation check, Play delivery proof, or guarantee that all device-targeted splits are present.
 */
@Singleton
class ApkSetVerifier @Inject constructor(@ApplicationContext private val context: Context) {
    data class Input(val file: File, val bytes: Long, val sha256: String? = null)

    data class Request(
        val packageName: String,
        val versionCode: Long,
        val inputs: List<Input>,
        val expectedSplits: Set<String>? = null,
        val expectedSigners: Set<String>? = null
    )

    enum class Failure {
        UNSUPPORTED_PLATFORM,
        INVALID_REQUEST,
        SOURCE_CHANGED,
        INVALID_MANIFEST,
        SIGNATURE_REJECTED,
        SIGNATURE_BACKEND_UNAVAILABLE,
        INCONSISTENT_SET,
        STORAGE_FAILURE
    }

    class Rejected(val reason: Failure) : IOException(reason.name)

    private fun reject(reason: Failure): Nothing = throw Rejected(reason)

    @WorkerThread
    fun verify(request: Request): VerifiedApkSet {
        val api = Build.VERSION.SDK_INT
        if (api < ApkSignatureBackend.MIN_API) reject(Failure.UNSUPPORTED_PLATFORM)
        val inputs = request.inputs.toList()
        val expectedSplits = request.expectedSplits?.toSet()
        val expectedSigners = request.expectedSigners?.toSet()
        if (!ApkSetPolicy.validPackage(request.packageName) || request.versionCode <= 0 ||
            inputs.size !in 1..ApkSetPolicy.MAX_FILES ||
            inputs.any { it.bytes !in 1..ApkSetPolicy.MAX_FILE_BYTES ||
                (it.sha256 != null && !ApkSetPolicy.validDigest(it.sha256)) } ||
            inputs.sumOf { it.bytes } > ApkSetPolicy.MAX_SET_BYTES ||
            (expectedSigners != null && (expectedSigners.isEmpty() ||
                !expectedSigners.all(ApkSetPolicy::validDigest))) ||
            (expectedSplits != null && ("" !in expectedSplits || expectedSplits.size != inputs.size))
        ) reject(Failure.INVALID_REQUEST)
        val lease = try {
            ApkStaging.create(context.noBackupFilesDir)
        } catch (failure: Exception) {
            reject(Failure.STORAGE_FAILURE)
        }
        val stage = lease.directory
        var success = false
        try {
            val identities = HashSet<Pair<Long, Long>>()
            val staged = inputs.mapIndexed { index, input ->
                val target = File(stage, "$index.apk")
                val hash = copy(input, target, identities)
                val manifest = try {
                    BinaryApkManifest.read(target)
                } catch (failure: Exception) {
                    reject(Failure.INVALID_MANIFEST)
                }
                Triple(target, manifest, hash)
            }
            val base = staged.singleOrNull { it.second.split == null } ?: reject(Failure.INCONSISTENT_SET)
            val targetSdk = base.second.targetSdk ?: base.second.minSdk ?: 1
            // Evaluate the actual runtime API, including v1 on Marshmallow. On API 36+
            // independently verify the same staged APK with the native verifier as well.
            val members = staged.mapIndexed { index, (file, manifest, hash) ->
                val signers = try {
                    val portable = ApkSignatureBackend.verify(file, api, targetSdk)
                    if (Build.VERSION.SDK_INT >= 36) {
                        require(portable == nativeSigners(file, targetSdk))
                    }
                    portable
                } catch (failure: LinkageError) {
                    // Missing runtime APIs or library classes never authorize a weaker verifier.
                    reject(Failure.SIGNATURE_BACKEND_UNAVAILABLE)
                } catch (failure: Exception) {
                    reject(Failure.SIGNATURE_REJECTED)
                }
                // Bind the parser and cryptographic verifier to the same private staged bytes.
                if (file.length() != inputs[index].bytes || digest(file) != hash) reject(Failure.SOURCE_CHANGED)
                ApkSetPolicy.Member(manifest, inputs[index].bytes, hash, signers)
            }
            val ordered = try {
                ApkSetPolicy.validate(members, request.packageName, request.versionCode,
                    Build.VERSION.SDK_INT, expectedSplits, expectedSigners)
            } catch (failure: RuntimeException) {
                reject(Failure.INCONSISTENT_SET)
            }
            // Cross-check the independently parsed base with Android's public package parser.
            val archive = try {
                context.packageManager.getPackageArchiveInfo(base.first.absolutePath, 0)
            } catch (failure: Exception) {
                null
            } ?: reject(Failure.INVALID_MANIFEST)
            if (archive.packageName != request.packageName || archiveVersion(archive) != request.versionCode ||
                (Build.VERSION.SDK_INT >= 24 && archive.applicationInfo?.minSdkVersion != (base.second.minSdk ?: 1)) ||
                archive.applicationInfo?.targetSdkVersion != targetSdk
            ) reject(Failure.INCONSISTENT_SET)
            if (digest(base.first) != base.third) reject(Failure.SOURCE_CHANGED)
            val paths = members.zip(staged).associate { (member, item) ->
                (member.manifest.split ?: "") to item.first
            }
            val result = VerifiedApkSet(lease, ordered, paths, Build.VERSION.SDK_INT,
                expectedSplits != null, expectedSigners != null)
            success = true
            return result
        } catch (failure: Rejected) {
            throw failure
        } catch (failure: Exception) {
            reject(Failure.STORAGE_FAILURE)
        } finally {
            if (!success) runCatching { lease.close() }
        }
    }

    @RequiresApi(36)
    private fun nativeSigners(file: File, targetSdk: Int): Set<String> {
        val minimumScheme = if (ApkSignatureBackend.requiresSigningBlock(36, targetSdk)) {
            SigningInfo.VERSION_SIGNING_BLOCK_V2
        } else {
            SigningInfo.VERSION_JAR
        }
        val info = PackageManager.getVerifiedSigningInfo(file.absolutePath, minimumScheme)
        val certificates = requireNotNull(info.apkContentsSigners)
        require(certificates.isNotEmpty())
        return certificates.map { ApkSetPolicy.sha256(it.toByteArray()) }.toSet().also {
            require(it.size == certificates.size)
        }
    }

    private fun copy(input: Input, target: File, identities: MutableSet<Pair<Long, Long>>): String {
        val fd = try {
            Os.open(input.file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        } catch (failure: Exception) {
            reject(Failure.SOURCE_CHANGED)
        }
        try {
            val before = Os.fstat(fd)
            if (!OsConstants.S_ISREG(before.st_mode) || before.st_size != input.bytes ||
                !identities.add(before.st_dev to before.st_ino)) reject(Failure.SOURCE_CHANGED)
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(fd).use { source ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > input.bytes) reject(Failure.SOURCE_CHANGED)
                        md.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                    val after = Os.fstat(fd)
                    if (total != input.bytes || after.st_size != before.st_size ||
                        after.st_mtime != before.st_mtime || after.st_ctime != before.st_ctime
                    ) reject(Failure.SOURCE_CHANGED)
                    output.fd.sync()
                }
            }
            val hash = ApkSetPolicy.hex(md.digest())
            if (input.sha256 != null && hash != input.sha256) reject(Failure.SOURCE_CHANGED)
            Os.chmod(target.absolutePath, 256) // owner read only (0400)
            return hash
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    companion object {
        @Suppress("DEPRECATION")
        internal fun archiveVersion(info: android.content.pm.PackageInfo): Long =
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

        internal fun digest(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { stream ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    md.update(buffer, 0, n)
                }
            }
            return ApkSetPolicy.hex(md.digest())
        }
    }
}

/** Owned staged bytes. Consumers must abort their destination transaction if streaming fails. */
class VerifiedApkSet internal constructor(
    private val lease: ApkStaging.Lease,
    members: List<ApkSetPolicy.Member>,
    private val paths: Map<String, File>,
    val verifiedApi: Int,
    val expectedInventoryMatched: Boolean,
    val expectedSignerMatched: Boolean
) : Closeable {
    data class Artifact(val split: String?, val bytes: Long, val sha256: String)

    private val stage = lease.directory
    private val entries = members.toList()
    val packageName: String = entries.first().manifest.packageName
    val versionCode: Long = entries.first().manifest.versionCode
    val identity: String = ApkSetPolicy.identity(entries, verifiedApi)
    val signerSha256: Set<String> get() = entries.first().signers.toSet()
    val artifacts: List<Artifact> get() = entries.map { Artifact(it.manifest.split, it.bytes, it.sha256) }
    private var closed = false

    /** Does not expose staging paths. Rehash the exact bytes written, not just a prior path. */
    @Synchronized
    @WorkerThread
    fun writeVerified(split: String?, output: OutputStream) {
        check(!closed)
        val member = entries.singleOrNull { it.manifest.split == split } ?: error("Unknown split")
        val path = requireNotNull(paths[split ?: ""])
        if (stage.canonicalFile != stage.absoluteFile || path.canonicalFile != path.absoluteFile ||
            !path.isFile || path.length() != member.bytes
        ) throw ApkSetVerifier.Rejected(ApkSetVerifier.Failure.SOURCE_CHANGED)
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(path).use { stream ->
            val buffer = ByteArray(128 * 1024)
            var total = 0L
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                total += n
                if (total > member.bytes) throw ApkSetVerifier.Rejected(ApkSetVerifier.Failure.SOURCE_CHANGED)
                digest.update(buffer, 0, n)
                output.write(buffer, 0, n)
            }
            if (total != member.bytes || ApkSetPolicy.hex(digest.digest()) != member.sha256) {
                throw ApkSetVerifier.Rejected(ApkSetVerifier.Failure.SOURCE_CHANGED)
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            lease.close()
        }
    }
}
