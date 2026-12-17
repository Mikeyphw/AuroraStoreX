/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Private, one-use materialization of an already verified APK inventory. */
internal object ExternalHandoffFiles {
    data class Artifact(val split: String?, val bytes: Long, val sha256: String)

    fun materialize(
        directory: File,
        artifacts: List<Artifact>,
        bundle: Boolean,
        writeVerified: (String?, OutputStream) -> Unit
    ): List<File> {
        require(directory.isAbsolute && directory.absoluteFile == directory.canonicalFile)
        require(InstallAttemptPolicy.validNonce(directory.name))
        require(artifacts.size in 1..256 && artifacts.count { it.split == null } == 1)
        require(artifacts.map { it.split }.distinct().size == artifacts.size)
        require(artifacts.all { it.bytes in 1..8L * 1024 * 1024 * 1024 && it.sha256.matches(Regex("[0-9a-f]{64}")) })
        require(artifacts.sumOf { it.bytes } <= 16L * 1024 * 1024 * 1024)
        require(directory.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        check(directory.mkdir()) // Never overwrite a previously granted directory.
        val ordered = artifacts.sortedBy { it.split.orEmpty() }
        fun name(index: Int, artifact: Artifact): String = if (artifact.split == null) "base.apk" else "split-$index.apk"
        val files = if (bundle) {
            val target = File(directory, "verified.apks")
            check(target.createNewFile())
            FileOutputStream(target).use { raw ->
                ZipOutputStream(raw).use { zip ->
                    ordered.forEachIndexed { index, artifact ->
                        zip.putNextEntry(ZipEntry(name(index, artifact)).apply { time = 0L })
                        writeVerified(artifact.split, zip)
                        zip.closeEntry()
                    }
                    zip.finish()
                    raw.fd.sync()
                }
            }
            // Verify the uncompressed bytes and exact archive inventory before granting a URI.
            ZipFile(target).use { zip ->
                check(zip.size() == ordered.size)
                ordered.forEachIndexed { index, artifact ->
                    val entry = checkNotNull(zip.getEntry(name(index, artifact)))
                    check(!entry.isDirectory && entry.size == artifact.bytes)
                    zip.getInputStream(entry).use { check(matches(it, artifact)) }
                }
            }
            listOf(target)
        } else {
            ordered.mapIndexed { index, artifact ->
                val target = File(directory, name(index, artifact))
                check(target.createNewFile())
                FileOutputStream(target).use { output ->
                    writeVerified(artifact.split, output)
                    output.fd.sync()
                }
                check(target.length() == artifact.bytes)
                target.inputStream().use { check(matches(it, artifact)) }
                target
            }
        }
        files.forEach { check(it.setReadOnly()) }
        return files
    }

    private fun matches(input: InputStream, artifact: Artifact): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > artifact.bytes) return false
            digest.update(buffer, 0, n)
        }
        return total == artifact.bytes && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == artifact.sha256
    }
}
