package app.swarm.core

import kotlinx.serialization.Serializable
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** A place that serves models over the OpenAI-compatible API, in the cloud or at home. */
@Serializable
data class Provider(
    val id: String = newId(),
    val name: String,
    /** Up to and including the version, like `http://localhost:11434/v1`. */
    val baseUrl: String,
)

@Serializable
data class ModelRef(val providerId: String, val model: String)

@Serializable
enum class Role { USER, ASSISTANT }

@Serializable
enum class MessageState {
    DONE,
    /** Still arriving. If the app closes meanwhile, it loads as [STOPPED]. */
    STREAMING,
    /** Ended early, by the person or by a limit. */
    STOPPED,
    FAILED,
}

@Serializable
enum class AttachmentKind { IMAGE, TEXT }

/** A file sent with a message. The bytes live in [ChatStore] under [id], their SHA-256. */
@Serializable
data class Attachment(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val kind: AttachmentKind,
)

/**
 * One message in a chat's tree. Editing or retrying never changes a message, it
 * adds a sibling with the same [parentId]. That keeps every version, and lets
 * two devices' copies be joined by taking all the messages from both.
 */
@Serializable
data class Message(
    val id: String = newId(),
    val parentId: String?,
    val role: Role,
    val text: String,
    val reasoning: String = "",
    val attachments: List<Attachment> = emptyList(),
    /** What wrote it, for replies. */
    val model: ModelRef? = null,
    val createdAt: Long,
    val state: MessageState = MessageState.DONE,
    /** Why it failed or stopped, in words for the person. */
    val notice: String? = null,
)

@Serializable
data class Conversation(
    val id: String = newId(),
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<Message> = emptyList(),
    /** The last message of the version being shown. */
    val leafId: String? = null,
    val model: ModelRef? = null,
) {
    /** The version being shown, first message to last. */
    fun path(leaf: String? = leafId): List<Message> {
        val byId = messages.associateBy { it.id }
        val out = ArrayDeque<Message>()
        val seen = HashSet<String>()
        var at = leaf?.let(byId::get)
        while (at != null && seen.add(at.id)) {
            out.addFirst(at)
            at = at.parentId?.let(byId::get)
        }
        return out
    }

    /** Every version of [message], itself included, oldest first. */
    fun versions(message: Message): List<Message> =
        messages.filter { it.parentId == message.parentId && it.role == message.role }.sortedBy { it.createdAt }

    /** Shows the version of the chat that goes through [messageId], at its newest end. */
    fun showing(messageId: String): Conversation {
        val children = messages.groupBy { it.parentId }
        val seen = hashSetOf(messageId)
        var at = messageId
        while (true) {
            val next = children[at]?.maxByOrNull { it.createdAt } ?: break
            if (!seen.add(next.id)) break
            at = next.id
        }
        return copy(leafId = at)
    }

    fun replace(message: Message): Conversation =
        copy(messages = messages.map { if (it.id == message.id) message else it })
}

@Serializable
data class Settings(
    val providers: List<Provider> = emptyList(),
    /** What new chats start with. */
    val model: ModelRef? = null,
    /** Sent ahead of every chat, like "Answer in Australian English". */
    val instructions: String = "",
    /** Models each provider listed last time, so the picker works offline. */
    val models: Map<String, List<String>> = emptyMap(),
)
