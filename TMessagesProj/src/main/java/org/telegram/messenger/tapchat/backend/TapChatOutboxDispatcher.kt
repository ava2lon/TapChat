package org.telegram.messenger.tapchat.backend

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.math.min

/**
 * Drains a batch from the durable local outbox into the Supabase message table.
 *
 * This is an explicit, lifecycle-owned operation. A caller should invoke it
 * after authentication, when connectivity returns, and after enqueueing a
 * message. A WorkManager scheduler can be added once the app's auth lifecycle
 * is wired to Supabase.
 */
class TapChatOutboxDispatcher(
    private val store: TapChatOutboxStore,
    private val conversations: TapChatConversationRepository
) {
    suspend fun flush(
        senderId: UUID,
        batchSize: Int = TapChatOutboxStore.DEFAULT_BATCH_SIZE,
        nowMillis: Long = System.currentTimeMillis()
    ): TapChatOutboxFlushResult {
        val claimed = store.claimPending(
            senderId = senderId,
            nowMillis = nowMillis,
            maxItems = batchSize
        )

        var sent = 0
        var retryScheduled = 0
        var permanentlyFailed = 0

        for (queued in claimed) {
            val metadata = try {
                Json.parseToJsonElement(queued.metadataJson).jsonObject
            } catch (error: Exception) {
                store.markPermanentFailure(
                    senderId = senderId,
                    clientMessageId = queued.clientMessageId,
                    error = "Invalid queued metadata JSON: ${error.message.orEmpty()}",
                    nowMillis = System.currentTimeMillis()
                )
                permanentlyFailed++
                continue
            }

            try {
                val remote = conversations.sendMessage(
                    conversationId = queued.conversationId,
                    senderId = senderId,
                    body = queued.body,
                    clientMessageId = queued.clientMessageId,
                    messageType = queued.messageType,
                    replyToId = queued.replyToId,
                    metadata = metadata
                )

                if (store.markSent(
                        senderId = senderId,
                        clientMessageId = queued.clientMessageId,
                        remoteMessageId = UUID.fromString(remote.id)
                    )
                ) {
                    sent++
                }
            } catch (cancelled: CancellationException) {
                // Leave this item in SENDING. The store reclaims it after the
                // stale-send timeout, preserving the original client UUID.
                throw cancelled
            } catch (error: Exception) {
                val retryAt = System.currentTimeMillis() + retryDelayMillis(queued.attemptCount)
                store.markRetryableFailure(
                    senderId = senderId,
                    clientMessageId = queued.clientMessageId,
                    error = "${error::class.simpleName}: ${error.message.orEmpty()}",
                    retryAtMillis = retryAt
                )
                retryScheduled++
            }
        }

        return TapChatOutboxFlushResult(
            attempted = claimed.size,
            sent = sent,
            retryScheduled = retryScheduled,
            permanentlyFailed = permanentlyFailed
        )
    }

    private fun retryDelayMillis(attemptCount: Int): Long {
        val exponent = min((attemptCount - 1).coerceAtLeast(0), MAX_BACKOFF_EXPONENT)
        return (INITIAL_RETRY_DELAY_MS * (1L shl exponent))
            .coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    companion object {
        private const val INITIAL_RETRY_DELAY_MS = 5_000L
        private const val MAX_RETRY_DELAY_MS = 15 * 60 * 1000L
        private const val MAX_BACKOFF_EXPONENT = 10
    }
}

data class TapChatOutboxFlushResult(
    val attempted: Int,
    val sent: Int,
    val retryScheduled: Int,
    val permanentlyFailed: Int
)
