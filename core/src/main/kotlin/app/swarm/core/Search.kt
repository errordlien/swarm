package app.swarm.core

data class SearchHit(val chat: Conversation, val messageId: String?, val snippet: String?)

/** Chats where the title, or one message, has every word. Newest first. */
fun searchChats(chats: List<Conversation>, query: String): List<SearchHit> {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return emptyList()
    fun matches(text: String) = words.all { text.contains(it, ignoreCase = true) }
    return chats.sortedByDescending { it.updatedAt }.mapNotNull { chat ->
        // Other versions of the chat count too; opening the hit switches to it.
        val message = chat.messages.lastOrNull { matches(it.fullText) }
        when {
            matches(chat.title) -> SearchHit(chat, null, null)
            message != null -> SearchHit(chat, message.id, snippet(message.fullText, words.first()))
            else -> null
        }
    }
}

private fun snippet(text: String, word: String): String {
    val flat = text.replace(Regex("\\s+"), " ")
    val at = flat.indexOf(word, ignoreCase = true).coerceAtLeast(0)
    val from = (at - 30).coerceAtLeast(0)
    val to = (at + 90).coerceAtMost(flat.length)
    return (if (from > 0) "…" else "") + flat.substring(from, to).trim() + (if (to < flat.length) "…" else "")
}
