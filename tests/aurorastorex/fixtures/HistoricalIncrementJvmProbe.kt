/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

fun main() {
    val m = HistoricalMetadataPolicy
    val base = HistoricalMetadataPolicy.File("base.apk", "BASE", 100)
    val split = HistoricalMetadataPolicy.File("config.arm64.apk", "SPLIT", 20)
    val files = listOf(base, split)
    val lib = HistoricalMetadataPolicy.Library("com.example.lib", 71)
    var count = 0
    fun accepted(action: () -> Unit) { action(); count++ }
    fun refused(action: () -> Unit) { check(runCatching(action).exceptionOrNull() is IllegalArgumentException); count++ }
    fun exact(pkg: String = "com.example.app", version: Long = 12, offer: Int = 1, size: Long = 120,
              sdk: Int = 35, libs: List<HistoricalMetadataPolicy.Library> = listOf(lib),
              packages: List<String> = listOf(lib.packageName), assets: Boolean = false,
              inventory: List<HistoricalMetadataPolicy.File> = files) =
        m.requireExact("com.example.app", 12, pkg, version, offer, size, sdk, libs, packages, assets, inventory)
    accepted { exact() }; accepted { exact(libs = emptyList(), packages = emptyList()) }
    refused { exact(pkg = "com.example.other") }; refused { exact(version = 13) }
    refused { exact(version = 0) }; refused { exact(offer = 0) }; refused { exact(offer = m.REQUEST_OFFER) }
    refused { exact(size = -1) }; refused { exact(sdk = 0) }; refused { exact(assets = true) }
    refused { exact(libs = listOf(lib.copy(version = 0))) }; refused { exact(libs = listOf(lib, lib)) }
    refused { exact(libs = listOf(lib.copy(packageName = "com.example.app"))) }
    refused { exact(packages = listOf("com.example.unknown")) }; refused { exact(inventory = emptyList()) }
    refused { exact(inventory = listOf(split)) }; refused { exact(inventory = listOf(base, base.copy(name = "other.apk"))) }
    refused { exact(inventory = listOf(base, split.copy(name = "BASE.APK"))) }
    refused { exact(inventory = listOf(base, split.copy(name = "../x.apk"))) }
    refused { exact(inventory = listOf(base, split.copy(bytes = 0))) }
    refused { exact(inventory = listOf(base, split.copy(kind = "OBB"))) }
    accepted { m.requireDelivery(12, 12, files, files.reversed()) }
    refused { m.requireDelivery(12, 0, files, files) }; refused { m.requireDelivery(12, 13, files, files) }
    refused { m.requireDelivery(12, 12, files, listOf(base)) }
    refused { m.requireDelivery(12, 12, files, listOf(base, split.copy(bytes = 21))) }
    refused { m.requireDelivery(12, 12, files, listOf(base, split.copy(name = "config.x86.apk"))) }
    println("PASS: $count exact metadata and variant cases")
    val p = DowngradeAuthorizationPolicy
    val a = "a".repeat(64); val b = "b".repeat(64); val c = "c".repeat(64)
    val baseline = DowngradeAuthorizationPolicy.Baseline(15, listOf(a), listOf(b), 10, 20, 0)
    val target = DowngradeAuthorizationPolicy.Target("com.example.app", 12, 100, c, c, DowngradeAuthorizationPolicy.Backend.ROOT, baseline)
    val now = 10000L
    val challenge = p.challenge(target, now)
    val record = requireNotNull(p.approve(challenge, target, now))
    check(p.valid(record) && p.matches(record, target, now))
    var auth = 1
    val mutations = listOf(target.copy(packageName = "com.example.other"), target.copy(version = 11), target.copy(generation = 101), target.copy(identity = a), target.copy(chainIdentity = b), target.copy(backend = DowngradeAuthorizationPolicy.Backend.SHIZUKU), target.copy(baseline = baseline.copy(version = 16)), target.copy(baseline = baseline.copy(signers = listOf(b))), target.copy(baseline = baseline.copy(apks = listOf(c))), target.copy(baseline = baseline.copy(firstInstall = 11)), target.copy(baseline = baseline.copy(lastUpdate = 21)), target.copy(baseline = baseline.copy(user = 10)))
    for (changed in mutations) { check(!p.matches(record, changed, now)); check(p.approve(challenge, changed, now) == null); auth += 2 }
    for (time in listOf(now-1, now+p.TTL_MS+1)) { check(!p.matches(record,target,time)); check(p.approve(challenge,target,time)==null); auth += 2 }
    check(p.matches(record,target,now+p.TTL_MS)); auth++
    val revoked = requireNotNull(p.revoke(record,target)); check(!p.matches(revoked,target,now)); check(p.consume(revoked,target,"f".repeat(32),now)==null); auth+=2
    val consumed = requireNotNull(p.consume(record,target,"e".repeat(32),now)); check(!p.matches(consumed,target,now)); check(p.consume(consumed,target,"f".repeat(32),now)==null); auth+=2
    check(p.consume(record,target,"bad",now)==null); check(!p.valid(record.copy(fingerprint="bad"))); check(!p.valid(record.copy(nonce="bad"))); auth+=3
    println("PASS: $auth downgrade consent binding, expiry, revocation and consumption cases")
}
