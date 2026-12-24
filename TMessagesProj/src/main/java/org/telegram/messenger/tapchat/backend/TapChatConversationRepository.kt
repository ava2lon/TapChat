package org.telegram.messenger.tapchat.backend

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.filter.FilterOperator
import io.github.jan.supabase.realtime.PostgresAction
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.postgresChangeFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.time.Instant
import java.util.UUID

/**
 * Data access for the existing TapChat conversations/messages schema.
 *
 * All calls run under the currently authenticated Supabase user and are
 * deliberately subject to the database's existing RLS policies.
 */
class TapChatConversationRepository(
    private val supabase: SupabaseClient
) {
    /**
     * Loads the signed-in user's conversation list with conversation metadata.
     * The query is scoped to the caller's membership and remains subject to RLS.
     */
    suspend fun loadMyConversations(): List<TapChatConversationMembership> {
        val userId = requireAuthenticatedUserId()
        return supabase.postgrest["conversation_members"].select(
            columns = Columns.raw(
                """
                conversation_id,
                user_id,
                role,
                joined_at,
                last_read_at,
                conversation:conversations (
                    id,
                    kind,
                    title,
                    created_by,
                    created_at,
                    updated_at
                )
                """.trimIndent()
            )
        ) {
            filter {
                eq("user_id", userId.toString())
            }
            order("joined_at", Order.DESCENDING)
        }.decodeList<TapChatConversationMembership>()
    }

    /**
     * Confirms the signed-in user is a member before a message is placed in the
     * local outbox. Database RLS remains authoritative at remote insertion.
     */
    suspend fun requireConversationMembership(conversationId: UUID) {
        val userId = requireAuthenticatedUserId()
        val memberships = supabase.postgrest["conversation_members"].select(
            columns = Columns.raw("conversation_id")
        ) {
            filter {
                eq("conversation_id", conversationId.toString())
                eq("user_id", userId.toString())
            }
            limit(1)
        }.decodeList<ConversationMembershipProbe>()

        check(memberships.isNotEmpty()) {
            "The signed-in user is not a member of this conversation."
        }
    }

    /**
     * Returns the newest page in chronological display order.
     * Pass the oldest row's createdAt as before to fetch an older page.
     */
    suspend fun loadMessages(
        conversationId: UUID,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        before: Instant? = null
    ): List<TapChatMessage> {
        require(pageSize in 1..MAX_PAGE_SIZE) {
            "pageSize must be between 1 and $MAX_PAGE_SIZE"
        }

        val rows = supabase.postgrest["messages"].select {
            filter {
                eq("conversation_id", conversationId.toString())
                if (before != null) {
                    lt("created_at", before.toString())
                }
            }
            order("created_at", Order.DESCENDING)
            limit(pageSize.toLong())
        }.decodeList<TapChatMessage>()

        return rows.filter { it.deletedAt == null }.asReversed()
    }

    /**
     * Inserts a text or media-placeholder message.
     *
     * Callers must generate clientMessageId once per logical message and
     * persist it in the local outbox. Reuse that same UUID on every retry.
     * The database has a unique(sender_id, client_message_id) constraint.
     */
    suspend fun sendMessage(
        conversationId: UUID,
        senderId: UUID,
        body: String,
        clientMessageId: UUID,
        messageType: String = "text",
        replyToId: UUID? = null,
        metadata: JsonObject = buildJsonObject {}
    ): TapChatMessage {
        require(body.isNotBlank() || messageType != "text") {
            "Text messages cannot be empty."
        }

        findByClientMessageId(senderId, clientMessageId)?.let { return it }

        val payload = NewTapChatMessage(
            conversationId = conversationId.toString(),
            senderId = senderId.toString(),
            clientMessageId = clientMessageId.toString(),
            body = body,
            messageType = messageType,
            replyToId = replyToId?.toString(),
            metadata = metadata
        )

        return try {
            supabase.postgrest["messages"]
                .insert(payload)
                .decodeSingle<TapChatMessage>()
        } catch (insertError: Exception) {
            // A concurrent retry can win the unique-key race. Return that
            // committed row if present; otherwise preserve the real failure.
            runCatching { findByClientMessageId(senderId, clientMessageId) }.getOrNull()
                ?: throw insertError
        }
    }

    suspend fun findByClientMessageId(
        senderId: UUID,
        clientMessageId: UUID
    ): TapChatMessage? {
        val rows = supabase.postgrest["messages"].select {
            filter {
                eq("sender_id", senderId.toString())
                eq("client_message_id", clientMessageId.toString())
            }
            limit(1)
        }.decodeList<TapChatMessage>()

        return rows.firstOrNull()
    }

    /**
     * Advances the signed-in member's conversation read cursor.
     * RLS requires user_id = auth.uid(); no other member can be updated.
     */
    suspend fun markConversationRead(
        conversationId: UUID,
        readAt: Instant = Instant.now()
    ) {
        val userId = requireAuthenticatedUserId()
        supabase.postgrest["conversation_members"].update(
            ReadCursorUpdate(lastReadAt = readAt.toString())
        ) {
            filter {
                eq("conversation_id", conversationId.toString())
                eq("user_id", userId.toString())
            }
        }
    }

    /**
     * Creates a filtered INSERT stream for one conversation.
     * Call start() before collecting changes and close() when leaving the chat.
     */
    fun observeNewMessages(conversationId: UUID): MessageInsertSubscription {
        val channel = supabase.realtime.channel("tapchat:conversation:$conversationId")
        val changes = channel.postgresChangeFlow<PostgresAction.Insert>(
            schema = "public"
        ) {
            table = "messages"
            filter("conversation_id", FilterOperator.EQ, conversationId.toString())
        }
        return MessageInsertSubscription(supabase, channel, changes)
    }

    /** Resolve the caller from the persisted Supabase session, never from UI input. */
    fun requireAuthenticatedUserId(): UUID {
        val rawId = supabase.auth.currentUserOrNull()?.id
            ?: error("A signed-in Supabase user is required.")
        return runCatching { UUID.fromString(rawId) }.getOrElse {
            error("The authenticated Supabase user ID is not a UUID.")
        }
    }

    companion object {
        const val DEFAULT_PAGE_SIZE = 40
        const val MAX_PAGE_SIZE = 100
    }
}

class MessageInsertSubscription internal constructor(
    private val supabase: SupabaseClient,
    private val channel: RealtimeChannel,
    val changes: Flow<PostgresAction.Insert>
) {
    suspend fun start() {
        supabase.realtime.connect()
        channel.subscribe(blockUntilSubscribed = true)
    }

    suspend fun close() {
        supabase.realtime.removeChannel(channel)
    }
}

@Serializable
data class TapChatMessage(
    val id: String,
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("sender_id") val senderId: String,
    @SerialName("client_message_id") val clientMessageId: String,
    val body: String,
    @SerialName("message_type") val messageType: String,
    @SerialName("reply_to_id") val replyToId: String? = null,
    val metadata: JsonObject = buildJsonObject {},
    @SerialName("created_at") val createdAt: String,
    @SerialName("edited_at") val editedAt: String? = null,
    @SerialName("deleted_at") val deletedAt: String? = null
)

@Serializable
private data class NewTapChatMessage(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("sender_id") val senderId: String,
    @SerialName("client_message_id") val clientMessageId: String,
    val body: String,
    @SerialName("message_type") val messageType: String,
    @SerialName("reply_to_id") val replyToId: String?,
    val metadata: JsonObject
)

@Serializable
private data class ReadCursorUpdate(
    @SerialName("last_read_at") val lastReadAt: String
)


@Serializable
private data class ConversationMembershipProbe(
    @SerialName("conversation_id") val conversationId: String
)

@Serializable
data class TapChatConversationMembership(
    @SerialName("conversation_id") val conversationId: String,
    @SerialName("user_id") val userId: String,
    val role: String,
    @SerialName("joined_at") val joinedAt: String,
    @SerialName("last_read_at") val lastReadAt: String? = null,
    val conversation: TapChatConversation
)

@Serializable
data class TapChatConversation(
    val id: String,
    val kind: String,
    val title: String? = null,
    @SerialName("created_by") val createdBy: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String
)
