package org.telegram.messenger.tapchat.backend

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * WorkManager entry points for the durable Supabase outbox.
 *
 * Call schedulePeriodic() after app startup/auth restoration, and
 * requestImmediate() after enqueueing a message or completing sign-in.
 * The periodic interval is WorkManager's minimum supported 15 minutes.
 */
object TapChatOutboxWorkScheduler {
    private const val PERIODIC_WORK_NAME = "tapchat-supabase-outbox-periodic"
    private const val IMMEDIATE_WORK_NAME = "tapchat-supabase-outbox-immediate"

    private fun networkConstraints(): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    fun schedulePeriodic(context: Context) {
        if (!TapChatSupabase.isConfigured()) return

        val request = PeriodicWorkRequestBuilder<TapChatOutboxSyncWorker>(
            15,
            TimeUnit.MINUTES
        )
            .setConstraints(networkConstraints())
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun requestImmediate(context: Context) {
        if (!TapChatSupabase.isConfigured()) return

        val request = OneTimeWorkRequestBuilder<TapChatOutboxSyncWorker>()
            .setConstraints(networkConstraints())
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(IMMEDIATE_WORK_NAME)
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(PERIODIC_WORK_NAME)
    }
}
