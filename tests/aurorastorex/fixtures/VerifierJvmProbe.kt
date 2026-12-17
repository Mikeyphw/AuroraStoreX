/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import java.io.File
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** Host probe for the exact production parser and policy; NOT the Android signature backend. */
fun main(args: Array<String>) {
    if (args.size == 2 && args[0] == "--lease-child") {
        val lease = ApkStaging.create(File(args[1]))
        File(lease.directory, "0.apk").writeText("child")
        println(lease.directory.absolutePath)
        System.out.flush()
        readLine()
        Runtime.getRuntime().halt(73)
    }
    val tests = ApkSetPolicyTest()
    tests.exactBaseAndFeatureTree()
    tests.wrongPackageVersionSignerAndDuplicateRefused()
    tests.dependenciesRequiredTypesAndSdk()
    tests.authoritativeInventoryAndSignerPins()
    tests.stagingPreservesLiveLeasesAndRecoversOrphans()
    println("5 production policy and staging tests passed")
    val stagingRoot = java.nio.file.Files.createTempDirectory("aurx-stage-process").toFile()
    try {
        ApkStaging.create(stagingRoot).use { parent ->
            // A second creation in this process must not release the live lease's OS lock.
            ApkStaging.create(stagingRoot).close()
            val child = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").absolutePath,
                "-cp", System.getProperty("java.class.path"),
                "com.aurora.store.aurx.verification.VerifierJvmProbeKt",
                "--lease-child", stagingRoot.absolutePath
            ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            try {
                val childStage = File(requireNotNull(child.inputStream.bufferedReader().readLine()))
                check(parent.directory.isDirectory && childStage.isDirectory)
                ApkStaging.create(stagingRoot).close()
                check(childStage.isDirectory)
                child.outputStream.bufferedWriter().use { it.write("halt\n") }
                check(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && child.exitValue() == 73)
                ApkStaging.create(stagingRoot).close()
                check(!childStage.exists() && parent.directory.isDirectory)
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
        }
        println("Cross-process active lease and abrupt termination recovery passed")
    } finally {
        stagingRoot.deleteRecursively()
    }
    val root = File(args.single())
    fun signers(file: File): Set<String> = JarFile(file, true).use { jar ->
        var common: Set<String>? = null
        val entries = jar.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entry.isDirectory || entry.name.startsWith("META-INF/")) continue
            jar.getInputStream(entry).use { it.readBytes() }
            val current = entry.codeSigners?.map { signer ->
                ApkSetPolicy.sha256(signer.signerCertPath.certificates.first().encoded)
            }?.toSet().orEmpty()
            require(current.isNotEmpty())
            require(common == null || common == current)
            common = current
        }
        requireNotNull(common)
    }
    fun member(name: String): ApkSetPolicy.Member {
        val file = File(root, "$name.apk")
        return ApkSetPolicy.Member(BinaryApkManifest.read(file), file.length(),
            ApkSetPolicy.sha256(file.readBytes()), signers(file))
    }
    val base = member("fixture-base")
    val split = member("fixture-config")
    check(base.manifest.packageName == "org.aurx.fixture" && base.manifest.versionCode == 7L)
    check(base.manifest.minSdk == 23 && base.manifest.targetSdk == 28)
    check(split.manifest.split == "config.en" && split.manifest.minSdk == null)
    fun validate(vararg entries: ApkSetPolicy.Member) = ApkSetPolicy.validate(
        entries.toList(), "org.aurx.fixture", 7, 36, setOf("", "config.en"), base.signers)
    check(validate(split, base).size == 2)
    check(runCatching { validate(base, member("fixture-foreign")) }.isFailure)
    check(runCatching { validate(base, member("fixture-wrong-version")) }.isFailure)
    check(runCatching { member("fixture-unsigned") }.isFailure)
    println("Signed/unsigned fixture cases passed (JVM JAR verification only)")
    val xml = ZipFile(File(root, "fixture-base.apk")).use { z ->
        z.getInputStream(z.getEntry("AndroidManifest.xml")).use { it.readBytes() }
    }
    for (length in 0 until xml.size) check(runCatching { BinaryApkManifest.parse(xml.copyOf(length)) }.isFailure)
    val overlong = xml.copyOf().also { it[4] = 0; it[5] = 0; it[6] = 0; it[7] = 0 }
    check(runCatching { BinaryApkManifest.parse(overlong) }.isFailure)
    val invalidId = xml.copyOf()
    val poolSize = java.nio.ByteBuffer.wrap(xml).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(12)
    invalidId[8 + poolSize + 8] = 0
    check(runCatching { BinaryApkManifest.parse(invalidId) }.isFailure)
    println("${xml.size} truncated XML inputs and 2 malformed resource/length inputs rejected")
    val malformedZip = File.createTempFile("aurx-zip-directory", ".apk")
    try {
        val bytes = File(root, "fixture-base.apk").readBytes()
        val end = bytes.size - 22
        check(bytes[end] == 0x50.toByte() && bytes[end + 1] == 0x4b.toByte())
        for ((offset, replacement) in listOf(4 to 1, 10 to 255, 15 to 127)) {
            malformedZip.writeBytes(bytes.copyOf().also { it[end + offset] = replacement.toByte() })
            check(runCatching { BinaryApkManifest.read(malformedZip) }.isFailure)
        }
        println("3 malformed ZIP central-directory bounds refused")
    } finally {
        malformedZip.delete()
    }
}
