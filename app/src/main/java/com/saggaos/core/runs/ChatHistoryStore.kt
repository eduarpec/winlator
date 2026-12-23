/*
 * SaggaOS beta 2.0 — Local Multi-Session Chat History Store (SQLite WAL)
 * License: LGPL-2.1 (see LICENSE in repository root)
 */
package com.saggaos.core.runs

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class ChatSessionSummary(
    val chatId: String,
    val title: String,
    val updatedAtMs: Long,
    val messageCount: Int
)

@Serializable
data class StoredChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val chatId: String,
    val author: String, // "USER" | "AXIS"
    val content: String,
    val reasoning: String = "",
    val shellRecord: ShellExecutionRecord? = null,
    val toolCalls: List<MessageToolCall> = emptyList(),
    val pipelineBadge: String? = null,
    val tokensPerSecond: Float = 0f,
    val latencyMs: Long = 0L,
    val guardModeLabel: String? = null,
    val fallbackBadge: String? = null,
    val runId: String? = null,
    val sequence: Int = 0,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Local SQLite WAL persistence for multiple chat sessions, supporting drawer listing,
 * switching, manual/automatic compaction, and deletion with zero cloud dependency.
 */
class ChatHistoryStore(context: Context) {

    private val dbHelper = ChatDbHelper(context.applicationContext)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    suspend fun listSessions(): List<ChatSessionSummary> = withContext(Dispatchers.IO) {
        val db = dbHelper.readableDatabase
        val result = mutableListOf<ChatSessionSummary>()
        val sql = """
            SELECT s.chat_id, s.title, s.updated_at,
                   (SELECT COUNT(*) FROM messages m WHERE m.chat_id = s.chat_id) AS msg_count
            FROM sessions s
            ORDER BY s.updated_at DESC
        """.trimIndent()
        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                result.add(
                    ChatSessionSummary(
                        chatId = c.getString(0),
                        title = c.getString(1),
                        updatedAtMs = c.getLong(2),
                        messageCount = c.getInt(3)
                    )
                )
            }
        }
        result
    }

    suspend fun createSession(title: String = "New Chat"): ChatSessionSummary = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString().take(12)
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("chat_id", id)
            put("title", title)
            put("updated_at", now)
        }
        dbHelper.writableDatabase.insertWithOnConflict("sessions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        ChatSessionSummary(chatId = id, title = title, updatedAtMs = now, messageCount = 0)
    }

    suspend fun updateSessionTitle(chatId: String, title: String) = withContext(Dispatchers.IO) {
        val values = ContentValues().apply {
            put("title", title.take(48))
            put("updated_at", System.currentTimeMillis())
        }
        dbHelper.writableDatabase.update("sessions", values, "chat_id = ?", arrayOf(chatId))
    }

    suspend fun loadMessages(chatId: String): List<StoredChatMessage> = withContext(Dispatchers.IO) {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<StoredChatMessage>()
        db.rawQuery(
            "SELECT payload_json FROM messages WHERE chat_id = ? ORDER BY timestamp_ms ASC, rowid ASC",
            arrayOf(chatId)
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString<StoredChatMessage>(c.getString(0))
                }.getOrNull()?.let { list.add(it) }
            }
        }
        list
    }

    suspend fun upsertMessage(message: StoredChatMessage) = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("message_id", message.id)
                put("chat_id", message.chatId)
                put("timestamp_ms", message.timestampMs)
                put("payload_json", json.encodeToString(message))
            }
            db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)

            val sessionUpdate = ContentValues().apply {
                put("updated_at", System.currentTimeMillis())
            }
            val updated = db.update("sessions", sessionUpdate, "chat_id = ?", arrayOf(message.chatId))
            if (updated == 0) {
                val newSession = ContentValues().apply {
                    put("chat_id", message.chatId)
                    put("title", message.content.lineSequence().firstOrNull()?.take(36)?.ifBlank { "New Chat" } ?: "New Chat")
                    put("updated_at", System.currentTimeMillis())
                }
                db.insertWithOnConflict("sessions", null, newSession, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun replaceMessages(chatId: String, messages: List<StoredChatMessage>) = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "chat_id = ?", arrayOf(chatId))
            for (msg in messages) {
                val values = ContentValues().apply {
                    put("message_id", msg.id)
                    put("chat_id", chatId)
                    put("timestamp_ms", msg.timestampMs)
                    put("payload_json", json.encodeToString(msg))
                }
                db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            val sessionUpdate = ContentValues().apply { put("updated_at", System.currentTimeMillis()) }
            db.update("sessions", sessionUpdate, "chat_id = ?", arrayOf(chatId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun deleteSession(chatId: String) = withContext(Dispatchers.IO) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "chat_id = ?", arrayOf(chatId))
            db.delete("sessions", "chat_id = ?", arrayOf(chatId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private class ChatDbHelper(context: Context) :
        SQLiteOpenHelper(context, "sagga_chats.db", null, 1) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS sessions (
                    chat_id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS messages (
                    message_id TEXT PRIMARY KEY,
                    chat_id TEXT NOT NULL,
                    timestamp_ms INTEGER NOT NULL,
                    payload_json TEXT NOT NULL
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_chat ON messages(chat_id, timestamp_ms)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS messages")
            db.execSQL("DROP TABLE IF EXISTS sessions")
            onCreate(db)
        }
    }
}
