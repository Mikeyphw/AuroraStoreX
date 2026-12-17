/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import android.content.Context
import android.os.Environment
import com.aurora.gplayapi.model.AppFile
import com.aurora.store.aurx.verification.ApkSetVerifier
import com.aurora.store.data.room.download.Download
import com.aurora.store.util.PackageUtil
import com.aurora.store.util.PathUtil
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The final transfer gate verifies the main APK set and every not-yet-installed static library. */
@Singleton
class DownloadVerification @Inject constructor(private val verifier: ApkSetVerifier) {
    internal fun validatePaths(context: Context, download: Download) {
        require(TransferPolicy.validPackage(download.packageName) && download.versionCode > 0)
        val seen = HashSet<String>()
        val root = PathUtil.getAppDownloadDir(context, download.packageName, download.versionCode)
        val expectedRoot = File(context.cacheDir.canonicalFile, "Downloads/${download.packageName}/${download.versionCode}")
        require(root.canonicalFile == expectedRoot)
        val obb = PathUtil.getObbDownloadDir(download.packageName)
        val expectedObb = File(Environment.getExternalStorageDirectory().canonicalFile, "Android/obb/${download.packageName}")
        val all = download.fileList + download.sharedLibs.flatMap { it.fileList }
        require(download.sharedLibs.all { TransferPolicy.validPackage(it.packageName) && it.versionCode > 0 })
        require(download.sharedLibs.map { it.packageName }.distinct().size == download.sharedLibs.size)
        require(all.isNotEmpty() && all.size <= 1024)
        var bytes = 0L
        for (entry in all) {
            require(TransferPolicy.validName(entry.name) && entry.size in 1..TransferPolicy.MAX_BYTES)
            require(entry.sha256.matches(Regex("[0-9a-fA-F]{64}")) ||
                (entry.sha256.isBlank() && entry.sha1.matches(Regex("[0-9a-fA-F]{40}"))))
            bytes += entry.size
            require(bytes <= 32L * 1024 * 1024 * 1024)
            val file = PathUtil.getLocalFile(context, entry, download)
            val owners = download.sharedLibs.filter { entry in it.fileList }
            require(owners.size <= 1 && !(owners.isNotEmpty() && entry in download.fileList))
            val library = owners.singleOrNull()
            val expected = if (entry.type == AppFile.Type.BASE || entry.type == AppFile.Type.SPLIT) {
                require(entry.name.endsWith(".apk"))
                val directory = if (library == null) expectedRoot else File(expectedRoot, "libraries/${library.packageName}")
                File(directory, entry.name)
            } else {
                require(library == null && obb.canonicalFile == expectedObb)
                require(entry.name.endsWith(".obb", ignoreCase = true))
                File(expectedObb, entry.name)
            }
            require(file.canonicalFile == expected)
            require(seen.add(expected.path.lowercase(Locale.ROOT)))
            // Every sidecar must have the same non-aliased parent as the payload.
            for (suffix in listOf(".tmp", ".tmp.identity", ".patch", ".patch.tmp", ".patch.tmp.identity", ".patched")) {
                require(File(file.absolutePath + suffix).canonicalFile == File(expected.path + suffix))
            }
        }
    }

    /** Only called under the worker/package lease, after authenticated path validation. */
    internal fun pruneStaleApks(context: Context, download: Download) {
        validatePaths(context, download)
        fun prune(files: List<AppFile>) {
            val apks = files.filter { it.type == AppFile.Type.BASE || it.type == AppFile.Type.SPLIT }
            require(apks.isNotEmpty())
            val directory = requireNotNull(PathUtil.getLocalFile(context, apks.first(), download).parentFile)
            require(DownloadCachePolicy.apkInventory(directory.canonicalFile, apks.map { it.name }.toSet(), prune = true))
        }
        prune(download.fileList)
        download.sharedLibs.forEach { prune(it.fileList) }
    }

    /** A fixed install snapshot must not later consume files for an omitted installed library. */
    internal fun installSnapshot(context: Context, download: Download): Download = download.copy(
        sharedLibs = download.sharedLibs.filterNot {
            PackageUtil.isSharedLibraryInstalled(context, it.packageName, it.versionCode)
        }
    )

    internal fun hasCompleteFiles(context: Context, download: Download): Boolean = runCatching {
        validatePaths(context, download)
        val required = download.fileList + download.sharedLibs.filterNot {
            PackageUtil.isSharedLibraryInstalled(context, it.packageName, it.versionCode)
        }.flatMap { it.fileList }
        required.isNotEmpty() && required.all { entry ->
            val file = PathUtil.getLocalFile(context, entry, download)
            file.isFile && file.length() == entry.size && !File(file.absolutePath + ".tmp").exists()
        }
    }.getOrDefault(false)

    internal suspend fun verify(context: Context, download: Download) = withContext(Dispatchers.IO) {
        validatePaths(context, download)
        suspend fun checkSet(packageName: String, versionCode: Long, files: List<AppFile>) {
            val apks = files.filter { it.type == AppFile.Type.BASE || it.type == AppFile.Type.SPLIT }
            require(apks.count { it.type == AppFile.Type.BASE } == 1)
            val directory = requireNotNull(PathUtil.getLocalFile(context, apks.first(), download).parentFile)
            require(DownloadCachePolicy.apkInventory(directory.canonicalFile, apks.map { it.name }.toSet()))
            val inputs = apks.map { file ->
                val path = PathUtil.getLocalFile(context, file, download)
                require(path.isFile && path.length() == file.size)
                require(!File(path.absolutePath + ".tmp").exists())
                // Bind the staged verification to the actual bytes, including SHA-1-only Play metadata.
                val hashes = hashes(path, listOf("SHA-256", "SHA-1"))
                val sha256 = hashes.getValue("SHA-256")
                if (file.sha256.isNotBlank()) require(sha256.equals(file.sha256, true))
                else require(file.sha1.isNotBlank() && hashes.getValue("SHA-1").equals(file.sha1, true))
                ApkSetVerifier.Input(path, file.size, sha256)
            }
            verifier.verify(ApkSetVerifier.Request(packageName, versionCode, inputs)).use { set ->
                require(set.artifacts.size == inputs.size)
            }
        }
        checkSet(download.packageName, download.versionCode, download.fileList)
        for (lib in download.sharedLibs) {
            checkSet(lib.packageName, lib.versionCode, lib.fileList)
        }
        val requiredFiles = download.fileList + download.sharedLibs.flatMap { it.fileList }
        for (file in requiredFiles) {
            if (file.type == AppFile.Type.BASE || file.type == AppFile.Type.SPLIT) continue
            val path = PathUtil.getLocalFile(context, file, download)
            require(path.isFile && path.length() == file.size)
            val algorithm = if (file.sha256.isNotBlank()) "SHA-256" else "SHA-1"
            val expected = if (algorithm == "SHA-256") file.sha256 else file.sha1
            require(expected.isNotBlank() && hash(path, algorithm).equals(expected, true))
        }
    }

    private suspend fun hash(file: File, algorithm: String): String =
        hashes(file, listOf(algorithm)).getValue(algorithm)

    private suspend fun hashes(file: File, algorithms: List<String>): Map<String, String> {
        val digests = algorithms.associateWith { MessageDigest.getInstance(it) }
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digests.values.forEach { it.update(buffer, 0, n) }
            }
        }
        return digests.mapValues { (_, digest) ->
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
