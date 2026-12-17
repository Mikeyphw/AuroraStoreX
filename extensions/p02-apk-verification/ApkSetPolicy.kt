/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

internal object ApkSetPolicy {
    const val MAX_FILES = 256
    const val MAX_FILE_BYTES = 8L * 1024 * 1024 * 1024
    const val MAX_SET_BYTES = 16L * 1024 * 1024 * 1024
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val splitPattern = Regex("[A-Za-z0-9_][A-Za-z0-9_.]{0,254}")
    private val digestPattern = Regex("[0-9a-f]{64}")

    data class Member(
        val manifest: ApkManifest,
        val bytes: Long,
        val sha256: String,
        val signers: Set<String>
    )

    fun validDigest(value: String): Boolean = digestPattern.matches(value)
    fun validPackage(value: String): Boolean = value.length <= 255 && packagePattern.matches(value)
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** Base is represented by the empty string in the optional authoritative inventory. */
    fun validate(
        members: List<Member>,
        packageName: String,
        version: Long,
        api: Int,
        expectedSplits: Set<String>?,
        expectedSigners: Set<String>?
    ): List<Member> {
        require(validPackage(packageName) && version > 0 && api > 0)
        require(members.size in 1..MAX_FILES)
        require(members.all { it.bytes in 1..MAX_FILE_BYTES && validDigest(it.sha256) })
        require(members.sumOf { it.bytes } <= MAX_SET_BYTES)
        require(members.map { it.sha256 }.distinct().size == members.size)
        require(members.all { it.manifest.packageName == packageName && it.manifest.versionCode == version })
        val base = members.singleOrNull { it.manifest.split == null } ?: error("Exactly one base required")
        val signerSet = base.signers
        require(signerSet.isNotEmpty() && signerSet.all(::validDigest))
        require(expectedSigners == null || expectedSigners == signerSet)
        require(members.all { it.signers == signerSet })
        val baseManifest = base.manifest
        require(!baseManifest.feature && baseManifest.configFor == null && baseManifest.usesSplit == null)
        val names = members.map { it.manifest.split ?: "" }
        require(names.distinct().size == names.size)
        require(expectedSplits == null || expectedSplits == names.toSet())
        require(members.all { it.manifest.minSdk == null || it.manifest.minSdk <= api })
        require(members.all { !it.manifest.splitRequired || members.size > 1 })
        val providedTypes = members.flatMap { it.manifest.splitTypes }.toSet()
        require(members.all { providedTypes.containsAll(it.manifest.requiredTypes) })
        val splits = members.filter { it.manifest.split != null }.associateBy { requireNotNull(it.manifest.split) }
        require(splits.keys.all { splitPattern.matches(it) && !it.contains("..") && !it.endsWith('.') })
        for ((name, member) in splits) {
            val manifest = member.manifest
            if (manifest.feature) {
                require(manifest.configFor == null)
            } else {
                require(manifest.usesSplit == null)
            }
            val parent = if (manifest.feature) manifest.usesSplit else manifest.configFor
            if (!parent.isNullOrEmpty()) {
                require(parent != name && splits[parent]?.manifest?.feature == true)
            }
            // Each feature chain must reach the base, not a cycle or a configuration split.
            val visited = HashSet<String>()
            var current: String? = name
            while (!current.isNullOrEmpty()) {
                require(visited.add(current))
                val node = requireNotNull(splits[current]).manifest
                current = if (node.feature) node.usesSplit else node.configFor
            }
        }
        return members.sortedBy { it.manifest.split ?: "" }
    }

    /** Length-prefixed canonical identity; independent of source filenames and input order. */
    fun identity(members: List<Member>, api: Int): String {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeUTF("aurx-verified-apk-set-v1")
            data.writeInt(api)
            data.writeInt(members.size)
            for (member in members.sortedBy { it.manifest.split ?: "" }) {
                data.writeUTF(member.manifest.packageName)
                data.writeLong(member.manifest.versionCode)
                data.writeUTF(member.manifest.split ?: "")
                data.writeLong(member.bytes)
                data.writeUTF(member.sha256)
                data.writeInt(member.signers.size)
                member.signers.sorted().forEach(data::writeUTF)
            }
        }
        return sha256(out.toByteArray())
    }
}
