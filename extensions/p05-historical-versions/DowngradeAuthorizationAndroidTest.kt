/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.history

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aurora.store.aurx.download.DownloadLease
import com.aurora.store.aurx.history.DowngradeAuthorizationPolicy as A
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DowngradeAuthorizationAndroidTest {
    @Test fun consumedRecordCannotBeReplayedAfterStoreReopen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pkg = "com.example.aurxconsent${UUID.randomUUID().toString().replace("-", "")}"
        val target = A.Target(
            pkg,
            12,
            100,
            "a".repeat(64),
            "a".repeat(64),
            A.Backend.ROOT,
            A.Baseline(15, listOf("b".repeat(64)), listOf("c".repeat(64)), 10, 20, 0)
        )
        val nonce = "d".repeat(32)
        val now = System.currentTimeMillis()
        val challenge = A.challenge(target, now)
        checkNotNull(DownloadLease.acquire(context.noBackupFilesDir, pkg)).use {
            try {
                assertTrue(DowngradeAuthorizationStore(context).approve(challenge, target, now))
                assertTrue(DowngradeAuthorizationStore(context).consume(target, nonce, now))
                val reopened = DowngradeAuthorizationStore(context)
                val record = checkNotNull(reopened.read(pkg))
                assertEquals(A.State.CONSUMED, record.state)
                assertEquals(nonce, record.operationNonce)
                assertFalse(reopened.consume(target, "e".repeat(32), now))
                assertFalse(reopened.approve(challenge, target, now))
                assertFalse(reopened.revoke(target))
            } finally {
                val root = File(context.noBackupFilesDir, "aurx-downgrade-consent-v1")
                listOf("", ".new", ".bak").forEach { File(root, "$pkg.bin$it").delete() }
            }
        }
    }
}
