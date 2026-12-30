package app.swarm.server

import app.swarm.core.Attachment
import app.swarm.core.ChatException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** The assistants' side of Matrix: one account that everyone on the server has their own private chat with. */
class Bot(private val config: Config, private val homeserver: Homeserver, private val scope: CoroutineScope, private val link: (String) -> String) : Mouth {
    private val folder = File(config.data, "people").apply { mkdirs() }
    private val people = ConcurrentHashMap<String, Assistant>()
    /** Each person's events are dealt with in order, without holding up anyone else's. */
    private val lanes = ConcurrentHashMap<String, Channel<JsonObject>>()
    private val making = Mutex()
    private val seen = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > 5_000
    }

    val all: Collection<Assistant> get() = people.values

    /** Opens everyone who's been here before. Their tasks have to run whether they write or not. */
    fun load() {
        folder.listFiles { f -> File(f, "who").isFile }.orEmpty().forEach { dir ->
            val userId = File(dir, "who").readText()
            try {
                if (belongs(userId)) people[userId] = open(userId, dir)
            } catch (e: Exception) {
                log("Couldn't open what's saved for $userId, so their assistant is off. Is SWARM_KEY the same as before? ${e.message}")
            }
        }
        log("Loaded ${people.size} assistants.")
    }

    /** Someone with an account here, who isn't the assistant. */
    fun belongs(userId: String) = userId.startsWith("@") && userId.length <= 255 && userId.substringAfter(':', "") == config.serverName && userId.length > config.serverName.length + 2 && userId != config.botId && userId.none { it.isWhitespace() || it.isISOControl() }

    fun find(userId: String): Assistant? = people[userId]

    @Synchronized
    fun get(userId: String): Assistant {
        require(belongs(userId))
        people[userId]?.let { return it }
        val dir = File(folder, sha256(userId))
        // It was there at the start, and couldn't be opened. Starting afresh would write over it.
        check(!File(dir, "who").exists()) { "What's saved for this person couldn't be opened. The server's log says more." }
        dir.mkdirs()
        val new = open(userId, dir)
        File(dir, "who").writeText(userId)
        people[userId] = new
        return new
    }

    private fun open(userId: String, dir: File) = Assistant(dir, Sealed(dir, config.key, userId), userId, config.zone, this, "${config.page}return", scope)

    /** Keeps trying, as Synapse may start later than this does. */
    suspend fun start(picture: ByteArray) {
        var wait = 2_000L
        while (true) {
            try {
                homeserver.register("Swarm", picture)
                log("Signed in to ${config.serverName} as ${config.botId}.")
                return
            } catch (e: IOException) {
                log("Not connected to Matrix yet: ${e.message}")
            }
            delay(wait)
            wait = minOf(wait * 2, 60_000)
        }
    }

    // Mouth

    override suspend fun send(room: String, body: String, html: String): String? = homeserver.send(room, body, html)
    override suspend fun give(room: String, name: String, mime: String, bytes: ByteArray): String? = homeserver.give(room, name, mime, bytes)
    override suspend fun typing(room: String, on: Boolean) = homeserver.typing(room, on)
    override fun link(userId: String): String = this.link.invoke(userId)

    // Rooms

    /** Makes sure there's a chat to write to [assistant]'s person in. */
    suspend fun ensureRoom(assistant: Assistant) = making.withLock { if (assistant.person.value.room == null) makeRoom(assistant, HELLO) }

    private suspend fun makeRoom(assistant: Assistant, hello: String) {
        val user = assistant.person.value.userId
        val room = homeserver.createRoom(user)
        assistant.change { it.copy(room = room, roomMadeAt = System.currentTimeMillis()) }
        homeserver.send(room, hello, html(hello))
    }

    /** They chat somewhere the assistant can't read. */
    private suspend fun moveOut(assistant: Assistant, room: String): Unit = making.withLock {
        val person = assistant.person.value
        val current = person.room
        when {
            // Every chat on this server is encrypted from the start, so another one won't help.
            current == room && System.currentTimeMillis() - person.roomMadeAt < 600_000 -> { homeserver.send(room, SHUT, html(SHUT)); Unit }
            current == null || current == room -> { assistant.change { it.copy(room = null) }; makeRoom(assistant, MOVED); homeserver.leave(room) }
            else -> { homeserver.send(current, MOVED, html(MOVED)); homeserver.leave(room) }
        }
    }

    // What Synapse sends

    /** Takes a batch of events. Synapse sends a batch again until it's been taken, so some come twice. */
    fun take(events: List<JsonObject>) {
        events.forEach { event ->
            val id = event.text("event_id") ?: return@forEach
            synchronized(seen) { if (seen.put(id, Unit) != null) return@forEach }
            val sender = event.text("sender") ?: return@forEach
            if (sender == config.botId) return@forEach
            lanes.computeIfAbsent(if (belongs(sender)) sender else "") {
                Channel<JsonObject>(1_000).also { lane ->
                    scope.launch { for (next in lane) try { handle(next) } catch (e: IOException) { log("A Matrix event wasn't handled: ${e.message}") } catch (e: IllegalStateException) { log("A Matrix event wasn't handled: ${e.message}") } }
                }
            }.trySend(event)
        }
    }

    private suspend fun handle(event: JsonObject) {
        val room = event.text("room_id") ?: return
        val sender = event.text("sender")!!
        val content = event.child("content") ?: return
        val owner = people.values.firstOrNull { it.person.value.room == room }
        when (event.text("type")) {
            "m.room.member" -> {
                val who = event.text("state_key")
                val now = content.text("membership")
                when {
                    who == config.botId && now == "invite" -> invited(room, sender, event)
                    who == config.botId && now in GONE -> owner?.gone(room)
                    owner == null -> Unit
                    who == owner.person.value.userId && now in GONE -> { owner.gone(room); homeserver.leave(room) }
                    who != owner.person.value.userId && now in setOf("invite", "join") -> { homeserver.send(room, CROWD, html(CROWD)); owner.gone(room); homeserver.leave(room) }
                }
            }
            "m.room.encrypted", "m.room.encryption" -> if (owner != null && sender == owner.person.value.userId) moveOut(owner, room)
            "m.reaction" -> if (owner != null && sender == owner.person.value.userId) content.child("m.relates_to")?.let { r -> r.text("event_id")?.let { owner.react(it, r.text("key").orEmpty()) } }
            "m.room.message" -> if (owner != null && sender == owner.person.value.userId) message(owner, room, event.text("event_id")!!, content)
        }
    }

    private fun Assistant.gone(room: String) {
        change { if (it.room == room) it.copy(room = null) else it }
        // An account that's closed leaves all its rooms, and mustn't keep the page.
        ended(person.value.userId)
    }

    /** Called when someone leaves, to sign them out of the page. */
    @Volatile var ended: (String) -> Unit = {}

    private suspend fun invited(room: String, sender: String, event: JsonObject) {
        if (!belongs(sender)) return homeserver.leave(room)
        val assistant = get(sender)
        val shut = event.child("unsigned")?.list("invite_room_state").orEmpty().any { (it as? JsonObject)?.text("type") == "m.room.encryption" }
        if (shut) return moveOut(assistant, room)
        homeserver.join(room)
        if (homeserver.members(room) != setOf(sender, config.botId)) {
            homeserver.send(room, CROWD, html(CROWD))
            return homeserver.leave(room)
        }
        if (homeserver.isEncrypted(room)) return moveOut(assistant, room)
        making.withLock {
            val old = assistant.person.value.room
            assistant.change { it.copy(room = room, roomMadeAt = System.currentTimeMillis()) }
            if (old != null && old != room) try { homeserver.leave(old) } catch (_: IOException) { }
            homeserver.send(room, HELLO, html(HELLO))
        }
    }

    private suspend fun message(assistant: Assistant, room: String, id: String, content: JsonObject) {
        val relates = content.child("m.relates_to")
        // A corrected message. The first one has been answered, or is about to be.
        if (relates?.text("rel_type") == "m.replace") return
        try { homeserver.read(room, id) } catch (_: IOException) { }
        val replyTo = relates?.child("m.in_reply_to")?.text("event_id")
        val body = content.text("body").orEmpty()
        when (content.text("msgtype")) {
            "m.text", "m.emote" -> assistant.hear(id, if (replyTo != null) withoutQuote(body) else body, replyTo = replyTo)
            "m.image", "m.file" -> {
                val name = content.text("filename") ?: body.ifEmpty { "file" }
                val file = try {
                    val bytes = homeserver.download(content.text("url") ?: return, MAX_FILE) ?: throw ChatException("\"$name\" is over 20 MB.")
                    attach(assistant, name, content.child("info")?.text("mimetype"), bytes)
                } catch (e: IOException) {
                    assistant.say(if (e is ChatException) e.message!! else "I couldn't get \"${Assistant.plain(name)}\". Try sending it again.")
                    return
                }
                assistant.hear(id, if (content.text("filename") != null && body != name) body else "", listOf(file), replyTo)
            }
            "m.audio", "m.video", "m.location" -> assistant.say("I can't use that kind of message yet. Text, pictures, PDFs, Word, Excel, PowerPoint and text files work.")
        }
    }

    private suspend fun attach(assistant: Assistant, name: String, mime: String?, bytes: ByteArray): Attachment = assistant.swarm.attach(name.take(200), mime, bytes)

    /** Older apps put what's being replied to at the top. */
    private fun withoutQuote(body: String): String {
        val lines = body.lines()
        return if (lines.first().startsWith("> ")) lines.dropWhile { it.startsWith(">") }.joinToString("\n").trim() else body
    }

    private companion object {
        val GONE = setOf("leave", "ban")
        const val MAX_FILE = 20L * 1024 * 1024
        const val HELLO = "Hi, I'm Swarm, your own assistant on this server. Ask me things, or have me do something later or every day, and I'll message you here.\n\nSay **settings** for a link to your page, where you pick the AI model I use and connect other services. This chat isn't end-to-end encrypted: whoever runs this server could read it."
        const val MOVED = "I can't read encrypted chats, so please write to me here instead. This chat isn't end-to-end encrypted: whoever runs this server could read it."
        const val SHUT = "This chat is encrypted, and I can't read those. This server seems to encrypt every new chat, so for now I can only be used on my page or in the Swarm app."
        const val CROWD = "I only work in a chat between the two of us, so I'm leaving this one. Start a direct chat with me instead."
    }
}
