/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import org.junit.Test

class ApkSetPolicyTest {
    private val signer = "a".repeat(64)
    private val pkg = "org.aurx.fixture"
    private fun member(
        split: String? = null,
        feature: Boolean = false,
        config: String? = null,
        uses: String? = null,
        min: Int? = 23,
        required: Boolean = false,
        requiredTypes: Set<String> = emptySet(),
        types: Set<String> = emptySet(),
        packageName: String = pkg,
        version: Long = 7,
        signers: Set<String> = setOf(signer),
        hash: String = ApkSetPolicy.sha256((split ?: "base").toByteArray())
    ) = ApkSetPolicy.Member(
        ApkManifest(packageName, version, split, feature, config, uses, min, 28,
            required, requiredTypes, types), 100, hash, signers
    )

    private fun validate(vararg members: ApkSetPolicy.Member) =
        ApkSetPolicy.validate(members.toList(), pkg, 7, 36, null, null)

    private fun refuses(block: () -> Unit) {
        check(runCatching(block).isFailure)
    }

    @Test
    fun exactBaseAndFeatureTree() {
        val base = member(required = true, requiredTypes = setOf("base__abi"))
        val feature = member("feature", feature = true)
        val child = member("child", feature = true, uses = "feature")
        val config = member("config.en", config = "child", types = setOf("base__abi"))
        val result = validate(config, child, base, feature)
        check(result.map { it.manifest.split } == listOf(null, "child", "config.en", "feature"))
        check(ApkSetPolicy.identity(result, 36) == ApkSetPolicy.identity(result.reversed(), 36))
        check(ApkSetPolicy.identity(result, 36) != ApkSetPolicy.identity(result, 37))
    }

    @Test
    fun wrongPackageVersionSignerAndDuplicateRefused() {
        val base = member()
        refuses { validate(base, member("split", version = 8)) }
        refuses { validate(base, member("split", packageName = "org.other.fixture")) }
        refuses { validate(base, member("split", signers = setOf("b".repeat(64)))) }
        refuses { validate(base, member("split", signers = emptySet())) }
        refuses { validate(base, base) }
        refuses { validate(member("split")) }
        refuses { validate(base, member("split", hash = base.sha256)) }
        refuses { validate(base, member("split"), member("split", hash = "c".repeat(64))) }
    }

    @Test
    fun dependenciesRequiredTypesAndSdk() {
        val base = member()
        refuses { validate(base, member("a", feature = true, uses = "missing")) }
        refuses { validate(base, member("a", feature = true, uses = "b"), member("b", feature = true, uses = "a")) }
        refuses { validate(base, member("a", config = "b"), member("b")) }
        refuses { validate(base, member("a", feature = true, config = "b")) }
        refuses { validate(base, member("a", uses = "b")) }
        refuses { validate(base, member("../escape")) }
        refuses { validate(base, member("a", min = 37)) }
        refuses { validate(member(required = true)) }
        refuses { validate(member(requiredTypes = setOf("abi")), member("config.en")) }
    }

    @Test
    fun authoritativeInventoryAndSignerPins() {
        val members = listOf(member(), member("config.en"))
        check(ApkSetPolicy.validate(members, pkg, 7, 36, setOf("", "config.en"), setOf(signer)).size == 2)
        refuses { ApkSetPolicy.validate(members, pkg, 7, 36, setOf(""), null) }
        refuses { ApkSetPolicy.validate(members, pkg, 7, 36, null, setOf("b".repeat(64))) }
        refuses { ApkSetPolicy.validate(members, pkg, 7, 36, null, emptySet()) }
        val changed = members.toMutableList().also { it[1] = it[1].copy(sha256 = "d".repeat(64)) }
        check(ApkSetPolicy.identity(members, 36) != ApkSetPolicy.identity(changed, 36))
    }
    @Test
    fun stagingPreservesLiveLeasesAndRecoversOrphans() {
        val root = java.nio.file.Files.createTempDirectory("aurx-test-stage").toFile()
        try {
            ApkStaging.create(root).use { first ->
                java.io.File(first.directory, "0.apk").writeText("live")
                ApkStaging.create(root).use { second ->
                    check(first.directory.isDirectory && second.directory.isDirectory)
                    check(first.directory != second.directory)
                    val orphan = java.io.File(first.directory.parentFile, java.util.UUID.randomUUID().toString())
                    check(orphan.mkdir())
                    java.io.File(orphan, "0.apk").writeText("abandoned")
                    ApkStaging.create(root).use {
                        check(!orphan.exists())
                        check(first.directory.isDirectory && second.directory.isDirectory)
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
