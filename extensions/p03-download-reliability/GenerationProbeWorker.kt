/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.aurora.store.aurx.download

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/** Actual WorkManager worker, deliberately independent of live Play credentials. */
class GenerationProbeWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        Thread.sleep(1_000L)
        return Result.success(inputData)
    }
}
