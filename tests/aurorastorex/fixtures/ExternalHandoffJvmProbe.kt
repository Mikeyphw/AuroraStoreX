/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.installation

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import com.aurora.store.aurx.installation.ExternalInstallPolicy.Phase
import com.aurora.store.aurx.installation.ExternalInstallPolicy.Backend

fun main() {
    val transitions = mapOf(
        Phase.PREPARING to setOf(Phase.SUBMITTED, Phase.RECONCILED, Phase.FAILED, Phase.CANCELLED),
        Phase.SUBMITTED to setOf(Phase.CANCEL_REQUESTED, Phase.RECONCILED),
        Phase.CANCEL_REQUESTED to setOf(Phase.RECONCILED)
    )
    for (from in Phase.entries) for (to in Phase.entries) {
        check(ExternalInstallPolicy.allows(from, to) == (to in transitions[from].orEmpty()))
    }
    println("PASS: 36 external phase-transition pairs")
    var cases = 0
    for (backend in Backend.entries) for (api in 22..37) for (count in 0..3) for (libs in 0..2) {
        val expected = api >= 23 && libs == 0 && count > 0 &&
            (backend != Backend.NATIVE || (api >= 24 && count == 1)) && (backend != Backend.SHIZUKU || api >= 26)
        check(ExternalInstallPolicy.supported(backend, api, count, libs) == expected)
        cases++
    }
    println("PASS: $cases API, split-set and library admission cases")
    val root = kotlin.io.path.createTempDirectory("aurx-external-jvm-").toFile()
    try {
        val contents = mapOf(null to ByteArray(131_089) { (it % 251).toByte() }, "config.arm64" to ByteArray(27_081) { (it % 241).toByte() })
        val items = contents.map { (split, bytes) -> ExternalHandoffFiles.Artifact(split, bytes.size.toLong(),
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }) }
        val dir = File(root, "a".repeat(32))
        val bundle = ExternalHandoffFiles.materialize(dir, items, true) { split, output -> output.write(contents.getValue(split)) }.single()
        ZipFile(bundle).use { zip ->
            check(zip.size() == 2)
            check(zip.getInputStream(zip.getEntry("base.apk")).readBytes().contentEquals(contents.getValue(null)))
            check(zip.getInputStream(zip.getEntry("split-1.apk")).readBytes().contentEquals(contents.getValue("config.arm64")))
        }
        val copies = ExternalHandoffFiles.materialize(File(root, "b".repeat(32)), items, false) { split, output -> output.write(contents.getValue(split)) }
        check(copies[0].readBytes().contentEquals(contents.getValue(null)))
        check(copies[1].readBytes().contentEquals(contents.getValue("config.arm64")))
        check(runCatching { ExternalHandoffFiles.materialize(dir, items, true) { _, _ -> error("must not write") } }.isFailure)
        check(runCatching { ExternalHandoffFiles.materialize(File(root,"c".repeat(32)), items, true) { split, out -> out.write(ByteArray(contents.getValue(split).size)) } }.isFailure)
        check(runCatching { ExternalHandoffFiles.materialize(File(root,"d".repeat(32)), items, false) { _, out -> out.write(byteArrayOf(42)) } }.isFailure)
        check(runCatching { ExternalHandoffFiles.materialize(File(root,"e".repeat(32)), items + items.first(), false) { _, _ -> error("must not write") } }.isFailure)
        val alias = File(root,"f".repeat(32))
        java.nio.file.Files.createSymbolicLink(alias.toPath(),dir.toPath())
        check(runCatching { ExternalHandoffFiles.materialize(alias, items, false) { _, _ -> error("must not write") } }.isFailure)
        println("PASS: exact bundle and standalone copies, wrong bytes/length, nonce reuse, duplicate split and symlink rejection")
    } finally {
        root.deleteRecursively()
    }
}
