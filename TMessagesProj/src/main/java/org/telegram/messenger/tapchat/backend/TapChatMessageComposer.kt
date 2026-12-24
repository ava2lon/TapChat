package org.telegram.messenger.tapchat.backend

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.util.UUID

/**
 * Text-composer boundary for chats that already have a real Supabase identity.
 *
 * The caller must provide Supabase conversation/reply UUIDs obtained from the
 * authenticated conversation repository. Telegram dialog IDs and Telegram
 * message IDs are deliberately not accepted or translated here.
 *
 * A clientMessageId belongs to one logical send. Retain and reuse it if the
 * caller retries enqueueing that same send.
 */
class TapChatMessageComposer(
    private val supabase: SupabaseClient,
    private val outbox: TapChatOutboxStore,
    private val conversations: TapChatConversationRepository = TapChatConversationRepository(supabase)
) {
    suspend fun queueText(
        conversationId: UUID,
        body: CharSequence,
        replyToId: UUID? = null,
        metadata: JsonObject = buildJsonObject {},
        clientMessageId: UUID = UUID.randomUUID()
    ): TapChatQueueReceipt {
        val text = body.toString()
        require(text.isNotBlank()) { "Text messages cannot be empty." }
        require(text.length <= MAX_TEXT_LENGTH) {
            "Text messages cannot exceed $MAX_TEXT_LENGTH characters."
        }

        // Reject stale or arbitrary conversation IDs before writing locally.
        // RLS remains the final authorization boundary at remote insertion.
        conversations.requireConversationMembership(conversationId)

        val authenticatedUserId = supabase.auth.currentUserOrNull()?.id
            ?: error("A signed-in Supabase user is required before sending.")
        val senderId = runCatching { UUID.fromString(authenticatedUserId) }.getOrElse {
            error("The authenticated Supabase user ID is not a UUID.")
        }

        val inserted = outbox.enqueue(
            NewQueuedTapChatMessage(
                clientMessageId = clientMessageId,
                conversationId = conversationId,
                senderId = senderId,
                body = text,
                messageType = "text",
                replyToId = replyToId,
                metadataJson = Json.encodeToString(metadata)
            )
        )

        return TapChatQueueReceipt(
            clientMessageId = clientMessageId,
            conversationId = conversationId,
            senderId = senderId,
            inserted = inserted
        )
    }

    companion object {
        const val MAX_TEXT_LENGTH = 100_000
    }
}

/**
 * A successful receipt means the message is durably queued locally, not that
 * Supabase has acknowledged delivery. Observe the outbox state for delivery.
 */
data class TapChatQueueReceipt(
    val clientMessageId: UUID,
    val conversationId: UUID,
    val senderId: UUID,
    val inserted: Boolean
)
