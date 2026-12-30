package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.util.concurrent.TimeUnit
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Whether chats can be, and are, kept on the person's server. */
enum class ServerChatsState {
    UNKNOWN,
    /** Their server has no Honeycomb with room for them. */
    UNAVAILABLE,
    OFF,
    ON,
}

data class ServerChatsStatus(val state: ServerChatsState = ServerChatsState.UNKNOWN, val problem: String? = null, val used: Long = 0, val limit: Long = 0)

/** Encrypts what goes to the server, and names it so the names say nothing. */
internal class ChatVault(key: SettingsKey, private val user: String) {
    private fun mac(key: ByteArray, text: String) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(text.encodeToByteArray()) }

    // A key of its own for each use.
    private val seal = SecretKeySpec(mac(key.bytes, "net.hive.store seal"), "AES")
    private val names = mac(key.bytes, "net.hive.store names")

    /** [kind] is a letter, readable by the server. The rest is only the same for the same [id] and key. */
    fun name(kind: Char, id: String): String = "$kind-" + mac(names, "$kind $id").take(20).joinToString("") { "%02x".format(it) }

    private fun cipher(mode: Int, nonce: ByteArray, name: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, seal, GCMParameterSpec(128, nonce))
        // So the server can't pass one off as another.
        updateAAD("net.hive.store\n$user\nswarm\n$name".encodeToByteArray())
    }

    fun close(name: String, plain: ByteArray, squeeze: Boolean): ByteArray {
        val body = if (!squeeze) byteArrayOf(0) + plain else ByteArrayOutputStream().also { out -> out.write(1); DeflaterOutputStream(out).use { it.write(plain) } }.toByteArray()
        val nonce = randomBytes(12)
        return byteArrayOf(FORMAT) + nonce + cipher(Cipher.ENCRYPT_MODE, nonce, name).doFinal(body)
    }

    /** Null if another key or name closed it, or it's damaged. */
    fun open(name: String, sealed: ByteArray): ByteArray? {
        if (sealed.isNotEmpty() && sealed[0] > FORMAT) throw NewerException()
        if (sealed.size < 30 || sealed[0] != FORMAT) return null
        val body = try { cipher(Cipher.DECRYPT_MODE, sealed.copyOfRange(1, 13), name).doFinal(sealed, 13, sealed.size - 13) } catch (_: GeneralSecurityException) { return null }
        return if (body[0] == 0.toByte()) body.copyOfRange(1, body.size) else InflaterInputStream(ByteArrayInputStream(body, 1, body.size - 1)).use { it.readBytes() }
    }

    class NewerException : ChatException("Your chats were saved by a newer Swarm. Update this one to sync them.")

    private companion object { const val FORMAT: Byte = 1 }
}

/** What this device last knew about what's stored. Losing it only means comparing everything again. */
@Serializable
internal data class VaultMemory(
    /** Whose, and with which key. */
    val of: String = "",
    val items: Map<String, Item> = emptyMap(),
    /** Things nothing uses, and since when. */
    val unused: Map<String, Long> = emptyMap(),
) {
    /** The version last seen, and a fingerprint of what's in it, or null if it wouldn't open. */
    @Serializable
    data class Item(val tag: String, val print: String?)
}

/**
 * Keeps chats, projects and memory in the person's own Honeycomb as well as on
 * their devices. Everything is encrypted here first with their settings key.
 * Copies are joined just as between linked devices, so it doesn't matter who
 * goes first or how long a device was away.
 */
internal class ServerChats(
    private val mutable: MutableStateFlow<SwarmState>,
    private val sync: ChatSync,
    private val store: ChatStore,
    private val scope: CoroutineScope,
    http: OkHttpClient,
    private val now: () -> Long,
    /** The signed-in account and its key, once both are here. */
    private val session: () -> Pair<MatrixAccount, SettingsKey>?,
    /** This device's name on models that run here. */
    private val me: suspend () -> String,
    /** Saves these chats and the settings after a change from the server. */
    private val changed: suspend (Set<String>) -> Unit,
    private val second: Long,
) {
    private val http = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(75, TimeUnit.SECONDS).writeTimeout(75, TimeUnit.SECONDS).build()
    private val visible = MutableStateFlow(true)
    private val pokes = Channel<Unit>(Channel.CONFLATED)
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private val turn = Mutex()

    @Serializable
    private data class Stored(val tag: String, val size: Long)

    @Serializable
    private data class Shelf(val at: String, val items: Map<String, Stored> = emptyMap(), val used: Long = 0, val limit: Long = 0)

    /** Projects, notes and deletions, which every device needs whole. */
    @Serializable
    private data class Rest(val projects: List<Project> = emptyList(), val notes: List<Note> = emptyList(), val deleted: Map<String, List<String>> = emptyMap())

    private class Answer(val status: Int, val bytes: ByteArray, val tag: String?) {
        val body by lazy { parse(bytes.decodeToString()) as? JsonObject }
    }

    /** Too much for the server or its proxy. The rest can still go. */
    private class TooBig : ChatException("A chat or file is too big for your server, or for the proxy in front of it. Everything else is synced.")

    private class Lost : ChatException("Another device changed it first.")

    private fun tell(change: (ServerChatsStatus) -> ServerChatsStatus) = mutable.update { it.copy(serverChats = change(it.serverChats)) }

    fun poke() { pokes.trySend(Unit) }

    fun showing(on: Boolean) {
        visible.value = on
        if (on) nudge()
    }

    fun nudge() { nudges.trySend(Unit) }

    /** Runs for as long as Swarm does. */
    fun start() = scope.launch {
        mutable.map { s -> Triple(s.settings.hive?.userId, s.settings.hive?.chats, s.sync.lock == SettingsLock.OPEN) }
            .distinctUntilChanged()
            .collectLatest { (user, on, open) ->
                tell { ServerChatsStatus() }
                if (user != null && open) keepUp(on)
            }
    }

    private suspend fun keepUp(on: Boolean?) {
        var pause = 5 * second
        while (true) {
            visible.first { it }
            try {
                val (account, key) = session() ?: return
                val place = Place(account, key)
                if (!place.exists()) {
                    tell { ServerChatsStatus(ServerChatsState.UNAVAILABLE) }
                    // They may be updating it right now.
                    withTimeoutOrNull(3600 * second) { nudges.receive() }
                    continue
                }
                if (on != true) {
                    tell { ServerChatsStatus(ServerChatsState.OFF) }
                    // A fresh install has nothing of anyone else's to give away, and everything to get back.
                    if (on == null && mutable.value.chats.isEmpty() && place.list().items.isNotEmpty()) {
                        turnOn(true)
                        changed(emptySet())
                    }
                    return
                }
                tell { it.copy(state = ServerChatsState.ON) }
                coroutineScope {
                    launch {
                        for (poke in pokes) {
                            // A reply just finished, or someone's renaming things.
                            delay(second)
                            pokes.tryReceive()
                            round(place, place.list())
                        }
                    }
                    var shelf = place.list()
                    round(place, shelf)
                    pause = 5 * second
                    while (true) {
                        // Out of sight, only what's written here still goes up.
                        visible.first { it }
                        val next = place.list(shelf.at, 30)
                        if (next.at != shelf.at) round(place, next)
                        shelf = next
                        // In case a server answers at once every time.
                        delay(second)
                    }
                }
            } catch (e: Exception) {
                if (stopped(e)) throw e
                tell { it.copy(problem = (e as? ChatException)?.message ?: "Chats couldn't sync: ${e.message}") }
                withTimeoutOrNull(pause) { nudges.receive() }
                pause = (pause * 2).coerceAtMost(300 * second)
            }
        }
    }

    fun turnOn(on: Boolean) = mutable.update { s -> s.copy(settings = s.settings.copy(hive = s.settings.hive?.copy(chats = on))) }

    /** One account's part of its Honeycomb. */
    private inner class Place(private val account: MatrixAccount, key: SettingsKey) {
        val vault = ChatVault(key, account.userId)
        val keyId = key.id
        val of = "${account.userId} $keyId"
        private val base = "${account.url.trimEnd('/')}/_honeycomb/client/v1"

        private suspend fun ask(path: String, change: Request.Builder.() -> Unit = {}): Answer {
            val request = Request.Builder().url("$base/$path".toHttpUrl()).header("Authorization", "Bearer ${account.token}").apply(change).build()
            return http.fetch(request, "Your server") { Answer(it.code, it.body.bytes(), it.header("ETag")?.removePrefix("W/")?.trim('"')) }
        }

        private fun refuse(answer: Answer): Nothing = throw ChatException(
            when (answer.status) {
                507 -> answer.body?.text("error")?.let { "Couldn't save your chats: $it." } ?: "Your server is full."
                else -> "Your server couldn't store or fetch chats. ${answer.body?.text("error") ?: "(Error ${answer.status}.)"}"
            },
        )

        suspend fun exists(): Boolean {
            val answer = ask("info")
            if (answer.body?.text("name") != "honeycomb") return if (answer.status >= 500) refuse(answer) else false
            return (answer.body?.text("store")?.toIntOrNull() ?: 0) >= 1
        }

        suspend fun list(after: String? = null, wait: Int = 0): Shelf {
            val answer = ask("store/swarm" + if (after != null) "?after=$after&wait=$wait" else "")
            if (answer.status != 200) refuse(answer)
            return runCatching { json.decodeFromString<Shelf>(answer.bytes.decodeToString()) }.getOrElse { throw ChatException("Your server gave an odd answer.") }
        }

        /** What's in it, null inside if it won't open, or null if it's gone. */
        suspend fun get(name: String): Pair<String, ByteArray?>? {
            val answer = ask("store/swarm/$name")
            if (answer.status == 404 && answer.body?.text("errcode") == "M_NOT_FOUND") return null
            if (answer.status != 200) refuse(answer)
            val tag = answer.tag ?: throw ChatException("The proxy in front of your server removes ETag headers, which syncing chats needs.")
            return tag to vault.open(name, answer.bytes)
        }

        suspend fun put(name: String, was: String?, plain: ByteArray, squeeze: Boolean = true): String {
            val sealed = withContext(Dispatchers.Default) { vault.close(name, plain, squeeze) }
            val answer = ask("store/swarm/$name") {
                if (was != null) header("If-Match", "\"$was\"") else header("If-None-Match", "*")
                put(sealed.toRequestBody("application/octet-stream".toMediaType()))
            }
            if (answer.status == 412) throw Lost()
            if (answer.status == 413) throw TooBig()
            return answer.body?.text("tag")?.takeIf { answer.status == 200 } ?: refuse(answer)
        }

        suspend fun delete(name: String, was: String) {
            val answer = ask("store/swarm/$name") { header("If-Match", "\"$was\""); delete() }
            if (answer.status == 412) throw Lost()
            if (answer.status != 200 && answer.status != 404) refuse(answer)
        }
    }

    /** Makes both sides the same, starting from what [shelf] says is there. */
    private suspend fun round(place: Place, shelf: Shelf) = turn.withLock {
        var now = shelf
        repeat(TRIES) {
            // With an old key, everything saved with the new one would look like rubbish.
            if (session()?.second?.id != place.keyId) throw ChatException("Your settings key changed. Trying again with the new one.")
            try {
                val tooBig = exchange(place, now)
                tell { it.copy(problem = tooBig?.message, used = now.used, limit = now.limit) }
                return@withLock
            } catch (_: Lost) {
                now = place.list()
            }
        }
        throw ChatException("Your devices keep changing the same chats at once. Swarm tries again soon.")
    }

    private val prints = HashMap<String, Pair<Conversation, String>>()

    private fun rest() = mutable.value.settings.run { Rest(projects.sortedBy { it.id }, notes.sortedBy { it.id }, deleted.toSortedMap().mapValues { it.value.sorted() }) }

    private fun print(rest: Rest) = ChatSync.print(json.encodeToString(rest))

    /** Returns what went wrong if something had to be left out. */
    private suspend fun exchange(place: Place, shelf: Shelf): ChatException? {
        val vault = place.vault
        val me = me()
        val before = withContext(Dispatchers.IO) { store.loadVault() }.takeIf { it.of == place.of } ?: VaultMemory(place.of)
        val known = before.items.filterKeys { it in shelf.items }.toMutableMap()
        val unused = before.unused.toMutableMap()
        var tooBig: ChatException? = null
        // Something this device has lost is fetched again.
        val expected = mutable.value.run { chats.keys + settings.deleted.keys }.mapTo(HashSet()) { vault.name('c', it) }
        known.entries.removeAll { (name, item) -> name.startsWith("c-") && item.print != null && name !in expected }
        suspend fun keep() = VaultMemory(place.of, known.toMap(), unused.toMap()).let { if (it != before) withContext(Dispatchers.IO) { runCatching { store.saveVault(it) } } }
        try {
            // Deletions first, or a chat that's gone from the server would look like one it never had.
            val rest = vault.name('m', "rest")
            // Also when it only changed here, in case this device has lost some of it.
            shelf.items[rest]?.takeIf { it.tag != known[rest]?.tag || known[rest]?.print != print(rest()) }?.let {
                val (tag, plain) = place.get(rest) ?: throw Lost()
                val theirs = plain?.let { runCatching { json.decodeFromString<Rest>(it.decodeToString()) }.getOrNull() }
                if (theirs != null) {
                    sync.bury(theirs.deleted.mapValues { it.value.toSet() })
                    sync.adopt(theirs.projects, theirs.notes)
                }
                known[rest] = VaultMemory.Item(tag, theirs?.let(::print))
            }

            val news = HashSet<String>()
            for ((name, item) in shelf.items) {
                if (!name.startsWith("c-") || known[name]?.tag == item.tag) continue
                val (tag, plain) = place.get(name) ?: throw Lost()
                val theirs = plain?.let { runCatching { json.decodeFromString<Conversation>(it.decodeToString()) }.getOrNull() }
                if (theirs != null && sync.take(me, theirs)) news += theirs.id
                if (news.size >= 20) { changed(news); news.clear() }
                known[name] = VaultMemory.Item(tag, theirs?.let(ChatSync::print))
            }
            if (news.isNotEmpty()) changed(news)

            val here = mutable.value
            val files = sync.files()
            // Files before the chats that mention them.
            for (id in files) {
                val name = vault.name('f', id)
                if (name in shelf.items) continue
                val bytes = withContext(Dispatchers.IO) { store.readFile(id) } ?: continue
                try { known[name] = VaultMemory.Item(place.put(name, null, bytes, squeeze = false), "") } catch (e: TooBig) { tooBig = e }
            }
            prints.keys.retainAll(here.chats.keys)
            for (chat in here.chats.values) {
                if (chat.busy) continue
                val shared by lazy { with(ChatSync) { chat.shared(me) } }
                val print = prints[chat.id]?.takeIf { it.first === chat }?.second ?: ChatSync.print(shared).also { prints[chat.id] = chat to it }
                val name = vault.name('c', chat.id)
                if (known[name]?.print == print) continue
                val was = known[name]?.tag ?: shelf.items[name]?.tag
                try { known[name] = VaultMemory.Item(place.put(name, was, json.encodeToString(shared).encodeToByteArray()), print) } catch (e: TooBig) { tooBig = e }
            }
            val mine = rest()
            val print = print(mine)
            if (known[rest]?.print != print && (mine != Rest() || rest in shelf.items)) {
                known[rest] = VaultMemory.Item(place.put(rest, known[rest]?.tag ?: shelf.items[rest]?.tag, json.encodeToString(mine).encodeToByteArray()), print)
            }

            // Every device can learn of the deletion by now.
            for (id in mine.deleted.keys - mutable.value.chats.keys) {
                val name = vault.name('c', id)
                val tag = shelf.items[name]?.tag?.takeIf { it == known[name]?.tag } ?: continue
                place.delete(name, tag)
                known -= name
            }

            fetchFiles(place, shelf)
            tidy(place, shelf, known, unused, files)
            return tooBig
        } finally {
            keep()
        }
    }

    private suspend fun fetchFiles(place: Place, shelf: Shelf) {
        for (id in withContext(Dispatchers.IO) { sync.missingFiles() }) {
            val name = place.vault.name('f', id)
            if (name !in shelf.items) continue
            val bytes = place.get(name)?.second ?: continue
            withContext(Dispatchers.IO) { store.putFile(id, bytes) }
        }
    }

    /** Deletes what nothing has used for a week: files of deleted chats, and what an old settings key closed. */
    private suspend fun tidy(place: Place, shelf: Shelf, known: MutableMap<String, VaultMemory.Item>, unused: MutableMap<String, Long>, files: Set<String>) {
        val used = files.mapTo(HashSet()) { place.vault.name('f', it) }
        val idle = shelf.items.keys.filterTo(HashSet()) { name -> if (name.startsWith("f-")) name !in used else name in known && known[name]?.print == null }
        unused.keys.retainAll(idle)
        for (name in idle) {
            val since = unused.getOrPut(name, now)
            if (now() - since < WEEK_MS) continue
            place.delete(name, shelf.items.getValue(name).tag)
            known -= name
            unused -= name
        }
    }

    /** One attached file, for when a chat needs it before its turn. */
    suspend fun find(id: String): ByteArray? {
        if (mutable.value.serverChats.state != ServerChatsState.ON) return null
        val (account, key) = session() ?: return null
        return try {
            val place = Place(account, key)
            place.get(place.vault.name('f', id))?.second?.takeIf { withContext(Dispatchers.IO) { store.putFile(id, it) } }
        } catch (_: ChatException) {
            null
        }
    }

    private companion object {
        const val TRIES = 5
        const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
        val json = Json { ignoreUnknownKeys = true }
    }
}
