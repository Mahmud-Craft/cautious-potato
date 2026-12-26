package com.aura.live.data

import android.content.ContentValues
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Single source of truth for saved transcripts.
 *
 * SQLite work runs on one dedicated thread so inserts keep their order, and
 * every callback is delivered on the main thread. Screens never touch the
 * database directly.
 */
class ChatRepository(context: Context) {

    private val database = ChatDatabase(context)
    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aura-chat").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun loadRecent(limit: Int = 800, callback: (List<ChatMessage>) -> Unit) {
        io.execute {
            val messages = ArrayList<ChatMessage>()
            runCatching {
                database.readableDatabase.query(
                    "messages",
                    arrayOf("_id", "session_id", "role", "text", "created_at"),
                    null,
                    null,
                    null,
                    null,
                    "created_at DESC, _id DESC",
                    limit.toString()
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        messages += cursor.toMessage()
                    }
                }
                messages.reverse()
            }
            main.post { callback(messages) }
        }
    }

    /**
     * Bounded transcript of saved turns before the current session. Called
     * when a live session connects; the query is tiny and indexed by rowid,
     * and the result is labelled old reference data by the system prompt.
     */
    fun recentTranscriptBlock(
        limit: Int,
        excludeSessionId: String? = null,
        maxChars: Int = 3_500
    ): String {
        if (limit <= 0) return ""
        val safeLimit = limit.coerceIn(1, 60)
        val messages = ArrayList<ChatMessage>()
        runCatching {
            val selection = if (excludeSessionId.isNullOrBlank()) null else "session_id != ?"
            val args = if (excludeSessionId.isNullOrBlank()) null else arrayOf(excludeSessionId)
            database.readableDatabase.query(
                "messages",
                arrayOf("_id", "session_id", "role", "text", "created_at"),
                selection,
                args,
                null,
                null,
                "created_at DESC, _id DESC",
                safeLimit.toString()
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    messages += cursor.toMessage()
                }
            }
        }
        messages.reverse()
        return ChatTranscript.block(messages, maxChars)
    }

    fun insert(message: ChatMessage, callback: (ChatMessage) -> Unit = {}) {
        io.execute {
            val values = ContentValues().apply {
                put("session_id", message.sessionId)
                put("role", message.role.name)
                put("text", message.text)
                put("created_at", message.createdAt)
            }
            val id = runCatching {
                database.writableDatabase.insert("messages", null, values)
            }.getOrDefault(-1L)
            val saved = if (id > 0) message.copy(id = id) else message
            main.post { callback(saved) }
        }
    }

    fun delete(id: Long, callback: () -> Unit = {}) {
        io.execute {
            runCatching {
                database.writableDatabase.delete("messages", "_id = ?", arrayOf(id.toString()))
            }
            main.post { callback() }
        }
    }

    fun clear(callback: () -> Unit = {}) {
        io.execute {
            runCatching { database.writableDatabase.delete("messages", null, null) }
            main.post { callback() }
        }
    }

    fun count(callback: (Int) -> Unit) {
        io.execute {
            var count = 0
            runCatching {
                database.readableDatabase.rawQuery("SELECT COUNT(*) FROM messages", null).use {
                    if (it.moveToFirst()) count = it.getInt(0)
                }
            }
            main.post { callback(count) }
        }
    }

    fun close() {
        io.execute {
            runCatching { database.close() }
        }
        io.shutdown()
    }

    private fun android.database.Cursor.toMessage(): ChatMessage {
        val role = runCatching {
            ChatRole.valueOf(getString(getColumnIndexOrThrow("role")))
        }.getOrDefault(ChatRole.MODEL)
        return ChatMessage(
            id = getLong(getColumnIndexOrThrow("_id")),
            sessionId = getString(getColumnIndexOrThrow("session_id")),
            role = role,
            text = getString(getColumnIndexOrThrow("text")).orEmpty(),
            createdAt = getLong(getColumnIndexOrThrow("created_at"))
        )
    }
}
