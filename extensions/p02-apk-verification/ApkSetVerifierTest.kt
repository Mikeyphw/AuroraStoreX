/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import android.content.Context
import android.os.Build
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApkSetVerifierTest {
    private lateinit var context: Context
    private lateinit var directory: File
    private lateinit var verifier: ApkSetVerifier
    private val pkg = "org.aurx.fixture"

    @Before
    fun setup() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        directory = File(context.cacheDir, "aurx-verifier-test-${UUID.randomUUID()}")
        check(directory.mkdir())
        verifier = ApkSetVerifier(context)
    }

    @After
    fun cleanup() {
        directory.deleteRecursively()
    }

    private fun fixture(name: String): File = File(directory, "$name.apk").also { file ->
        InstrumentationRegistry.getInstrumentation().context.assets.open(
            "aurx-verification/$name.apk"
        ).use { source ->
            file.outputStream().use { source.copyTo(it) }
        }
    }

    private fun request(vararg files: File) = ApkSetVerifier.Request(
        pkg,
        7,
        files.map { ApkSetVerifier.Input(it, it.length()) }
    )

    private fun rejects(request: ApkSetVerifier.Request, reason: ApkSetVerifier.Failure) {
        val error = runCatching { verifier.verify(request).close() }.exceptionOrNull()
        check(error is ApkSetVerifier.Rejected && error.reason == reason) {
            "Expected $reason, got $error"
        }
    }

    @Test
    fun signedSplitSetAndStableHandoff() {
        val base = fixture("fixture-base")
        val split = fixture("fixture-config")
        val request = request(split, base).copy(expectedSplits = setOf("", "config.en"))
        val api = Build.VERSION.SDK_INT
        val portable = ApkSignatureBackend.verify(base, api, 28)
        check(portable.size == 1)
        check(runCatching { ApkSignatureBackend.verify(base, api, 30) }.isSuccess == (api < 30))
        val original = base.readBytes()
        verifier.verify(request).use { proof ->
            check(proof.packageName == pkg && proof.versionCode == 7L)
            check(proof.artifacts.map { it.split } == listOf(null, "config.en"))
            check(
                proof.signerSha256 == portable && proof.expectedInventoryMatched &&
                    !proof.expectedSignerMatched
            )
            base.writeBytes(byteArrayOf(0)) // original path is no longer proof authority
            val output = ByteArrayOutputStream()
            proof.writeVerified(null, output)
            check(output.toByteArray().contentEquals(original))
            check(runCatching { proof.writeVerified("missing", ByteArrayOutputStream()) }.isFailure)
        }
    }

    @Test
    fun exactVersionAndSignerMismatch() {
        val base = fixture("fixture-base")
        rejects(
            request(base, fixture("fixture-wrong-version")),
            ApkSetVerifier.Failure.INCONSISTENT_SET
        )
        rejects(request(base, fixture("fixture-foreign")), ApkSetVerifier.Failure.INCONSISTENT_SET)
        rejects(request(base).copy(versionCode = 8), ApkSetVerifier.Failure.INCONSISTENT_SET)
        rejects(
            request(base).copy(packageName = "org.other.fixture"),
            ApkSetVerifier.Failure.INCONSISTENT_SET
        )
        rejects(
            request(base).copy(expectedSigners = setOf("0".repeat(64))),
            ApkSetVerifier.Failure.INCONSISTENT_SET
        )
    }

    @Test
    fun unsignedMissingBaseAndDuplicate() {
        val base = fixture("fixture-base")
        val split = fixture("fixture-config")
        rejects(
            request(base, fixture("fixture-unsigned")),
            ApkSetVerifier.Failure.SIGNATURE_REJECTED
        )
        rejects(request(split), ApkSetVerifier.Failure.INCONSISTENT_SET)
        rejects(request(base, base), ApkSetVerifier.Failure.SOURCE_CHANGED)
        rejects(
            request(base, split).copy(expectedSplits = setOf("", "config.fr")),
            ApkSetVerifier.Failure.INCONSISTENT_SET
        )
    }

    @Test
    fun expectedBytesHashAndSymlinkRefused() {
        val base = fixture("fixture-base")
        rejects(
            request(base).copy(inputs = listOf(ApkSetVerifier.Input(base, base.length() + 1))),
            ApkSetVerifier.Failure.SOURCE_CHANGED
        )
        rejects(
            request(base).copy(
                inputs = listOf(ApkSetVerifier.Input(base, base.length(), "0".repeat(64)))
            ),
            ApkSetVerifier.Failure.SOURCE_CHANGED
        )
        val alias = File(directory, "alias.apk")
        Os.symlink(base.absolutePath, alias.absolutePath)
        rejects(request(alias), ApkSetVerifier.Failure.SOURCE_CHANGED)
    }

    @Test
    fun realInstalledDebugApkAndSignerPin() {
        val file = File(context.applicationInfo.sourceDir)
        val version = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        check(version != null)
        val request =
            ApkSetVerifier.Request(
                context.packageName,
                ApkSetVerifier.archiveVersion(version),
                listOf(ApkSetVerifier.Input(file, file.length()))
            )
        val signers = verifier.verify(request).use { it.signerSha256 }
        verifier.verify(request.copy(expectedSigners = signers)).use { proof ->
            check(proof.expectedSignerMatched)
        }
    }

    @Test
    fun stagedTamperingAndClosedProofRefused() {
        val base = fixture("fixture-base")
        val root = File(context.noBackupFilesDir, "aurx-apk-verification")
        val prior = root.listFiles()?.toSet().orEmpty()
        val input = ApkSetVerifier.Input(base, base.length(), ApkSetVerifier.digest(base))
        val proof = verifier.verify(request(base).copy(inputs = listOf(input)))
        try {
            val stage = root.listFiles().orEmpty().single { it.isDirectory && it !in prior }
            val staged = File(stage, "0.apk")
            Os.chmod(staged.absolutePath, 384)
            RandomAccessFile(staged, "rw").use { file ->
                val original = file.readUnsignedByte()
                file.seek(0)
                file.write(original xor 1)
            }
            val failure =
                runCatching { proof.writeVerified(null, ByteArrayOutputStream()) }.exceptionOrNull()
            check(
                failure is ApkSetVerifier.Rejected &&
                    failure.reason == ApkSetVerifier.Failure.SOURCE_CHANGED
            )
        } finally {
            proof.close()
        }
        check(runCatching { proof.writeVerified(null, ByteArrayOutputStream()) }.isFailure)
    }

    @Test
    fun realModernSignatureTamperingRejected() {
        val source = File(context.applicationInfo.sourceDir)
        val target = File(directory, "tampered.apk")
        source.copyTo(target)
        // API 23 checks v1, whose signature does not cover ZIP metadata. Change an
        // actual signed entry on that platform. On API 24+ test signing-block coverage.
        if (Build.VERSION.SDK_INT == 23) {
            val fixture = fixture("fixture-base")
            val tampered = File(directory, "tampered-v1.apk")
            java.util.zip.ZipFile(fixture).use { input ->
                java.util.zip.ZipOutputStream(tampered.outputStream()).use { output ->
                    val entries = input.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        output.putNextEntry(java.util.zip.ZipEntry(entry.name))
                        if (!entry.isDirectory) {
                            val bytes = input.getInputStream(entry).use { it.readBytes() }
                            if (!entry.name.startsWith("META-INF/") &&
                                entry.name != "AndroidManifest.xml"
                            ) {
                                check(bytes.isNotEmpty())
                                bytes[0] = (bytes[0].toInt() xor 1).toByte()
                            }
                            output.write(bytes)
                        }
                        output.closeEntry()
                    }
                }
            }
            rejects(request(tampered), ApkSetVerifier.Failure.SIGNATURE_REJECTED)
            return
        }
        // Flip a central-directory external attribute, preserving the manifest and ZIP entries.
        RandomAccessFile(target, "rw").use { file ->
            val size = minOf(file.length(), 65557).toInt()
            val tail = ByteArray(size)
            file.seek(file.length() - size)
            file.readFully(tail)
            val end = (size - 22 downTo 0).first { i ->
                tail[i] == 0x50.toByte() && tail[i + 1] == 0x4b.toByte() &&
                    tail[i + 2] == 5.toByte() && tail[i + 3] == 6.toByte() &&
                    ((tail[i + 20].toInt() and 255) or ((tail[i + 21].toInt() and 255) shl 8)) ==
                    size - i - 22
            }
            val offset = (0..3).fold(0L) { value, index ->
                value or ((tail[end + 16 + index].toLong() and 255) shl (8 * index))
            }
            file.seek(offset + 38)
            val original = file.readUnsignedByte()
            file.seek(offset + 38)
            file.write(original xor 1)
        }
        val archive = context.packageManager.getPackageArchiveInfo(source.absolutePath, 0)
        check(archive != null)
        rejects(
            ApkSetVerifier.Request(
                context.packageName,
                ApkSetVerifier.archiveVersion(archive),
                listOf(ApkSetVerifier.Input(target, target.length()))
            ),
            ApkSetVerifier.Failure.SIGNATURE_REJECTED
        )
    }
}
