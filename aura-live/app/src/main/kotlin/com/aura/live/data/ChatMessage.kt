package com.aura.live.data

enum class ChatRole {
    USER,
    MODEL
}

data class ChatMessage(
    val id: Long = 0L,
    val sessionId: String,
    val role: ChatRole,
    val text: String,
    val createdAt: Long
)
