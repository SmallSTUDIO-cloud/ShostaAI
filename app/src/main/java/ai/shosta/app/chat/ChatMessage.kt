package ai.shosta.app.chat

enum class Role { USER, ASSISTANT, INFO, ERROR }

data class ChatMessage(
    val id: Long,
    val role: Role,
    val text: String,
    val streaming: Boolean = false,
    val statsLine: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
)