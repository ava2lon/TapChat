package org.telegram.messenger.tapchat.backend

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Executes one network-constrained outbox drain.
 *
 * The worker never accepts a sender ID from WorkManager input. It derives the
 * sender from the persisted Supabase session and therefore cannot be directed
 * to flush another account's queue by untrusted work input.
 */
class TapChatOutboxSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!TapChatSupabase.isConfigured()) return Result.success()

        return try {
            val client = TapChatSupabase.initialize()
            val senderId = TapChatAuthRepository(client).currentUserId()
                ?.let(UUID::fromString)
                ?: return Result.success()

            val store = TapChatOutboxStore(applicationContext)
            val conversations = TapChatConversationRepository(client)
            TapChatOutboxDispatcher(store, conversations).flush(senderId)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IllegalArgumentException) {
            // A non-UUID auth subject cannot match the UUID-based database schema.
            Result.failure()
        } catch (_: Exception) {
            // WorkManager applies its bounded retry policy to infrastructure errors.
            Result.retry()
        }
    }
}
