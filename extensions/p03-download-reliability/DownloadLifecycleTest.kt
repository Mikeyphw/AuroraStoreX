/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.aurora.store.aurx.persistence.ForkOpenHelperFactory
import com.aurora.store.aurx.persistence.ForkSchema
import com.aurora.store.data.model.DownloadStatus
import com.aurora.store.data.room.AuroraDatabase
import com.aurora.store.data.room.account.AccountConverter
import com.aurora.store.data.room.download.DownloadConverter
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real on-device Room, WorkManager and loopback TLS transport; no Play account required. */
@RunWith(AndroidJUnit4::class)
class DownloadLifecycleTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun roomRetryAndOldNotificationTupleCannotCancelReplacement() = runBlocking {
        val name = "aurx-m05-${UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, AuroraDatabase::class.java, name)
            .openHelperFactory(ForkOpenHelperFactory)
            .addTypeConverter(DownloadConverter(Json))
            .addTypeConverter(AccountConverter())
            .addMigrations(ForkSchema.LEGACY_17_TO_16)
            .addCallback(ForkSchema.CALLBACK)
            .build()
        try {
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL(
                    """
                    INSERT INTO download (packageName, versionCode, offerType, isInstalled,
                    displayName, iconURL, size, id, downloadStatus, progress, speed, timeRemaining,
                    totalFiles, downloadedFiles, fileList, sharedLibs, targetSdk, downloadedAt, requiresGMS)
                    VALUES ('com.example.aurxm05', 1, 0, 0, 'test', '', 0, 0, 'FAILED', 0, 0, 0, 0, 0, '[]', '[]', 1, 100, 0)
                    """.trimIndent()
                )
                val dao = db.downloadDao()
                val row = checkNotNull(dao.findDownload("com.example.aurxm05"))
                assertTrue(DownloadCoordinator(db).retry(row))
                val replacement = checkNotNull(dao.findDownload(row.packageName))
                assertTrue(replacement.downloadedAt > row.downloadedAt)
                assertEquals(
                    0,
                    dao.cancelAttempt(row.packageName, row.versionCode, row.downloadedAt)
                )
                assertEquals(
                    1,
                    dao.cancelAttempt(
                        replacement.packageName,
                        replacement.versionCode,
                        replacement.downloadedAt
                    )
                )
                assertEquals(DownloadStatus.CANCELLED, dao.findDownload(row.packageName)?.status)
                assertEquals(
                    1,
                    dao.transitionAttempt(
                        replacement.packageName,
                        replacement.versionCode,
                        replacement.downloadedAt,
                        DownloadStatus.CANCELLED,
                        DownloadStatus.AWAITING_INSTALL
                    )
                )
                val pending = checkNotNull(dao.findDownload(row.packageName))
                val sql = db.openHelper.writableDatabase
                val last =
                    sql.query(
                        "SELECT last_generation FROM aurx_persistence_meta WHERE singleton = 1"
                    ).use {
                        check(it.moveToFirst())
                        it.getLong(0)
                    }
                sql.execSQL(
                    "UPDATE aurx_persistence_meta SET last_generation = ? WHERE singleton = 1",
                    arrayOf(Long.MAX_VALUE)
                )
                assertTrue(runCatching { DownloadCoordinator(db).retryMissing(pending) }.isFailure)
                val rolledBack = checkNotNull(dao.findDownload(row.packageName))
                assertEquals(DownloadStatus.AWAITING_INSTALL, rolledBack.status)
                assertEquals(pending.downloadedAt, rolledBack.downloadedAt)
                sql.execSQL(
                    "UPDATE aurx_persistence_meta SET last_generation = ? WHERE singleton = 1",
                    arrayOf(last)
                )
                assertTrue(DownloadCoordinator(db).retryMissing(pending))
                val recovered = checkNotNull(dao.findDownload(row.packageName))
                assertEquals(DownloadStatus.QUEUED, recovered.status)
                assertTrue(recovered.downloadedAt > pending.downloadedAt)
                assertTrue(!DownloadCoordinator(db).retryMissing(pending))
            }
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun workManagerUniqueGenerationAndCompetingRequests() = runBlocking {
        val manager = runCatching { WorkManager.getInstance(context) }.getOrElse {
            WorkManager.initialize(context, Configuration.Builder().build())
            WorkManager.getInstance(context)
        }
        val tag = "aurx-test:${UUID.randomUUID()}:1:100"
        val data = Data.Builder().putLong("ATTEMPT_GENERATION", 100L).build()
        val first =
            OneTimeWorkRequestBuilder<GenerationProbeWorker>()
                .addTag(tag)
                .setInputData(data)
                .setInitialDelay(
                    3,
                    TimeUnit.SECONDS
                ).build()
        val duplicate =
            OneTimeWorkRequestBuilder<GenerationProbeWorker>()
                .addTag(tag)
                .setInputData(data)
                .setInitialDelay(
                    3,
                    TimeUnit.SECONDS
                ).build()
        try {
            withContext(Dispatchers.IO) {
                manager.enqueueUniqueWork(tag, ExistingWorkPolicy.KEEP, first).result.get()
                manager.enqueueUniqueWork(tag, ExistingWorkPolicy.KEEP, duplicate).result.get()
            }
            // The first request has a scheduling delay, so it stays unfinished during KEEP.
            val state = withTimeout(30_000L) {
                manager.getWorkInfoByIdFlow(first.id)
                    .filter { it?.state?.isFinished == true }
                    .first()
            }
            assertEquals(WorkInfo.State.SUCCEEDED, state?.state)
            assertEquals(100L, checkNotNull(state).outputData.getLong("ATTEMPT_GENERATION", -1L))
            assertEquals(1, manager.getWorkInfosByTagFlow(tag).first().size)
        } finally {
            withContext(Dispatchers.IO) { manager.cancelAllWorkByTag(tag).result.get() }
        }
        Unit
    }

    private fun tls(): Pair<SSLContext, X509TrustManager> {
        val password = "aurx-test-only".toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12")
        InstrumentationRegistry.getInstrumentation().context.assets
            .open("aurx/loopback-test.p12").use {
                keyStore.load(it, password)
            }
        val keys =
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
        val trust =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
        val manager = trust.trustManagers.filterIsInstance<X509TrustManager>().single()
        val ssl =
            SSLContext.getInstance("TLS").apply { init(keys.keyManagers, arrayOf(manager), null) }
        return ssl to manager
    }

    @Test
    fun realTlsResumeAndWatchdogCancelsSlowDrip() = runBlocking(Dispatchers.IO) {
        val (ssl, trust) = tls()
        val client = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, trust).build()

        suspend fun exercise(slow: Boolean) {
            val server = ssl.serverSocketFactory.createServerSocket(
                0,
                1,
                InetAddress.getByName("127.0.0.1")
            ) as SSLServerSocket
            val sawRange = AtomicBoolean(false)
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.equals("Range: bytes=3-", ignoreCase = true)) {
                                sawRange.set(
                                    true
                                )
                            }
                        }
                        val output = socket.getOutputStream()
                        output.write(
                            (
                                "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes 3-7/8\r\n" +
                                    "Content-Length: 5\r\nConnection: close\r\n\r\n"
                                ).toByteArray()
                        )
                        output.flush()
                        if (slow) {
                            output.write(4)
                            output.flush()
                            Thread.sleep(4_000L)
                        } else {
                            output.write(byteArrayOf(4, 5, 6, 7, 8))
                            output.flush()
                        }
                    }
                }
            }
            try {
                val request = Request.Builder().url("https://127.0.0.1:${server.localPort}/payload")
                    .header("Range", "bytes=3-").header("Accept-Encoding", "identity").build()
                val output = ByteArrayOutputStream()
                val result = runCatching {
                    DownloadTransport.execute(
                        client,
                        request,
                        { true },
                        windowNanos = if (slow) 1_000_000_000L else 10_000_000_000L,
                        minimumBytes = 5L,
                        pollMillis = 50L
                    ) { response, progress ->
                        val plan =
                            TransferPolicy.plan(
                                3,
                                response.code,
                                response.header("Content-Range"),
                                response.body.contentLength(),
                                response.header("Content-Encoding"),
                                8,
                                8
                            )
                        progress.expect(5L)
                        TransferPolicy.copy(response.body.byteStream(), output, plan, {}) {
                            progress.received(it)
                        }
                    }
                }
                if (slow) {
                    assertTrue(result.exceptionOrNull() is DownloadTransport.Stalled)
                    assertTrue(output.size() <= 1)
                } else {
                    result.getOrThrow()
                    assertArrayEquals(byteArrayOf(4, 5, 6, 7, 8), output.toByteArray())
                    assertTrue(sawRange.get())
                }
            } finally {
                server.close()
                worker.interrupt()
                worker.join(5_000L)
            }
        }
        exercise(false)
        exercise(true)
    }
}
