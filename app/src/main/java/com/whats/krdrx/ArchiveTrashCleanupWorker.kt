package com.whats.krdrx

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

class ArchiveTrashCleanupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = try {
        NotificationArchiveDb(applicationContext).use { it.purgeExpiredTrash() }
        Result.success()
    } catch (_: Exception) {
        Result.retry()
    }
}
