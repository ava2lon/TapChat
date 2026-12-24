package org.telegram.messenger.tapchat.backend

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/**
 * Durable, account-scoped queue for messages awaiting Supabase delivery.
 *
 * The caller creates clientMessageId once and must reuse it for every retry.
 * The database is private to this app installation. It is not an E2EE store.
 */
class TapChatOutboxStore(context: Context) :
    SQLiteOpenHelper(
        context.applicationContext,
        DATABASE_NAME,
        null,
        DATABASE_VERSION
    ) {
    private val appContext = context.applicationContext

    init {
        // Keep a low-frequency recovery path once the outbox is first used.
        TapChatOutboxWorkScheduler.schedulePeriodic(appContext)
    }

    /**
     * Inserts a pending message. Re-enqueuing the same UUID and payload is
     * idempotent; reusing the UUID for different content is rejected.
     *
     * @return true when a new row was inserted, false when the identical row
     *         was already present.
     */
    @Synchronized
    fun enqueue(message: NewQueuedTapChatMessage): Boolean {
        require(message.body.isNotBlank() || message.messageType != "text") {
            "Text messages cannot be empty."
        }
        require(message.metadataJson.isNotBlank()) {
            "metadataJson must contain a JSON object."
        }

        val db = writableDatabase
        val inserted = db.insertWithOnConflict(
            TABLE_MESSAGES,
            null,
            message.toContentValues(),
            SQLiteDatabase.CONFLICT_IGNORE
        )

        if (inserted != -1L) {
            TapChatOutboxWorkScheduler.requestImmediate(appContext)
            return true
        }

        val existing = findByClientMessageId(db, message.senderId, message.clientMessageId)
            ?: error("Outbox insert was ignored but the existing row could not be found.")

        check(existing.hasSamePayload(message)) {
            "clientMessageId is already assigned to a different message."
        }
        // Re-enqueueing an identical pending message is also a useful sync trigger.
        TapChatOutboxWorkScheduler.requestImmediate(appContext)
        return false
    }

    /**
     * Atomically claims due messages for one authenticated Supabase user.
     * A process crash leaves rows in SENDING; claims older than
     * staleSendingAfterMs are returned to PENDING before the next claim.
     */
    @Synchronized
    fun claimPending(
        senderId: UUID,
        nowMillis: Long = System.currentTimeMillis(),
        maxItems: Int = DEFAULT_BATCH_SIZE,
        staleSendingAfterMs: Long = DEFAULT_STALE_SENDING_MS
    ): List<QueuedTapChatMessage> {
        require(maxItems in 1..MAX_BATCH_SIZE) {
            "maxItems must be between 1 and $MAX_BATCH_SIZE."
        }
        require(staleSendingAfterMs > 0) { "staleSendingAfterMs must be positive." }

        val db = writableDatabase
        val claimed = ArrayList<QueuedTapChatMessage>()
        db.beginTransaction()
        try {
            db.update(
                TABLE_MESSAGES,
                ContentValues().apply {
                    put(COLUMN_STATE, OutboxState.PENDING.value)
                    put(COLUMN_UPDATED_AT, nowMillis)
                },
                "$COLUMN_SENDER_ID=? AND $COLUMN_STATE=? AND $COLUMN_UPDATED_AT<=?",
                arrayOf(
                    senderId.toString(),
                    OutboxState.SENDING.value,
                    (nowMillis - staleSendingAfterMs).toString()
                )
            )

            val candidates = ArrayList<QueuedTapChatMessage>()
            db.query(
                TABLE_MESSAGES,
                null,
                "$COLUMN_SENDER_ID=? AND $COLUMN_STATE=? AND $COLUMN_NEXT_ATTEMPT_AT<=?",
                arrayOf(
                    senderId.toString(),
                    OutboxState.PENDING.value,
                    nowMillis.toString()
                ),
                null,
                null,
                "$COLUMN_CREATED_AT ASC",
                maxItems.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) candidates += cursor.toQueuedMessage()
            }

            for (row in candidates) {
                val attempt = row.attemptCount + 1
                val updated = db.update(
                    TABLE_MESSAGES,
                    ContentValues().apply {
                        put(COLUMN_STATE, OutboxState.SENDING.value)
                        put(COLUMN_ATTEMPT_COUNT, attempt)
                        put(COLUMN_UPDATED_AT, nowMillis)
                    },
                    "$COLUMN_CLIENT_MESSAGE_ID=? AND $COLUMN_SENDER_ID=? AND $COLUMN_STATE=?",
                    arrayOf(
                        row.clientMessageId.toString(),
                        senderId.toString(),
                        OutboxState.PENDING.value
                    )
                )
                if (updated == 1) {
                    claimed += row.copy(
                        state = OutboxState.SENDING,
                        attemptCount = attempt,
                        updatedAtMillis = nowMillis
                    )
                }
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return claimed
    }

    @Synchronized
    fun markSent(
        senderId: UUID,
        clientMessageId: UUID,
        remoteMessageId: UUID,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean = updateForMessage(
        senderId,
        clientMessageId,
        ContentValues().apply {
            put(COLUMN_STATE, OutboxState.SENT.value)
            put(COLUMN_REMOTE_MESSAGE_ID, remoteMessageId.toString())
            putNull(COLUMN_LAST_ERROR)
            put(COLUMN_UPDATED_AT, nowMillis)
        },
        allowedStates = arrayOf(OutboxState.PENDING, OutboxState.SENDING)
    )

    @Synchronized
    fun markRetryableFailure(
        senderId: UUID,
        clientMessageId: UUID,
        error: String,
        retryAtMillis: Long,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean = updateForMessage(
        senderId,
        clientMessageId,
        ContentValues().apply {
            put(COLUMN_STATE, OutboxState.PENDING.value)
            put(COLUMN_NEXT_ATTEMPT_AT, retryAtMillis)
            put(COLUMN_LAST_ERROR, error.take(MAX_ERROR_LENGTH))
            put(COLUMN_UPDATED_AT, nowMillis)
        },
        allowedStates = arrayOf(OutboxState.SENDING)
    )

    @Synchronized
    fun markPermanentFailure(
        senderId: UUID,
        clientMessageId: UUID,
        error: String,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean = updateForMessage(
        senderId,
        clientMessageId,
        ContentValues().apply {
            put(COLUMN_STATE, OutboxState.FAILED.value)
            put(COLUMN_LAST_ERROR, error.take(MAX_ERROR_LENGTH))
            put(COLUMN_UPDATED_AT, nowMillis)
        },
        allowedStates = arrayOf(OutboxState.SENDING)
    )

    /** Explicit user retry for a message previously marked as permanently failed. */
    @Synchronized
    fun retryFailed(
        senderId: UUID,
        clientMessageId: UUID,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean = updateForMessage(
        senderId,
        clientMessageId,
        ContentValues().apply {
            put(COLUMN_STATE, OutboxState.PENDING.value)
            put(COLUMN_NEXT_ATTEMPT_AT, nowMillis)
            putNull(COLUMN_LAST_ERROR)
            put(COLUMN_UPDATED_AT, nowMillis)
        },
        allowedStates = arrayOf(OutboxState.FAILED)
    )

    @Synchronized
    fun listPending(senderId: UUID): List<QueuedTapChatMessage> {
        val rows = ArrayList<QueuedTapChatMessage>()
        readableDatabase.query(
            TABLE_MESSAGES,
            null,
            "$COLUMN_SENDER_ID=? AND $COLUMN_STATE IN (?, ?)",
            arrayOf(
                senderId.toString(),
                OutboxState.PENDING.value,
                OutboxState.SENDING.value
            ),
            null,
            null,
            "$COLUMN_CREATED_AT ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) rows += cursor.toQueuedMessage()
        }
        return rows
    }

    @Synchronized
    fun countPending(senderId: UUID): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_MESSAGES WHERE $COLUMN_SENDER_ID=? AND $COLUMN_STATE IN (?, ?)",
            arrayOf(
                senderId.toString(),
                OutboxState.PENDING.value,
                OutboxState.SENDING.value
            )
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    /** Remove only acknowledged rows; failed messages remain inspectable. */
    @Synchronized
    fun purgeSentBefore(cutoffMillis: Long): Int =
        writableDatabase.delete(
            TABLE_MESSAGES,
            "$COLUMN_STATE=? AND $COLUMN_UPDATED_AT<?",
            arrayOf(OutboxState.SENT.value, cutoffMillis.toString())
        )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_MESSAGES (
                $COLUMN_CLIENT_MESSAGE_ID TEXT NOT NULL,
                $COLUMN_CONVERSATION_ID TEXT NOT NULL,
                $COLUMN_SENDER_ID TEXT NOT NULL,
                $COLUMN_BODY TEXT NOT NULL,
                $COLUMN_MESSAGE_TYPE TEXT NOT NULL,
                $COLUMN_REPLY_TO_ID TEXT,
                $COLUMN_METADATA_JSON TEXT NOT NULL,
                $COLUMN_STATE TEXT NOT NULL,
                $COLUMN_ATTEMPT_COUNT INTEGER NOT NULL DEFAULT 0,
                $COLUMN_NEXT_ATTEMPT_AT INTEGER NOT NULL,
                $COLUMN_CREATED_AT INTEGER NOT NULL,
                $COLUMN_UPDATED_AT INTEGER NOT NULL,
                $COLUMN_REMOTE_MESSAGE_ID TEXT,
                $COLUMN_LAST_ERROR TEXT,
                PRIMARY KEY ($COLUMN_SENDER_ID, $COLUMN_CLIENT_MESSAGE_ID)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_tapchat_outbox_due ON $TABLE_MESSAGES " +
                "($COLUMN_SENDER_ID, $COLUMN_STATE, $COLUMN_NEXT_ATTEMPT_AT, $COLUMN_CREATED_AT)"
        )
        db.execSQL(
            "CREATE INDEX idx_tapchat_outbox_cleanup ON $TABLE_MESSAGES " +
                "($COLUMN_STATE, $COLUMN_UPDATED_AT)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Schema changes must be additive and versioned; never drop queued messages.
    }

    private fun updateForMessage(
        senderId: UUID,
        clientMessageId: UUID,
        values: ContentValues,
        allowedStates: Array<OutboxState>
    ): Boolean {
        require(allowedStates.isNotEmpty()) { "At least one allowed state is required." }
        val statePlaceholders = allowedStates.joinToString(",") { "?" }
        val selectionArgs = arrayOf(
            senderId.toString(),
            clientMessageId.toString(),
            *allowedStates.map { it.value }.toTypedArray()
        )
        return writableDatabase.update(
            TABLE_MESSAGES,
            values,
            "$COLUMN_SENDER_ID=? AND $COLUMN_CLIENT_MESSAGE_ID=? AND $COLUMN_STATE IN ($statePlaceholders)",
            selectionArgs
        ) == 1
    }

    private fun findByClientMessageId(
        db: SQLiteDatabase,
        senderId: UUID,
        clientMessageId: UUID
    ): QueuedTapChatMessage? {
        db.query(
            TABLE_MESSAGES,
            null,
            "$COLUMN_SENDER_ID=? AND $COLUMN_CLIENT_MESSAGE_ID=?",
            arrayOf(senderId.toString(), clientMessageId.toString()),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toQueuedMessage() else null
        }
    }

    private fun NewQueuedTapChatMessage.toContentValues(): ContentValues =
        ContentValues().apply {
            put(COLUMN_CLIENT_MESSAGE_ID, clientMessageId.toString())
            put(COLUMN_CONVERSATION_ID, conversationId.toString())
            put(COLUMN_SENDER_ID, senderId.toString())
            put(COLUMN_BODY, body)
            put(COLUMN_MESSAGE_TYPE, messageType)
            if (replyToId == null) putNull(COLUMN_REPLY_TO_ID)
            else put(COLUMN_REPLY_TO_ID, replyToId.toString())
            put(COLUMN_METADATA_JSON, metadataJson)
            put(COLUMN_STATE, OutboxState.PENDING.value)
            put(COLUMN_ATTEMPT_COUNT, 0)
            put(COLUMN_NEXT_ATTEMPT_AT, createdAtMillis)
            put(COLUMN_CREATED_AT, createdAtMillis)
            put(COLUMN_UPDATED_AT, createdAtMillis)
        }

    private fun QueuedTapChatMessage.hasSamePayload(
        message: NewQueuedTapChatMessage
    ): Boolean =
        conversationId == message.conversationId &&
            senderId == message.senderId &&
            body == message.body &&
            messageType == message.messageType &&
            replyToId == message.replyToId &&
            metadataJson == message.metadataJson

    private fun Cursor.toQueuedMessage(): QueuedTapChatMessage =
        QueuedTapChatMessage(
            clientMessageId = UUID.fromString(getString(getColumnIndexOrThrow(COLUMN_CLIENT_MESSAGE_ID))),
            conversationId = UUID.fromString(getString(getColumnIndexOrThrow(COLUMN_CONVERSATION_ID))),
            senderId = UUID.fromString(getString(getColumnIndexOrThrow(COLUMN_SENDER_ID))),
            body = getString(getColumnIndexOrThrow(COLUMN_BODY)),
            messageType = getString(getColumnIndexOrThrow(COLUMN_MESSAGE_TYPE)),
            replyToId = getString(getColumnIndexOrThrow(COLUMN_REPLY_TO_ID))?.let { UUID.fromString(it) },
            metadataJson = getString(getColumnIndexOrThrow(COLUMN_METADATA_JSON)),
            state = OutboxState.fromValue(getString(getColumnIndexOrThrow(COLUMN_STATE))),
            attemptCount = getInt(getColumnIndexOrThrow(COLUMN_ATTEMPT_COUNT)),
            nextAttemptAtMillis = getLong(getColumnIndexOrThrow(COLUMN_NEXT_ATTEMPT_AT)),
            createdAtMillis = getLong(getColumnIndexOrThrow(COLUMN_CREATED_AT)),
            updatedAtMillis = getLong(getColumnIndexOrThrow(COLUMN_UPDATED_AT)),
            remoteMessageId = getString(getColumnIndexOrThrow(COLUMN_REMOTE_MESSAGE_ID))
                ?.let(UUID::fromString),
            lastError = getString(getColumnIndexOrThrow(COLUMN_LAST_ERROR))
        )

    companion object {
        const val DATABASE_NAME = "tapchat-outbox.db"
        const val DATABASE_VERSION = 1
        const val DEFAULT_BATCH_SIZE = 20
        const val MAX_BATCH_SIZE = 100
        const val DEFAULT_STALE_SENDING_MS = 5 * 60 * 1000L
        const val MAX_ERROR_LENGTH = 1000

        private const val TABLE_MESSAGES = "outbox_messages"
        private const val COLUMN_CLIENT_MESSAGE_ID = "client_message_id"
        private const val COLUMN_CONVERSATION_ID = "conversation_id"
        private const val COLUMN_SENDER_ID = "sender_id"
        private const val COLUMN_BODY = "body"
        private const val COLUMN_MESSAGE_TYPE = "message_type"
        private const val COLUMN_REPLY_TO_ID = "reply_to_id"
        private const val COLUMN_METADATA_JSON = "metadata_json"
        private const val COLUMN_STATE = "state"
        private const val COLUMN_ATTEMPT_COUNT = "attempt_count"
        private const val COLUMN_NEXT_ATTEMPT_AT = "next_attempt_at_ms"
        private const val COLUMN_CREATED_AT = "created_at_ms"
        private const val COLUMN_UPDATED_AT = "updated_at_ms"
        private const val COLUMN_REMOTE_MESSAGE_ID = "remote_message_id"
        private const val COLUMN_LAST_ERROR = "last_error"
    }
}

enum class OutboxState(val value: String) {
    PENDING("pending"),
    SENDING("sending"),
    SENT("sent"),
    FAILED("failed");

    companion object {
        fun fromValue(value: String): OutboxState =
            entries.firstOrNull { it.value == value }
                ?: error("Unknown outbox state: $value")
    }
}

data class NewQueuedTapChatMessage(
    val clientMessageId: UUID,
    val conversationId: UUID,
    val senderId: UUID,
    val body: String,
    val messageType: String = "text",
    val replyToId: UUID? = null,
    val metadataJson: String = "{}",
    val createdAtMillis: Long = System.currentTimeMillis()
)

data class QueuedTapChatMessage(
    val clientMessageId: UUID,
    val conversationId: UUID,
    val senderId: UUID,
    val body: String,
    val messageType: String,
    val replyToId: UUID?,
    val metadataJson: String,
    val state: OutboxState,
    val attemptCount: Int,
    val nextAttemptAtMillis: Long,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    val remoteMessageId: UUID?,
    val lastError: String?
)
