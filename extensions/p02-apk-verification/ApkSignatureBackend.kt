/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.aurora.store.aurx.verification

import com.android.apksig.ApkVerifier
import java.io.File

/** Verify the scheme and active signer set that the selected Android API actually accepts. */
internal object ApkSignatureBackend {
    const val MIN_API = 23

    fun requiresSigningBlock(api: Int, targetSdk: Int): Boolean = api >= 30 && targetSdk >= 30

    fun verify(file: File, api: Int, targetSdk: Int): Set<String> {
        require(api >= MIN_API && targetSdk > 0)
        val result = ApkVerifier.Builder(file)
            .setMinCheckedPlatformVersion(api)
            .setMaxCheckedPlatformVersion(api)
            .build()
            .verify()
        require(result.isVerified)
        val modern = result.isVerifiedUsingV2Scheme || result.isVerifiedUsingV3Scheme ||
            result.isVerifiedUsingV31Scheme
        require(modern || (result.isVerifiedUsingV1Scheme && !requiresSigningBlock(api, targetSdk)))
        val certificates = result.signerCertificates
        require(certificates.isNotEmpty())
        return certificates.map { ApkSetPolicy.sha256(it.encoded) }.toSet().also {
            require(it.size == certificates.size)
        }
    }
}
