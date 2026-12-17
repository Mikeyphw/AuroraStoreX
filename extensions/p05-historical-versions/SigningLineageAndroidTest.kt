/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.android.apksig.ApkSigner
import com.android.apksig.SigningCertificateLineage
import com.aurora.store.aurx.verification.ApkSetVerifier
import com.aurora.store.aurx.verification.SigningLineagePolicy
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.UUID
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SigningLineageAndroidTest {
    private data class Key(val privateKey: PrivateKey, val cert: X509Certificate) {
        fun signer(name: String) =
            ApkSigner.SignerConfig.Builder(name, privateKey, listOf(cert)).build()

        fun lineageSigner() =
            SigningCertificateLineage.SignerConfig.Builder(privateKey, cert).build()
    }

    private fun key(context: Context, name: String): Key {
        // These are deliberately synthetic test-only keys, never application credentials.
        val bytes = context.assets.open("aurx-lineage/$name-key.der").use { it.readBytes() }
        val certificate = context.assets.open("aurx-lineage/$name-cert.der").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        return Key(
            KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(bytes)),
            certificate
        )
    }

    @Test
    fun realRotationCapabilities() {
        // The all-feature instrumentation lane uses API 36; v3.1 active signer selection is required.
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 33)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixtures = instrumentation.context
        val directory = File(context.cacheDir, "aurx-lineage-${UUID.randomUUID()}")
        check(directory.mkdir())
        try {
            val input = File(directory, "base.apk")
            fixtures.assets.open("aurx-verification/fixture-base.apk").use { source ->
                input.outputStream().use { source.copyTo(it) }
            }
            val old = key(fixtures, "old")
            val new = key(fixtures, "new")

            fun sign(name: String, lineage: SigningCertificateLineage? = null): File {
                val output = File(directory, "$name.apk")
                val builder =
                    ApkSigner.Builder(
                        if (lineage ==
                            null
                        ) {
                            listOf(old.signer("old"))
                        } else {
                            listOf(old.signer("old"), new.signer("new"))
                        }
                    )
                        .setInputApk(input).setOutputApk(output).setMinSdkVersion(28)
                        .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(
                            true
                        )
                if (lineage != null) builder.setSigningCertificateLineage(lineage)
                builder.build().sign()
                return output
            }

            fun lineage(data: Boolean, rollback: Boolean) =
                SigningCertificateLineage.Builder(old.lineageSigner(), new.lineageSigner())
                    .setOriginalCapabilities(
                        SigningCertificateLineage.SignerCapabilities.Builder().setInstalledData(
                            data
                        ).setRollback(
                            rollback
                        ).build()
                    )
                    .build()

            fun proof(file: File) = ApkSetVerifier(context).verify(
                ApkSetVerifier.Request(
                    "org.aurx.fixture",
                    7,
                    listOf(ApkSetVerifier.Input(file, file.length())),
                    setOf("")
                )
            )
            proof(sign("old")).use { original ->
                for (data in listOf(false, true)) {
                    for (rollback in listOf(false, true)) {
                        proof(sign("new-$data-$rollback", lineage(data, rollback))).use { rotated ->
                            check(original.signerSha256 != rotated.signerSha256)
                            check(
                                SigningLineagePolicy.permits(
                                    Build.VERSION.SDK_INT,
                                    original.signingEvidence,
                                    rotated.signingEvidence,
                                    false
                                ) ==
                                    data
                            )
                            check(
                                SigningLineagePolicy.permits(
                                    Build.VERSION.SDK_INT,
                                    rotated.signingEvidence,
                                    original.signingEvidence,
                                    true
                                ) ==
                                    (rollback && data)
                            )
                        }
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
