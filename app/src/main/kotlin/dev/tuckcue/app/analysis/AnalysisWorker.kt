package dev.tuckcue.app.analysis

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.tuckcue.app.App

/** Durable wake-up for the pipeline. Only the item ID is stored in WorkManager's database. */
class AnalysisWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as App
        app.ready.await()
        val id = inputData.getLong(ITEM_ID, ALL)
        // The backlog after an upgrade, restore or crash is one job, not one per item.
        // shortcut: no progress is kept between runs; finished items simply stop being listed.
        if (id == ALL) app.repository.items.needingAnalysis().forEach { app.pipeline.analyze(it) } else app.pipeline.analyze(id)
        return Result.success()
    }

    companion object {
        private const val ITEM_ID = "item"
        private const val ALL = -1L

        /** Finishes whatever is unread. Does nothing but one query when there is nothing to do. */
        fun enqueuePending(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniqueWork("analyze-pending", ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<AnalysisWorker>().build())
        }

        fun enqueue(context: Context, itemId: Long) {
            val request = OneTimeWorkRequestBuilder<AnalysisWorker>().setInputData(workDataOf(ITEM_ID to itemId)).build()
            // Appending keeps an edit made during a running analysis from being lost.
            WorkManager.getInstance(context).enqueueUniqueWork("analyze-$itemId", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}
