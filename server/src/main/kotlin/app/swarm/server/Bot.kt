package app.swarm.server

import app.swarm.core.Helper
import app.swarm.core.ProtonPass
import app.swarm.core.Attachment
import app.swarm.core.ChatException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** The assistants' side of Matrix: one account that everyone on the server has their own private chat with. */
class Bot(private val config: Config, val homeserver: Homeserver, private val scope: CoroutineScope, private val link: (String) -> String) : Mouth {
    private val folder = File(config.data, "people").apply { mkdirs() }
    private val people = ConcurrentHashMap<String, Resident>()
    /** Each person's events are dealt with in order, without holding up anyone else's. */
    private val lanes = ConcurrentHashMap<String, Channel<JsonObject>>()
    private val making = Mutex()
    private val crypt = Crypt(config, homeserver, Sealed(config.data, personKey(config.key, config.botId)).file("identity"))
    /** Rooms known to be encrypted. That's never undone. */
    private val encrypted: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val seen = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Unit>) = size > 5_000
    }

    /** Those that aren't locked. */
    val all: List<Assistant> get() = people.values.mapNotNull { it.open.value }
    /** Whether anyone's is locked, or hasn't read what's saved yet. */
    val someLocked: Boolean get() = people.values.any { it.open.value?.swarm?.state?.value?.loaded != true }

    /** Opens everyone who's been here before. Their tasks have to run whether they write or not. */
    fun load() {
        folder.listFiles().orEmpty().map { File(folder, it.name.substringBefore('.')) }.distinct().forEach(Resident::tidy)
        folder.listFiles { f -> Resident.isFolder(f.name) && File(f, "who").isFile }.orEmpty().forEach { dir ->
            val userId = File(dir, "who").readText()
            try {
                if (belongs(userId)) people[userId] = open(userId, dir)
            } catch (e: Exception) {
                log("Couldn't open what's saved for $userId, so their assistant is off. Is SWARM_KEY the same as before? ${e.message}")
            }
        }
        log("Loaded ${people.size} assistants. ${people.size - all.size} of them are locked.")
    }

    /** Someone with an account here, who isn't the assistant. */
    fun belongs(userId: String) = userId.startsWith("@") && userId.length <= 255 && userId.substringAfter(':', "") == config.serverName && userId.length > config.serverName.length + 2 && userId != config.botId && userId.none { it.isWhitespace() || it.isISOControl() }

    fun find(userId: String): Resident? = people[userId]

    @Synchronized
    fun get(userId: String): Resident {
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

    private fun open(userId: String, dir: File) = Resident(userId, dir, config) { place, sealed, moved -> Assistant(place, sealed, userId, config.zone, this, "${config.page}return", scope, moved, passwords = ProtonPass(File(config.data, "proton-pass")), helper = helper(userId, sealed), gateway = config.gateway) }

    /** Honeycomb next door runs code and searches for [userId], on this server's word that it's them. */
    private fun helper(userId: String, sealed: Sealed) = config.honeycomb?.let {
        // What their browser there keeps is encrypted with this. Honeycomb forgets it, and it's only saved here, with the rest that's theirs.
        val browser by lazy { sealed.file("browser").run { read() ?: Base64.getEncoder().encodeToString(randomBytes(32)).also(::write) } }
        Helper("${config.publicUrl.toString().trimEnd('/')}/_honeycomb/client/v1") { r ->
            r.header("Authorization", "Bearer ${config.adminToken}").header("X-Honeycomb-User", userId)
            if (r.build().url.encodedPath.endsWith("/browser")) r.header("X-Honeycomb-Key", browser)
        }
    }

    /** Opens someone's assistant with what their browser or recovery code has. */
    fun unlock(resident: Resident, id: String, secret: String): Boolean {
        if (!resident.unlock(id, secret)) return false
        log("${resident.userId} unlocked their assistant.")
        release(resident)
        return true
    }

    /** Keeps updates and restarts from locking anyone out. */
    val keeper = Keeper(config, { people.values }, ::release)

    /** Locks what's kept for people to their Matrix accounts, once one of their apps has brought its key. */
    suspend fun secure() = people.values.forEach { one ->
        val swarm = one.open.value?.swarm ?: return@forEach
        if (swarm.state.value.settings.hive?.userId != one.userId) return@forEach
        val secret = swarm.opening() ?: return@forEach
        val before = one.open.value
        // It waits until whatever is going on is done.
        try { one.secure(secret) } catch (_: ChatException) { } catch (_: LockedException) { } finally { if (one.open.value !== before && one.open.value != null) release(one) }
    }

    /** Changes someone's key, see [Resident.keepWithThem]. */
    suspend fun keepWithThem(resident: Resident, name: String, secret: String, code: String): String =
        try { resident.keepWithThem(name, secret, code) } finally { if (resident.open.value != null) release(resident) }

    private fun release(resident: Resident) = synchronized(held) { held.remove(resident.userId) }?.forEach(::queue)

    /** Keeps trying, as Synapse may start later than this does. Then carries on for as long as this runs. */
    suspend fun start(picture: ByteArray) {
        var wait = 2_000L
        while (true) {
            try {
                homeserver.register("Swarm", picture)
                log("Signed in to ${config.serverName} as ${config.botId}.")
                break
            } catch (e: IOException) {
                log("Not connected to Matrix yet: ${e.message}")
            }
            delay(wait)
            wait = minOf(wait * 2, 10_000)
        }
        making.withLock {
            signedIn = true
            wanting.forEach { a -> if (a.room == null) try { makeRoom(a) } catch (e: IOException) { log("Couldn't start a chat with ${a.userId}: ${e.message}") } }
            wanting.clear()
        }
        // Chats from before they were encrypted.
        scope.launch {
            people.values.forEach { a ->
                val room = a.room ?: return@forEach
                try {
                    val now = private(a, room)
                    // Honeycomb or one of their apps usually opens it before anyone notices.
                    if (a.open.value == null) scope.launch { delay(PATIENCE); if (a.open.value == null) try { say(now, text(RESTARTED + config.page), a.userId) } catch (e: IOException) { log("Couldn't tell ${a.userId} that they're needed: ${e.message}") } }
                } catch (e: IOException) { log("Couldn't get to the chat with ${a.userId}: ${e.message}") }
            }
        }
        crypt.run()
    }

    suspend fun close() = crypt.close()

    // Mouth

    override suspend fun send(room: String, body: String, html: String, quiet: Boolean): String? = mine(room).let { (to, person) -> say(to, text(body, html, quiet), person) }

    override suspend fun give(room: String, name: String, mime: String, bytes: ByteArray): String? {
        val (to, person) = mine(room)
        val (locked, about) = lockFile(bytes)
        // The server isn't told the name or kind either.
        val url = homeserver.upload(null, "application/octet-stream", locked)
        val message = buildJsonObject {
            put("msgtype", if (mime.startsWith("image/")) "m.image" else "m.file"); put("body", name); put("filename", name)
            put("file", JsonObject(about + ("url" to JsonPrimitive(url))))
            putJsonObject("info") { put("mimetype", mime); put("size", bytes.size) }
        }
        return say(to, message, person)
    }

    /** A [quiet] one is there to read, but Matrix apps don't make a sound for it. */
    private fun text(body: String, html: String = html(body), quiet: Boolean = false) = buildJsonObject { put("msgtype", if (quiet) "m.notice" else "m.text"); put("body", body); put("format", "org.matrix.custom.html"); put("formatted_body", html) }

    /** Says something in an encrypted room, that only [person] can open. Someone who gets into the chat can't. */
    private suspend fun say(room: String, content: JsonObject, person: String): String =
        homeserver.send(room, "m.room.encrypted") { crypt.lock(room, listOf(person), content) }

    private suspend fun isEncrypted(room: String) = room in encrypted || homeserver.isEncrypted(room).also { if (it) encrypted += room }

    /** Says something that isn't private, whether [room] is encrypted or not. */
    private suspend fun tell(room: String, words: String) {
        if (isEncrypted(room)) homeserver.send(room, "m.room.encrypted") { crypt.lock(room, homeserver.members(room) - config.botId, text(words)) }
        else homeserver.send(room, "m.room.message") { text(words) }
    }

    /** Nothing private goes to a chat that isn't encrypted. Gives the room to use, which is another one if [room] can't be, and whose it is. */
    private suspend fun mine(room: String): Pair<String, String> {
        val owner = people.values.firstOrNull { it.room == room } ?: throw IOException("That chat is over.")
        return (if (room in encrypted) room else private(owner, room)) to owner.userId
    }

    private suspend fun private(resident: Resident, room: String): String = making.withLock {
        resident.room?.takeIf { it != room }?.let { if (isEncrypted(it)) return@withLock it }
        if (isEncrypted(room)) return@withLock room
        if (homeserver.encrypt(room)) {
            encrypted += room
            say(room, text(LOCKED), resident.userId)
            return@withLock room
        }
        makeRoom(resident)
        try { tell(room, MOVED); homeserver.leave(room) } catch (e: IOException) { log("Couldn't leave an old chat: ${e.message}") }
        resident.room!!
    }

    override suspend fun typing(room: String, on: Boolean) = homeserver.typing(room, on)
    override fun link(userId: String): String = this.link.invoke(userId)

    // Rooms

    private var signedIn = false
    /** Who opened their page before the assistant could start chats. */
    private val wanting = mutableListOf<Resident>()

    /** Makes sure there's a chat to write to [resident] in. Soon, if Synapse isn't there yet. */
    suspend fun ensureRoom(resident: Resident) = making.withLock {
        if (resident.room == null) { if (signedIn) makeRoom(resident) else wanting += resident }
    }

    private suspend fun makeRoom(resident: Resident) {
        val room = homeserver.createRoom(resident.userId)
        encrypted += room
        resident.settle(room, HELLO)
    }

    // What Synapse sends

    /** Takes a batch of events. Synapse sends a batch again until it's been taken, so some come twice. */
    fun take(events: List<JsonObject>) {
        events.forEach { event ->
            val id = event.text("event_id") ?: return@forEach
            synchronized(seen) { if (seen.put(id, Unit) != null) return@forEach }
            val sender = event.text("sender") ?: return@forEach
            if (sender != config.botId) queue(event)
        }
    }

    private fun queue(event: JsonObject) {
        val sender = event.text("sender")!!
        lanes.computeIfAbsent(if (belongs(sender)) sender else "") {
            Channel<JsonObject>(1_000).also { lane ->
                scope.launch { for (next in lane) try { handle(next) } catch (e: IOException) { log("A Matrix event wasn't handled: ${e.message}") } catch (e: IllegalStateException) { log("A Matrix event wasn't handled: ${e.message}") } }
            }
        }.trySend(event)
    }

    /** What people wrote while their assistant was locked. Only here in memory, and still encrypted. */
    private val held = HashMap<String, MutableList<JsonObject>>()
    private val told = ConcurrentHashMap<String, Long>()

    /** Their assistant, or null after asking them to unlock it. What they wrote is answered when they have. */
    private suspend fun awake(resident: Resident, room: String, event: JsonObject): Assistant? {
        val full = synchronized(held) {
            resident.open.value?.let { return it }
            val waiting = held.getOrPut(resident.userId) { mutableListOf() }
            (waiting.size >= MAX_HELD).also { if (!it) waiting += event }
        }
        val now = System.currentTimeMillis()
        if (!resident.changing && now - (told[resident.userId] ?: 0) > 60_000) {
            told[resident.userId] = now
            say(room, text((if (full) FULL else WAITS) + link(resident.userId)), resident.userId)
        }
        return null
    }

    private suspend fun handle(event: JsonObject) {
        val room = event.text("room_id") ?: return
        val sender = event.text("sender")!!
        val content = event.child("content") ?: return
        val owner = people.values.firstOrNull { it.room == room }
        when (event.text("type")) {
            "m.room.member" -> {
                val who = event.text("state_key")
                val now = content.text("membership")
                when {
                    who == config.botId && now == "invite" -> invited(room, sender, event)
                    who == config.botId && now in GONE -> owner?.gone(room)
                    owner == null -> Unit
                    who == owner.userId && now == "join" -> joined(owner, room)
                    who == owner.userId && now in GONE -> { owner.gone(room); homeserver.leave(room) }
                    who != owner.userId && now in setOf("invite", "join") -> { tell(room, CROWD); owner.gone(room); homeserver.leave(room) }
                }
            }
            "m.room.encryption" -> encrypted += room
            "m.room.encrypted" -> if (owner != null && sender == owner.userId) {
                val assistant = awake(owner, room, event) ?: return
                val clear = crypt.unlock(room, event)
                if (clear == null) assistant.puzzled()
                // Who it's an answer to is told outside the encryption.
                else if (clear.text("type") == "m.room.message") clear.child("content")?.let { message(assistant, room, event.text("event_id")!!, JsonObject(content.filterKeys { k -> k == "m.relates_to" } + it)) }
            }
            "m.reaction" -> if (owner != null && sender == owner.userId) content.child("m.relates_to")?.let { r -> r.text("event_id")?.let { owner.open.value?.react(it, r.text("key").orEmpty()) } }
            "m.room.message" -> if (owner != null && sender == owner.userId) awake(owner, room, event)?.let { message(it, room, event.text("event_id")!!, content) }
        }
    }

    private suspend fun joined(resident: Resident, room: String) {
        val assistant = resident.open.value ?: return
        // Someone who only changes their name joins again too.
        val hello = assistant.person.value.greeting ?: return
        crypt.meet(assistant.person.value.userId)
        assistant.change { it.copy(greeting = null) }
        say(room, text(hello), assistant.person.value.userId)
    }

    private val puzzles = ConcurrentHashMap<String, Long>()

    private suspend fun Assistant.puzzled() {
        val now = System.currentTimeMillis()
        val before = puzzles.put(person.value.userId, now) ?: 0
        if (now - before > 60_000) say(PUZZLED)
    }

    private fun Resident.gone(room: String) {
        if (this.room == room) this.room = null
        // An account that's closed leaves all its rooms, and mustn't keep the page.
        ended(userId)
    }

    /** Called when someone leaves, to sign them out of the page. */
    @Volatile var ended: (String) -> Unit = {}

    private suspend fun invited(room: String, sender: String, event: JsonObject) {
        if (!belongs(sender)) return homeserver.leave(room)
        val resident = get(sender)
        homeserver.join(room)
        if (homeserver.members(room) != setOf(sender, config.botId)) {
            tell(room, CROWD)
            return homeserver.leave(room)
        }
        crypt.meet(sender)
        making.withLock {
            val old = resident.room
            if (isEncrypted(room) || homeserver.encrypt(room)) {
                encrypted += room
                resident.settle(room)
                say(room, text(if (resident.open.value == null) RESTARTED + config.page else HELLO), sender)
            } else {
                // Only who started a chat may turn on its encryption. One the assistant starts has it.
                if (old == null || !isEncrypted(old)) makeRoom(resident)
                tell(room, MOVED)
                homeserver.leave(room)
            }
            if (old != null && old != resident.room) try { homeserver.leave(old) } catch (_: IOException) { }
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
                    val bytes = fetch(content) ?: throw ChatException("\"$name\" is over 20 MB.")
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

    private suspend fun fetch(content: JsonObject): ByteArray? {
        val about = content.child("file")
        val bytes = homeserver.download((about ?: content).text("url") ?: throw IOException("There's no file in that."), MAX_FILE) ?: return null
        return if (about == null) bytes else unlockFile(bytes, about)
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
        const val PRIVACY = "This chat is end-to-end encrypted, so the Matrix server only keeps scrambled messages. I have to open them to answer, so whoever runs this server could still get at them, and the AI service you pick sees what I send it."
        const val HELLO = "Hi, I'm Swarm, your own assistant on this server. Ask me things, or have me do something later or every day, and I'll message you here.\n\nSay **settings** for a link to your page, where you pick the AI model I use and connect other services. $PRIVACY"
        const val LOCKED = "I've turned on encryption in this chat. What's above stays as it was. $PRIVACY"
        const val MOVED = "I can't turn on encryption in this chat, so please write to me in our own encrypted one instead. If you don't see it, look in your invitations."
        const val MAX_HELD = 50
        /** How long someone's apps get to open it, before they're told. */
        val PATIENCE = System.getenv("SWARM_PATIENCE")?.toLongOrNull() ?: 300_000L
        const val RESTARTED = "I've restarted and am still locked, because what I keep for you only opens with something of yours. Open Swarm on your phone or PC and I'm back: it unlocks me by itself. Your tasks and my answers wait until then. You can also do it on my page.\n\n"
        const val WAITS = "I'm locked until something of yours opens what I keep for you. Open Swarm on your phone or PC and I'll answer what you wrote. Or unlock me here. The link works once, for ten minutes:\n\n"
        const val FULL = "I'm still locked and can't hold on to any more messages, so please send that again later. Open Swarm on your phone or PC to unlock me, or do it here:\n\n"
        const val PUZZLED = "I couldn't open your message, which happens when I was restarting as you sent it. Please send it again. If it keeps happening, start a new chat with me."
        const val CROWD = "I only work in a chat between the two of us, so I'm leaving this one. Start a direct chat with me instead."
    }
}
