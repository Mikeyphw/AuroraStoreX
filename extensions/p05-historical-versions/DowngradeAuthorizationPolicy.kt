/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.UUID

/** Consent is a one-shot capability for an exact verified target and installed baseline. */
internal object DowngradeAuthorizationPolicy {
    const val TTL_MS = 10 * 60 * 1000L
    private val digest = Regex("[0-9a-f]{64}")
    private val noncePattern = Regex("[0-9a-f]{32}")
    enum class Backend { ROOT, SHIZUKU }
    enum class State { APPROVED, REVOKED, CONSUMED }
    data class Baseline(val version: Long, val signers: List<String>, val apks: List<String>,
        val firstInstall: Long, val lastUpdate: Long, val user: Int)
    data class Target(val packageName: String, val version: Long, val generation: Long,
        val identity: String, val chainIdentity: String, val backend: Backend, val baseline: Baseline)
    data class Challenge(val target: Target, val nonce: String, val issuedAt: Long)
    data class Record(val fingerprint: String, val nonce: String, val issuedAt: Long, val state: State,
        val generation: Long, val operationNonce: String = "")

    fun fingerprint(target: Target): String {
        val baseline = target.baseline
        require(target.packageName.length in 1..255 && target.packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")))
        require(target.version > 0 && baseline.version > target.version && target.generation > 0)
        require(digest.matches(target.identity) && digest.matches(target.chainIdentity))
        require(baseline.signers.size in 1..32 && baseline.signers == baseline.signers.distinct().sorted() && baseline.signers.all(digest::matches))
        require(baseline.apks.size in 1..256 && baseline.apks == baseline.apks.sorted() && baseline.apks.all(digest::matches))
        require(baseline.firstInstall > 0 && baseline.lastUpdate >= baseline.firstInstall && baseline.user >= 0)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeUTF("aurx-downgrade-consent-v3-personal")
            data.writeUTF(target.packageName); data.writeLong(target.version); data.writeLong(target.generation)
            data.writeUTF(target.identity); data.writeUTF(target.chainIdentity); data.writeUTF(target.backend.name)
            data.writeLong(baseline.version); data.writeLong(baseline.firstInstall); data.writeLong(baseline.lastUpdate); data.writeInt(baseline.user)
            data.writeInt(baseline.signers.size); baseline.signers.forEach(data::writeUTF)
            data.writeInt(baseline.apks.size); baseline.apks.forEach(data::writeUTF)
        }
        return MessageDigest.getInstance("SHA-256").digest(out.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    fun challenge(target: Target, now: Long): Challenge {
        fingerprint(target); require(now > 0)
        return Challenge(target, UUID.randomUUID().toString().replace("-", ""), now)
    }

    fun fresh(issued: Long, now: Long): Boolean = issued > 0 && now >= issued && now - issued <= TTL_MS
    fun valid(record: Record): Boolean = digest.matches(record.fingerprint) && noncePattern.matches(record.nonce) &&
        record.issuedAt > 0 && record.generation > 0 &&
        (if (record.state == State.CONSUMED) noncePattern.matches(record.operationNonce) else record.operationNonce.isEmpty())

    fun approve(challenge: Challenge, actual: Target, now: Long): Record? {
        if (!fresh(challenge.issuedAt, now) || !noncePattern.matches(challenge.nonce)) return null
        val expected = fingerprint(challenge.target)
        if (expected != fingerprint(actual)) return null
        return Record(expected, challenge.nonce, challenge.issuedAt, State.APPROVED, actual.generation)
    }

    fun matches(record: Record?, target: Target, now: Long): Boolean = record != null && valid(record) &&
        record.state == State.APPROVED && record.generation == target.generation && fresh(record.issuedAt, now) &&
        record.fingerprint == fingerprint(target)

    fun revoke(record: Record?, target: Target): Record? = record?.takeIf { valid(it) && it.state == State.APPROVED &&
        it.generation == target.generation && it.fingerprint == fingerprint(target) }?.copy(state = State.REVOKED)

    // A future qualified backend must persist this transition before its first irreversible
    // action. The operation nonce prevents a crash/retry from granting a second attempt.
    fun consume(record: Record?, target: Target, operationNonce: String, now: Long): Record? =
        record?.takeIf { matches(it, target, now) && noncePattern.matches(operationNonce) }
            ?.copy(state = State.CONSUMED, operationNonce = operationNonce)
}
