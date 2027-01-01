package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import java.io.IOException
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

    private fun hex(text: String, bytes: Int) = mac(names, text).take(bytes).joinToString("") { "%02x".format(it) }

    /** Tells this key's things from another's, so a device with an outdated key never clears out what a newer one saved. */
    private val mark = hex("key", 4)

    /** [kind] is a letter, readable by the server. The rest is only the same for the same [id] and key. */
    fun name(kind: Char, id: String): String = "$kind-$mark-" + hex("$kind $id", 20)

    /** Whether [name] is a [kind] of thing saved with this key. */
    fun made(name: String, kind: Char): Boolean = name.startsWith("$kind-$mark-")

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
    private val http = http.newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(75, TimeUnit.SECONDS).writeTimeout(75, TimeUnit.SECONDS)
        // Neither the sign-in nor the chats go anywhere but the address they were meant for.
        .followRedirects(false).followSslRedirects(false).build()
    private val visible = MutableStateFlow(true)
    private val pokes = Channel<Unit>(Channel.CONFLATED)
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private val turn = Mutex()

    @Serializable
    private data class Stored(val tag: String, val size: Long)

    @Serializable
    private data class Shelf(val at: String, val items: Map<String, Stored> = emptyMap(), val used: Long = 0, val limit: Long = 0)

    /** Projects, notes, skills, instruction files and deletions, which every device needs whole. */
    @Serializable
    private data class Rest(val projects: List<Project> = emptyList(), val notes: List<Note> = emptyList(), val deleted: Map<String, List<String>> = emptyMap(), val skills: List<Skill> = emptyList(), val guides: List<Guide> = emptyList())

    /** Left in a deleted chat's place while there's no room to add it to the rest. */
    @Serializable
    private data class Tombstone(val deleted: String, val messages: List<String>)

    private class Answer(val status: Int, val bytes: ByteArray, val tag: String?) {
        val body by lazy { parse(bytes.decodeToString()) as? JsonObject }
    }

    /** The server won't take this one. The rest can still go. */
    private class Refused(message: String, val full: Boolean) : ChatException(message)

    /** What was refused, so it isn't sent over and over: which version, until when, and how full the server was. */
    private class Refusal(val print: String, val until: Long, val used: Long, val why: Refused)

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
        mutable.map { s -> Triple(s.settings.hive?.userId, s.settings.hive?.chats, s.sync.lock == SettingsLock.OPEN || s.sync.lock == SettingsLock.REPLACED) }
            .distinctUntilChanged()
            .collectLatest { (user, on, open) ->
                tell { ServerChatsStatus() }
                if (user != null && open) keepUp(on)
            }
    }

    private suspend fun keepUp(on: Boolean?) {
        var pause = 5 * second
        while (true) {
            try {
                val (account, key) = session() ?: return
                val place = Place(account, key)
                if (on == true) tell { it.copy(state = ServerChatsState.ON) }
                if (!place.exists(on == true)) {
                    tell { ServerChatsStatus(ServerChatsState.UNAVAILABLE) }
                    // They may be updating it right now.
                    withTimeoutOrNull(300 * second) { nudges.receive() }
                    continue
                }
                if (on != true) {
                    tell { ServerChatsStatus(ServerChatsState.OFF) }
                    // A fresh install has nothing of anyone else's to give away, and everything to get back.
                    if (on == null && untouched() && place.list().items.keys.any { place.vault.made(it, 'c') || place.vault.made(it, 'm') }) {
                        turnOn(true)
                        changed(emptySet())
                    }
                    return
                }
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
                    var checked = now()
                    while (true) {
                        // Out of sight, only what's written here still goes up.
                        visible.first { it }
                        val next = place.list(shelf.at, 30)
                        // Now and then anyway, for what was refused or has to be cleared out.
                        if (next.at != shelf.at || now() - checked > HOUR_MS) {
                            round(place, next)
                            checked = now()
                        }
                        shelf = next
                        // In case a server answers at once every time.
                        delay(second)
                    }
                }
            } catch (e: Exception) {
                if (stopped(e)) throw e as? CancellationException ?: CancellationException("Stopped", e)
                tell { it.copy(problem = (e as? ChatException)?.message ?: "Chats couldn't sync: ${e.message}") }
                withTimeoutOrNull(pause) { nudges.receive() }
                pause = (pause * 2).coerceAtMost(300 * second)
            }
        }
    }

    private fun untouched() = mutable.value.run { chats.isEmpty() && settings.projects.isEmpty() && settings.notes.isEmpty() && settings.skills.isEmpty() && settings.guides.isEmpty() && settings.deleted.isEmpty() }

    /** Sends what's new once more, before the app closes. */
    suspend fun finish() {
        val now = mutable.value.serverChats
        if (now.state != ServerChatsState.ON || now.problem != null) return
        val (account, key) = session() ?: return
        withTimeoutOrNull(3 * second) {
            try {
                val place = Place(account, key)
                round(place, place.list())
            } catch (_: ChatException) {
                // It's saved here, and goes the next time.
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
            return http.fetch(request, "Your server") {
                val source = it.body.source()
                if (source.request(MAX_ANSWER + 1)) throw ChatException("Your server's answer was far too long.")
                Answer(it.code, source.readByteArray(), it.header("ETag")?.removePrefix("W/")?.trim('"'))
            }
        }

        private fun refuse(answer: Answer): Nothing = throw ChatException(
            when (answer.status) {
                in 200..299 -> "Your server gave an odd answer."
                else -> "Your server couldn't store or fetch chats. ${answer.body?.text("error") ?: "(Error ${answer.status}.)"}"
            },
        )

        /** [before]: it was there earlier, so anything odd is a proxy's answer while it restarts. */
        suspend fun exists(before: Boolean): Boolean {
            val answer = ask("info")
            if (answer.body?.text("name") != "honeycomb") return if (before || answer.status >= 500) refuse(answer) else false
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
            if (answer.status == 413) throw Refused("A chat or file is too big for your server, or for the proxy in front of it. Everything else is synced.", full = false)
            if (answer.status == 507) throw Refused("Your server has no room for more chats and files. Delete some chats, or raise the limit in Honeycomb.", full = true)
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
                val trouble = exchange(place, now)
                tell { it.copy(problem = trouble?.message, used = now.used, limit = now.limit) }
                return@withLock
            } catch (_: Lost) {
                now = place.list()
            }
        }
        throw ChatException("Your devices keep changing the same chats at once. Swarm tries again soon.")
    }

    private val prints = HashMap<String, Pair<Conversation, String>>()

    private fun rest() = mutable.value.settings.run { Rest(projects.sortedBy { it.id }, notes.sortedBy { it.id }, deleted.toSortedMap().mapValues { it.value.sorted() }, skills.sortedBy { it.id }, guides.sortedBy { it.id }) }

    private fun print(rest: Rest) = ChatSync.print(json.encodeToString(rest))

    private val refusals = HashMap<String, Refusal>()

    /** Versions from a newer Swarm, which this one mustn't touch. */
    private val beyond = HashMap<String, String>()

    /** Chats compared with the server's since Swarm opened. */
    private val met = HashSet<String>()

    /** Reads what decrypted. If that fails, a newer Swarm wrote it, since nobody else has the key. */
    private inline fun <reified T> read(plain: ByteArray): T = runCatching { json.decodeFromString<T>(plain.decodeToString()) }.getOrElse { throw ChatVault.NewerException() }

    /** Returns what went wrong if something had to be left out. */
    private suspend fun exchange(place: Place, shelf: Shelf): ChatException? {
        val vault = place.vault
        val me = me()
        val before = withContext(Dispatchers.IO) { store.loadVault() }.takeIf { it.of == place.of } ?: VaultMemory(place.of)
        val known = before.items.filterKeys { it in shelf.items }.toMutableMap()
        val unused = before.unused.toMutableMap()
        var trouble: ChatException? = null
        var full = false
        // Whether everything there could be read, so that nothing in it looks unused by mistake.
        var whole = true
        val news = HashSet<String>()

        fun printed(chat: Conversation) = prints[chat.id]?.takeIf { it.first === chat }?.second
            ?: ChatSync.print(with(ChatSync) { chat.shared(me) }).also { prints[chat.id] = chat to it }

        /** Null if it's gone. Throws if this version can't read it, once for each version of it. */
        suspend fun fetch(name: String): Pair<String, ByteArray?>? {
            if (beyond[name] == shelf.items[name]?.tag) throw ChatVault.NewerException()
            return place.get(name)
        }

        /** Sends it, unless the server lately refused the same. */
        suspend fun send(name: String, was: String?, print: String, squeeze: Boolean = true, bytes: suspend () -> ByteArray?): Boolean {
            refusals[name]?.let {
                if (it.print == print && now() < it.until && (!it.why.full || shelf.used >= it.used)) {
                    trouble = it.why
                    return false
                }
            }
            val plain = bytes() ?: return false
            return try {
                known[name] = VaultMemory.Item(place.put(name, was, plain, squeeze), print)
                refusals -= name
                true
            } catch (e: Refused) {
                refusals[name] = Refusal(print, now() + HOUR_MS, shelf.used, e)
                trouble = e
                full = full || e.full
                false
            }
        }

        try {
            // They started over, so nothing opens what the old key closed. It would only take up room.
            if (mutable.value.settings.hive?.startedOver == true) {
                for ((name, item) in shelf.items) if (name.take(2) in KINDS && !vault.made(name, name[0])) place.delete(name, item.tag)
                mutable.update { s -> s.copy(settings = s.settings.copy(hive = s.settings.hive?.copy(startedOver = false))) }
                changed(emptySet())
            }

            // Deletions first, or a chat that's gone from the server would look like one it never had.
            val rest = vault.name('m', "rest")
            // Also when it only changed here, in case this device has lost some of it.
            if (rest in shelf.items && (shelf.items[rest]?.tag != known[rest]?.tag || known[rest]?.print != print(rest()))) {
                known -= rest
                try {
                    val (tag, plain) = fetch(rest) ?: throw Lost()
                    val theirs = plain?.let { read<Rest>(it) }
                    if (theirs != null) {
                        sync.bury(theirs.deleted.mapValues { it.value.toSet() })
                        sync.adopt(theirs.projects, theirs.notes, theirs.skills, guided = theirs.guides)
                    }
                    known[rest] = VaultMemory.Item(tag, theirs?.let(::print))
                } catch (e: ChatVault.NewerException) {
                    trouble = e
                    whole = false
                    beyond[rest] = shelf.items.getValue(rest).tag
                }
            }

            val here = mutable.value.chats.mapKeys { vault.name('c', it.key) }
            // Something this device has lost is fetched again.
            val gone = mutable.value.settings.deleted.keys.mapTo(HashSet()) { vault.name('c', it) }
            known.entries.removeAll { (name, item) -> vault.made(name, 'c') && item.print != null && name !in here && name !in gone }
            for ((name, item) in shelf.items) {
                if (!vault.made(name, 'c')) continue
                val mine = here[name]
                // The first time, also if it only differs here: what's on this device's disk may be older than it remembers.
                if (known[name]?.tag == item.tag && (name in met || mine == null || mine.busy || printed(mine) == known[name]?.print)) continue
                if (mine?.busy == true) {
                    whole = false
                    continue
                }
                known -= name
                try {
                    val (tag, plain) = fetch(name) ?: throw Lost()
                    val tombstone = plain?.let { runCatching { json.decodeFromString<Tombstone>(it.decodeToString()) }.getOrNull() }
                    if (tombstone != null) {
                        sync.bury(mapOf(tombstone.deleted to tombstone.messages.toSet()))
                        known[name] = VaultMemory.Item(tag, BURIED)
                        continue
                    }
                    val theirs = plain?.let { read<Conversation>(it) }
                    if (theirs != null) {
                        val joined = sync.take(me, theirs)
                        if (joined == null) {
                            // A reply began meanwhile. Another time.
                            whole = false
                            continue
                        }
                        if (joined) news += theirs.id
                    }
                    known[name] = VaultMemory.Item(tag, theirs?.let(ChatSync::print))
                    met += name
                } catch (e: ChatVault.NewerException) {
                    trouble = e
                    whole = false
                    beyond[name] = item.tag
                }
                if (news.size >= 20) { changed(news.toSet()); news.clear() }
            }
            if (news.isNotEmpty()) changed(news.toSet())
            news.clear()

            val files = sync.files()
            // Files before the chats that mention them.
            for (id in files) {
                val name = vault.name('f', id)
                if (name in shelf.items || full) continue
                send(name, null, id, squeeze = false) { withContext(Dispatchers.IO) { store.readFile(id) } }
            }
            // A chat may still fit where a file didn't.
            full = false
            val chats = mutable.value.chats
            // Without the deletions, one that's missing there may have been deleted.
            val unsure = rest in shelf.items && rest !in known
            prints.keys.retainAll(chats.keys)
            for (chat in chats.values) {
                if (chat.isWatch) continue
                val name = vault.name('c', chat.id)
                // Never over something that hasn't been joined.
                if (chat.busy || full || (if (name in shelf.items) name !in known else unsure)) continue
                val print = printed(chat)
                if (known[name]?.print == print) continue
                if (send(name, known[name]?.tag, print) { json.encodeToString(with(ChatSync) { chat.shared(me) }).encodeToByteArray() }) met += name
            }

            /** Projects, notes and deletions. True if the server has them. */
            suspend fun share(): Boolean {
                if (rest in shelf.items && rest !in known) return false
                val mine = rest()
                val print = print(mine)
                if (known[rest]?.print == print || mine == Rest() && rest !in shelf.items) return true
                return send(rest, known[rest]?.tag, print) { json.encodeToString(mine).encodeToByteArray() }
            }
            var shared = share()
            val buried = mutable.value.run { settings.deleted - chats.keys }.mapKeys { it.key to vault.name('c', it.key) }.filterKeys { (_, name) -> name in known }
            if (!shared && refusals[rest]?.why?.full == true) {
                // Other devices have to learn of a deletion before the chat goes, or they'd send it again.
                for ((chat, messages) in buried) {
                    val (id, name) = chat
                    if (known[name]?.print == BURIED) continue
                    val tombstone = json.encodeToString(Tombstone(id, messages.sorted())).encodeToByteArray()
                    try { known[name] = VaultMemory.Item(place.put(name, known[name]?.tag, tombstone), BURIED) } catch (e: Refused) { trouble = e }
                }
                refusals -= rest
                shared = share()
            }
            // Every device can learn of the deletions by now.
            if (shared) for ((_, name) in buried.keys) {
                place.delete(name, known.getValue(name).tag)
                known -= name
            }

            fetchFiles(place, shelf)?.let { trouble = it }
            if (whole) tidy(place, shelf, known, unused, sync.files() + files, if (trouble.let { it is Refused && it.full }) HOUR_MS else WEEK_MS)
            return trouble
        } finally {
            withContext(NonCancellable) {
                // What's remembered as known has to be on this device's disk first.
                if (news.isNotEmpty()) changed(news.toSet())
                val memory = VaultMemory(place.of, known, unused)
                if (memory != before) withContext(Dispatchers.IO) { runCatching { store.saveVault(memory) } }
            }
        }
    }

    /** Files that wouldn't come, and when to try again. */
    private val awkward = HashMap<String, Long>()

    /** Returns what went wrong if there's no room for one here. */
    private suspend fun fetchFiles(place: Place, shelf: Shelf): ChatException? {
        var trouble: ChatException? = null
        for (id in withContext(Dispatchers.IO) { sync.missingFiles() }) {
            if (place.vault.name('f', id) !in shelf.items) continue
            if (awkward[id].let { it != null && now() < it }) continue
            awkward -= id
            try {
                fetchFile(place, id, repair = true)
            } catch (_: ChatVault.NewerException) {
                // It's still there for the one that wrote it.
                awkward[id] = now() + HOUR_MS
            } catch (_: Lost) {
                // Being repaired already.
            } catch (e: ChatException) {
                // The connection, most likely. The others go first next time.
                awkward[id] = now() + HOUR_MS / 12
                throw e
            } catch (e: IOException) {
                awkward[id] = now() + HOUR_MS
                trouble = ChatException("A file from your chats couldn't be saved on this device: ${e.message}", e)
            }
        }
        return trouble
    }

    private val fetching = Mutex()

    private suspend fun fetchFile(place: Place, id: String, repair: Boolean = false): Boolean = fetching.withLock {
        if (withContext(Dispatchers.IO) { store.hasFile(id) }) return true
        val name = place.vault.name('f', id)
        val (tag, bytes) = place.get(name) ?: return false
        if (bytes != null && withContext(Dispatchers.IO) { store.putFile(id, bytes) }) return true
        // Damaged. Once it's gone, a device that has the file sends it again.
        if (repair) place.delete(name, tag)
        false
    }

    /** Deletes what nothing has used for a while: files of deleted chats, and damaged chats. */
    private suspend fun tidy(place: Place, shelf: Shelf, known: MutableMap<String, VaultMemory.Item>, unused: MutableMap<String, Long>, files: Set<String>, grace: Long) {
        val vault = place.vault
        val used = files.mapTo(HashSet()) { vault.name('f', it) }
        val idle = shelf.items.keys.filterTo(HashSet()) { name -> if (vault.made(name, 'f')) name !in used else vault.made(name, 'c') && name in known && known[name]?.print == null }
        unused.keys.retainAll(idle)
        for (name in idle) {
            val since = unused.getOrPut(name, now)
            if (now() - since < grace) continue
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
            if (fetchFile(Place(account, key), id)) withContext(Dispatchers.IO) { store.readFile(id) } else null
        } catch (_: ChatException) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private companion object {
        const val TRIES = 5
        const val MAX_ANSWER = 40L * 1024 * 1024
        const val BURIED = "deleted"
        val KINDS = setOf("c-", "f-", "m-")
        const val HOUR_MS = 60 * 60 * 1000L
        const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
        val json = Json { ignoreUnknownKeys = true }
    }
}
