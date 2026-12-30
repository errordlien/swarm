package app.swarm.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps chats the same on linked devices. The two compare a fingerprint of
 * each chat, swap the ones that differ, and join each pair of copies. Both
 * come to the same result whichever goes first, so there's no main copy.
 */
internal class ChatSync(
    private val state: MutableStateFlow<SwarmState>,
    private val store: ChatStore,
    /** Saves these chats, or deletes the files of those that are gone. */
    private val onChanged: suspend (Set<String>) -> Unit,
) {
    private val prints = ConcurrentHashMap<String, Pair<Conversation, String>>()

    /** Asks the device at the other end of [wire] to compare. [me] is this device. */
    suspend fun ask(me: String, wire: Wire) {
        wire.send(Ask.Compare(overview(me), state.value.settings.deleted))
        val told = when (val answer = wire.told()) {
            is Told.Differ -> answer
            is Told.No -> throw ChatException(answer.reason)
            else -> throw ChatException("That device gave an odd answer.")
        }
        bury(told.deleted)
        repeat(told.coming) { receive(me, wire) }
        told.want.forEach { send(me, it, wire) }
        wire.end()
        wire.told()
    }

    suspend fun serve(me: String, ask: Ask.Compare, wire: Wire) {
        bury(ask.deleted)
        val mine = overview(me)
        fun differs(id: String) = mine[id] != ask.chats[id] && mine[id] != BUSY && ask.chats[id] != BUSY
        val coming = mine.keys.filter(::differs)
        val want = ask.chats.keys.filter(::differs)
        wire.send(Told.Differ(want, coming.size, state.value.settings.deleted))
        coming.forEach { send(me, it, wire) }
        repeat(want.size) { receive(me, wire) }
        wire.send(Told.Ok)
    }

    /** A fingerprint of every chat. One with a reply still arriving waits its turn. */
    private fun overview(me: String): Map<String, String> {
        val chats = state.value.chats
        prints.keys.retainAll(chats.keys)
        return chats.mapValues { (id, chat) ->
            if (chat.busy) BUSY else prints[id]?.takeIf { it.first === chat }?.second
                ?: print(chat.shared(me)).also { prints[id] = chat to it }
        }
    }

    private suspend fun send(me: String, id: String, wire: Wire) {
        val bytes = state.value.chats[id]?.takeIf { !it.busy }?.let { json.encodeToString(it.shared(me)).encodeToByteArray() }
        // Nothing, if it's been deleted since, or is too big to send at all.
        wire.send(bytes?.takeIf { it.size <= Wire.MAX_FRAME } ?: ByteArray(0))
    }

    private suspend fun receive(me: String, wire: Wire) {
        val bytes = wire.read(Wire.MAX_FRAME)
        if (bytes.isEmpty()) return
        val theirs = json.decodeFromString<Conversation>(bytes.decodeToString())
        // The id becomes a file's name.
        if (!ID.matches(theirs.id) || theirs.busy) return
        var changed = false
        state.update { s ->
            changed = false
            val mine = s.chats[theirs.id]
            if (mine?.busy == true || theirs.changed <= (s.settings.deleted[theirs.id] ?: Long.MIN_VALUE)) return@update s
            val joined = (if (mine == null) theirs else join(mine.shared(me), theirs)).local(me)
            if (joined == mine) return@update s
            changed = true
            s.copy(chats = s.chats + (joined.id to joined))
        }
        if (changed) onChanged(setOf(theirs.id))
    }

    /** Deletes what was deleted elsewhere, except chats that have been added to since. */
    private suspend fun bury(deleted: Map<String, Long>) {
        var gone = emptySet<String>()
        var news = false
        state.update { s ->
            val all = s.settings.deleted + deleted.filter { (id, at) -> at > (s.settings.deleted[id] ?: Long.MIN_VALUE) }
            gone = s.chats.values.filter { !it.busy && it.changed <= (all[it.id] ?: Long.MIN_VALUE) }.map { it.id }.toSet()
            news = gone.isNotEmpty() || all != s.settings.deleted
            if (!news) s else s.copy(chats = s.chats - gone, openId = s.openId.takeIf { it !in gone }, settings = s.settings.copy(deleted = all))
        }
        if (news) onChanged(gone)
    }

    /** Attached files the chats mention that aren't on this device. */
    fun missingFiles(): Set<String> = files().filterTo(HashSet()) { !store.hasFile(it) }

    /** An attached file, if one of the chats uses it. */
    fun file(id: String): ByteArray? = if (id in files()) store.readFile(id) else null

    private fun files() = state.value.chats.values.asSequence().flatMap { it.messages }.flatMap { it.attachments }.map { it.id }.toSet()

    companion object {
        private const val BUSY = ""
        private val ID = Regex("[0-9A-Za-z-]{1,64}")
        private val json = Json { ignoreUnknownKeys = true }
        private val inOrder = compareBy<Message>({ it.createdAt }, { it.id })

        private fun print(chat: Conversation): String =
            MessageDigest.getInstance("SHA-256").digest(json.encodeToString(chat).encodeToByteArray()).take(16).joinToString("") { "%02x".format(it) }

        /** The chat as every device would write it: each model with its device's name, and messages in one order. */
        internal fun Conversation.shared(me: String): Conversation {
            fun ModelRef.named() = if (device == null) copy(device = me) else this
            return copy(changedAt = changed, model = model?.named(), messages = messages.map { it.copy(model = it.model?.named()) }.sortedWith(inOrder))
        }

        /** The other way round, for keeping on this device. */
        internal fun Conversation.local(me: String): Conversation {
            fun ModelRef.here() = if (device == me) copy(device = null) else this
            return copy(model = model?.here(), messages = messages.map { it.copy(model = it.model?.here()) })
        }

        /** Every message from both. The title, model and version shown come from whichever was changed last. */
        internal fun join(a: Conversation, b: Conversation): Conversation {
            if (a == b) return a
            val newest = if (a.changed != b.changed) maxOf(a, b, compareBy { it.changed }) else maxOf(a, b, compareBy { json.encodeToString(it) })
            val messages = (a.messages + b.messages).groupBy { it.id }.values
                // The same message only differs if something went wrong. Any choice will do, if both make it.
                .map { copies -> copies.distinct().let { if (it.size == 1) it[0] else it.maxBy { m -> json.encodeToString(m) } } }
            return newest.copy(messages = messages.sortedWith(inOrder), createdAt = minOf(a.createdAt, b.createdAt), updatedAt = maxOf(a.updatedAt, b.updatedAt))
        }
    }
}
