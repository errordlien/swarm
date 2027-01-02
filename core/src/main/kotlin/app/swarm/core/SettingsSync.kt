package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.random.Random

/** This device's copy of the settings in a Matrix account. */
@Serializable
data class HiveCopy(
    val userId: String,
    /** By section, as they're stored there. */
    val sections: Map<String, JsonObject> = emptyMap(),
    /** Each setting as last synced, to tell what the person changed here since, and what's new there. */
    val seen: Map<String, Seen> = emptyMap(),
    /** The plain, and the encrypted, settings have been fetched at least once. Until then nothing here counts as a change. */
    val plain: Boolean = false,
    val sealed: Boolean = false,
    /** A fingerprint of the stored settings key, to tell if it's replaced. */
    val key: String? = null,
    /** Whether chats are kept on the person's server too. Null until that's been decided. */
    val chats: Boolean? = null,
    /** They gave up on what an older key closed, so chats kept with it can go. */
    val startedOver: Boolean = false,
    /** Which settings key [seen] goes with. It's known even while the key itself isn't here. */
    val keyId: String? = null,
    /** It comes from a linked app, as this server isn't signed in to the account itself. */
    val relayed: Boolean = false,
)

/** All that a server needs to have the same settings as an app. The [key] opens them, and everything in [sections] that matters is closed with it. */
@Serializable
internal data class HandedSettings(val userId: String, val key: String, val sections: Map<String, JsonObject>, /** For a server where none is picked yet. */ val model: ModelRef? = null)

/** A setting as last synced: a fingerprint of what this device had, null for nothing, and which stored entry that was. */
@Serializable
data class Seen(val print: String?, val entry: String)

/** What stands between this device and the encrypted settings. */
enum class SettingsLock {
    /** Not known yet. */
    UNKNOWN,
    OPEN,
    /** The recovery key opens them. */
    LOCKED,
    /** Open here, but new devices can't get in until the account's new recovery key is entered. */
    REPLACED,
    /** The account has no recovery key yet. */
    NO_RECOVERY,
}

data class SyncStatus(val lock: SettingsLock = SettingsLock.UNKNOWN, val problem: String? = null)

/** The settings were encrypted for a recovery key that's gone. */
class KeyReplacedException : ChatException(
    "Your encrypted settings were saved with an older recovery key, so this one can't open them. If another device still has them, enter the new recovery key there first. Or start over: settings on this device are saved again, and any that were only in your account are lost.",
)

/**
 * Keeps settings the same on all the person's devices, through their Matrix
 * account. See HiveFormat for the rules. Providers, tool servers and
 * instructions are encrypted, because the server could otherwise read the keys,
 * or have them sent to itself by changing an address.
 */
internal class SettingsSync(
    private val mutable: MutableStateFlow<SwarmState>,
    /** The secrets of this device, by name. */
    private val secrets: MutableMap<String, String>,
    private val matrix: Matrix,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val host: Host,
    private val trust: DeviceTrust,
    /** How long to leave between things. Shorter in tests. */
    private val second: Long = 1_000,
) {
    /** What the rest of Swarm does for it. */
    interface Host {
        suspend fun save()
        fun removeProvider(id: String)
        fun removeServer(id: String)
        /** Makes one provider of those that are the same. */
        fun tidy()
        /** Gives what's saved here under one id another, the one it has in the account. */
        fun renameProvider(id: String, to: String)
        fun renameServer(id: String, to: String)
        /** What the person's other devices know this one as, if it has a name yet. */
        fun ownDevice(): String?
        /** Another device took this one off the account's list. */
        fun delisted()
        /** These are new or have changed, so what they offer isn't known. */
        fun arrived(providers: List<Provider>, servers: List<ToolServer>)
    }

    private val busy = Mutex()
    private val pokes = Channel<Unit>(Channel.CONFLATED)
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private val visible = MutableStateFlow(true)
    /** Comparing emoji goes on while the person looks at their other app. */
    private val awake = mutable.combine(visible) { s, on -> on || s.trust.check?.over == false }.distinctUntilChanged()
    @Volatile private var job: Job? = null
    /** Which start of [job] it is, or null while signed out. */
    @Volatile private var run: Any? = null

    private val account: MatrixAccount? get() = secrets[ACCOUNT]?.let { runCatching { Json.decodeFromString<MatrixAccount>(it) }.getOrNull() }
    private val settingsKey: SettingsKey? get() = secrets[KEY]?.let(::bytes64)?.takeIf { it.size == 32 }?.let(::SettingsKey)
    private val copy: HiveCopy? get() = mutable.value.settings.hive

    /** The account and its key, while both are here. */
    fun session(): Pair<MatrixAccount, SettingsKey>? { return (account ?: return null) to (settingsKey ?: return null) }

    private fun edit(change: (HiveCopy) -> HiveCopy) = mutable.update { s -> s.copy(settings = s.settings.copy(hive = s.settings.hive?.let(change))) }
    private fun tell(change: (SyncStatus) -> SyncStatus) = mutable.update { it.copy(sync = change(it.sync)) }

    /** Something may have changed here. Cheap to call too often. */
    fun poke() { if (job != null) pokes.trySend(Unit) else if (copy?.relayed == true) scope.launch { delay(second); if (notice()) host.save() } }

    // To and from a server that does the work

    /** What a server needs, or null while this device doesn't have it all itself. */
    fun hand(): HandedSettings? {
        notice()
        val copy = copy?.takeIf { it.sealed && it.plain } ?: return null
        return HandedSettings(copy.userId, secrets[KEY] ?: return null, copy.sections)
    }

    /** Joins an app's settings with the ones here, for a server, and gives the result. Only from a device that may see every setting anyway. */
    suspend fun taken(handed: HandedSettings): Map<String, JsonObject> {
        val key = bytes64(handed.key)?.takeIf { it.size == 32 }?.let(::SettingsKey) ?: throw ChatException("That device gave an odd answer.")
        if (handed.sections.values.any(HiveSection::isNewer)) throw ChatException("Your settings were saved by a newer app. Update Swarm on the server.")
        val joined = synchronized(this) {
            val now = copy
            if (now != null && now.userId != handed.userId && !now.relayed) throw ChatException("The server is signed in as ${now.userId}.")
            if (now?.userId != handed.userId) mutable.update { s -> s.copy(settings = s.settings.copy(hive = HiveCopy(handed.userId, relayed = true), lastAccount = handed.userId, autoLink = s.settings.autoLink ?: true)) }
            if (settingsKey?.id != key.id) {
                // Signed in itself, it finds out about a new key by itself.
                if (account != null && settingsKey != null) throw ChatException("The server has another settings key. Verify it first.")
                use(key, null)
            }
            takeIn(handed.userId, SECTIONS.associateWith { handed.sections[it] ?: HiveSection.EMPTY })!!
        }
        host.save()
        if (job != null) { behind = true; pokes.trySend(Unit) }
        return joined
    }

    /** Takes what the server has over that an app handed its settings. What's new goes on to the account. */
    suspend fun back(user: String, sections: Map<String, JsonObject>) {
        if (sections.values.any(HiveSection::isNewer)) return
        val before = copy?.takeIf { it.userId == user && it.sealed } ?: return
        val joined = takeIn(user, SECTIONS.associateWith { sections[it] ?: HiveSection.EMPTY }) ?: return
        if (joined == before.sections) return
        host.save()
        behind = true
        poke()
    }

    /** What opens the person's assistant on their server, made from the key that only they have. It gives nothing else away. */
    fun opening(): String? = settingsKey?.let { hmac(it.bytes, "net.hive.swarm.server".encodeToByteArray()).joinToString("") { b -> "%02x".format(b) } }

    /** The account may not have it all. */
    @Volatile private var behind = false

    /** Whether the person can see Swarm. While they can't, it doesn't ask the server for news. */
    fun showing(on: Boolean) {
        visible.value = on
        if (on) nudge()
    }

    fun nudge() { nudges.trySend(Unit) }

    // Accounts

    suspend fun signedIn(new: MatrixAccount) = withContext(NonCancellable) {
        secrets[ACCOUNT] = Json.encodeToString(MatrixAccount.serializer(), new)
        mutable.update { s ->
            val old = s.settings
            val same = old.lastAccount == null || old.lastAccount == new.userId
            s.copy(
                settings = old.copy(
                    hive = old.paused?.takeIf { it.userId == new.userId } ?: HiveCopy(new.userId), paused = null, lastAccount = new.userId,
                    known = if (same) old.known else emptyList(), autoLink = old.autoLink ?: true,
                    apart = if (same) old.apart else mine(old).mapValues { fingerprint(it.value) },
                ),
                sync = SyncStatus(),
            )
        }
        host.save()
        start()
    }

    /** Settings stay as they are on this device. */
    suspend fun signOut() {
        val old = account
        // The others shouldn't stay linked to a device that left. If this doesn't get through, they can take it off themselves.
        if (old != null && settingsKey != null) withTimeoutOrNull((5 * second).coerceAtLeast(5_000)) {
            // It's about to stop anyway, and can wait for seconds before it writes, with this waiting for it.
            job?.cancelAndJoin()
            val me = host.ownDevice()
            whole { mutable.update { s -> s.copy(settings = s.settings.copy(known = s.settings.known.filter { it.id != me })) } }
            try { exchange(old) } catch (_: ChatException) { }
        }
        forget()
        if (old != null) try { matrix.signOut(old) } catch (_: ChatException) { /* The person can end it from another Matrix app. */ }
    }

    /**
     * Signed out by the person, or by the server, which [ended] that run. Two
     * requests can find that out, and the second mustn't undo what was kept for
     * the next sign-in, or end that one. False if it was done already.
     */
    private suspend fun forget(ended: Any? = null): Boolean = withContext(NonCancellable) {
        // Not halfway through taking something in.
        synchronized(this@SettingsSync) {
            if (ended != null && ended !== run) return@withContext false
            job?.cancel()
            job = null
            run = null
            secrets.remove(ACCOUNT)
            secrets.remove(KEY)
            mutable.update { it.copy(settings = it.settings.copy(hive = null, paused = it.settings.hive.takeIf { ended != null }, known = if (ended != null) it.settings.known else emptyList()), sync = SyncStatus()) }
        }
        trust.forget()
        host.save()
        true
    }

    /** Where the person's account is, as their devices reach it. */
    internal fun server(): String? = account?.url?.trimEnd('/')

    /** Where the person's Honeycomb is, if they're signed in and have one. */
    fun helper(): Helper? = account?.let { a -> Helper("${a.url.trimEnd('/')}/_honeycomb/client/v1") { it.header("Authorization", "Bearer ${a.token}") } }

    /** The signed-in account, for checking devices. */
    fun signedInAccount(): MatrixAccount = account ?: throw ChatException("Sign in with Matrix first.")

    /** Once, with what was just read from the disk. */
    fun loaded() {
        // Only half of it was saved last time, so what's here can't be told from a change. The account's is right.
        if (mutable.value.settings.keysPrint != keysPrint(secrets)) mutable.update { it.copy(settings = it.settings.copy(hive = it.settings.hive?.forgetSealed(), paused = it.settings.paused?.forgetSealed())) }
        start()
    }

    private fun start() {
        val account = account
        if (account == null || copy?.userId != account.userId) return
        job?.cancel()
        val run = Any()
        this.run = run
        job = scope.launch {
            launch { sendChanges(run) }
            var pause = 5 * second
            while (true) {
                awake.first { it }
                trying(run) {
                    checking { trust.resume(account) }
                    // Whether this device had the account's signing key when it last looked for the settings key.
                    var vouched = false
                    suspend fun next(since: String?, wait: Long) = matrix.changes(account, WATCHED, since, wait).also { checking { trust.receive(account, it) } }
                    suspend fun checkKey() { vouched = signing() != null; checkKey(account) }
                    var since = next(null, 0).next
                    checkKey()
                    exchange(account)
                    tell { it.copy(problem = null) }
                    pause = 5 * second
                    while (awake.first()) {
                        // In case a server answers at once every time.
                        delay(second)
                        val news = next(since, 30_000)
                        val changed = news.changed
                        since = news.next
                        if (KEY_TYPE in changed || DEFAULT_KEY in changed || SHARED_KEY in changed || (!vouched && signing() != null)) {
                            checkKey()
                            if (settingsKey != null && copy?.sealed != true) exchange(account)
                        }
                        if (changed.isNotEmpty()) exchange(account, prompted = true)
                    }
                    true
                } ?: run {
                    withTimeoutOrNull(pause) { nudges.receive() }
                    pause = (pause * 2).coerceAtMost(300 * second)
                }
            }
        }
    }

    private suspend fun sendChanges(run: Any) {
        for (poke in pokes) {
            // Typing changes a setting with every letter.
            delay(second)
            pokes.tryReceive()
            if (!notice() && !behind) continue
            behind = false
            host.save()
            var pause = 5 * second
            while (trying(run) { exchange(account ?: return@trying true); tell { it.copy(problem = null) }; true } == null) {
                delay(pause)
                pause = (pause * 2).coerceAtMost(300 * second)
            }
        }
    }

    /** Trouble with checking devices is no reason to stop syncing. */
    private suspend fun <T> checking(work: suspend () -> T): T? = try {
        work()
    } catch (e: SignedOutException) {
        throw e
    } catch (e: ChatException) {
        mutable.update { it.copy(trust = it.trust.copy(problem = e.message)) }
        null
    }

    private suspend fun signing(): ByteArray? = checking { trust.signingKey() }

    /** Null if it didn't work, which the person is told. */
    private suspend fun trying(run: Any, action: suspend () -> Boolean): Boolean? = try {
        action()
    } catch (e: SignedOutException) {
        scope.launch {
            if (forget(ended = run)) mutable.update { it.copy(alert = "Your homeserver signed Swarm out, so settings stopped syncing. Sign in again in Settings.") }
        }
        throw kotlinx.coroutines.CancellationException("Signed out", e)
    } catch (e: Exception) {
        if (stopped(e)) throw e
        tell { it.copy(problem = (e as? ChatException)?.message ?: "Settings couldn't sync: ${e.message}") }
        null
    }

    // The settings key

    private suspend fun checkKey(account: MatrixAccount): Unit = busy.withLock {
        val stored = matrix.get(account, KEY_TYPE)
        val current = matrix.get(account, DEFAULT_KEY)?.text("key")
        // What the verified devices share is the last word. Without it, there's only what the recovery key opens.
        val shared = signing()?.let { share(account, it, stored) }
        synchronized(this) {
            // Signed out meanwhile.
            if (this.account != account) return@withLock
            if (shared != null) {
                use(shared, stored)
                // Apps that only know the recovery key need it under the new one.
                val old = stored != null && current != null && (stored["encrypted"] as? JsonObject)?.get(current) == null
                if (old) tell { it.copy(lock = SettingsLock.REPLACED) }
                return@synchronized
            }
            // Another device stored one since. It may be a different key, so this one can't be used until that's known.
            if (secrets[KEY] != null && stored != null && fingerprint(stored) != copy?.key) {
                secrets.remove(KEY)
                edit { it.copy(key = null) }
            }
            val lock = when {
                secrets[KEY] == null -> if (current == null) SettingsLock.NO_RECOVERY else SettingsLock.LOCKED
                current == null -> SettingsLock.NO_RECOVERY
                (stored?.get("encrypted") as? JsonObject)?.get(current) == null -> SettingsLock.REPLACED
                else -> SettingsLock.OPEN
            }
            tell { it.copy(lock = lock) }
        }
        host.save()
    }

    /** Starts using [key]. Only while holding this. */
    private fun use(key: SettingsKey, stored: JsonObject?, fresh: Boolean = false) {
        secrets[KEY] = text64(key.bytes)
        // With the same key as before, what was changed here meanwhile still counts.
        edit { copy -> (if (copy.keyId == key.id) copy else copy.forgetSealed()).copy(key = stored?.let(::fingerprint), keyId = key.id, startedOver = copy.startedOver || fresh) }
        tell { it.copy(lock = SettingsLock.OPEN) }
    }

    /**
     * The settings key all verified devices use, put there by this one if nobody
     * has yet. Null if there's one already that only the recovery key opens.
     */
    private suspend fun share(account: MatrixAccount, signing: ByteArray, stored: JsonObject?, mine: SettingsKey? = null): SettingsKey? {
        val there = matrix.get(account, SHARED_KEY)
        if (there != null && HiveSection.isNewer(there)) throw ChatException("Your settings key was saved by a newer app. Update Swarm to sync.")
        if (mine == null) there?.let { SharedKey.open(it, signing, account.userId) }?.let { return it }
        val key = mine ?: settingsKey ?: if (stored == null) SettingsKey(randomBytes(32)) else return null
        matrix.put(account, SHARED_KEY, SharedKey.close(key, signing, account.userId))
        // Another device may be doing the same. Whichever stored last is right for both.
        delay(2 * second)
        return matrix.get(account, SHARED_KEY)?.let { SharedKey.open(it, signing, account.userId) } ?: throw ChatException("Another device changed your settings key at the same time.")
    }

    /** The account's signing keys, if [recovery] opens them. Verifies this device with them too. */
    private suspend fun signingKey(account: MatrixAccount, recovery: RecoveryKey, id: String): ByteArray? {
        suspend fun secret(name: String) = ((matrix.get(account, name)?.get("encrypted") as? JsonObject)?.get(id) as? JsonObject)?.let { recovery.decrypt(name, it) }
        val signing = secret("m.cross_signing.self_signing") ?: return null
        try {
            trust.vouch(account, secret("m.cross_signing.master"), signing, secret("m.cross_signing.user_signing"))
        } catch (e: SignedOutException) {
            throw e
        } catch (_: ChatException) {
            // The settings open all the same. The device can still be verified with emoji.
        }
        return bytes64(signing)
    }

    /** Opens the encrypted settings with the account's recovery key, which isn't kept. */
    suspend fun unlock(typed: String, startOver: Boolean) {
        val account = account ?: return
        busy.withLock {
            val id = matrix.get(account, DEFAULT_KEY)?.text("key") ?: throw ChatException("Your account has no recovery key yet. Set up recovery in Nectar or Element first.")
            val about = matrix.get(account, "m.secret_storage.key.$id") ?: throw ChatException("Your account's recovery information is damaged. Set up recovery again in Nectar or Element.")
            val recovery = RecoveryKey.read(typed) ?: withContext(Dispatchers.Default) {
                // A space can come along when pasting, but may also belong to it.
                listOf(typed, typed.trim()).distinct().firstNotNullOfOrNull { RecoveryKey.fromPhrase(it, about) }
            } ?: throw ChatException(
                if (RecoveryKey.hasPhrase(about)) "That's neither your account's recovery key nor its security phrase. Check it for typing mistakes."
                else "That isn't a recovery key, or part of it is wrong. It's 48 letters and numbers, and what you entered has ${typed.count { !it.isWhitespace() }}. Your account has no security phrase, so only the key works.",
            )
            if (!recovery.opens(about)) throw ChatException("That's a recovery key, but not the one your account uses now.")

            fun open(stored: JsonObject?): SettingsKey? {
                val mine = (stored?.get("encrypted") as? JsonObject)?.get(id) as? JsonObject ?: return null
                return recovery.decrypt(KEY_TYPE, mine)?.let(::bytes64)?.takeIf { it.size == 32 }?.let(::SettingsKey)
                    ?: throw ChatException("Your settings key is damaged in your account, so Swarm stopped.")
            }
            var stored = matrix.get(account, KEY_TYPE)
            var fresh = false
            val signing = signingKey(account, recovery, id)
            val shared = signing?.let { by -> matrix.get(account, SHARED_KEY)?.let { SharedKey.open(it, by, account.userId) } }
            val key = shared ?: open(stored) ?: run {
                val had = settingsKey
                val others = (stored?.get("encrypted") as? JsonObject).orEmpty()
                if (had == null && others.isNotEmpty() && !startOver) throw KeyReplacedException()
                fresh = had == null && others.isNotEmpty()
                val sealed = recovery.encrypt(KEY_TYPE, text64((had ?: SettingsKey(randomBytes(32))).bytes))
                matrix.put(account, KEY_TYPE, buildJsonObject { putJsonObject("encrypted") { if (had != null) others.forEach { (name, value) -> put(name, value) }; put(id, sealed) } })
                // Another device may be doing the same. Whichever stored last is right for both.
                delay(2 * second)
                stored = matrix.get(account, KEY_TYPE)
                open(stored) ?: throw ChatException("Another device changed your settings key at the same time. Try again.")
            }
            // For devices and apps that only have the recovery key to go by.
            if (shared != null && (try { open(stored) } catch (_: ChatException) { null })?.id != shared.id) {
                val again = buildJsonObject { putJsonObject("encrypted") { put(id, recovery.encrypt(KEY_TYPE, text64(shared.bytes))) } }
                matrix.put(account, KEY_TYPE, again)
                stored = again
            }
            if (signing != null && shared == null) share(account, signing, stored, key)
            withContext(NonCancellable) {
                synchronized(this@SettingsSync) {
                    // Signed out meanwhile.
                    if (this@SettingsSync.account != account) return@withContext
                    use(key, stored, fresh)
                }
                host.save()
            }
        }
        exchange(account)
        tell { it.copy(problem = null) }
    }

    // Settings

    /** What this device has that differs from the defaults, by the name it's stored under. */
    private fun mine(s: Settings): Map<String, JsonElement> = buildMap {
        s.theme?.let { put(THEME, JsonPrimitive(it)) }
        if (!s.webPages) put(WEB_PAGES, JsonPrimitive(false))
        if (!s.memory) put(MEMORY, JsonPrimitive(false))
        if (s.instructions.isNotBlank()) put(INSTRUCTIONS, JsonPrimitive(s.instructions))
        s.known.forEach { put(cardName(it.id), buildJsonObject { put("id", it.id); put("name", it.name); put("ticket", it.ticket) }) }
        // Localhost is somewhere else on every device, so it has to say which.
        s.providers.filter { !it.onlyHere }.forEach { p ->
            put(PROVIDER + p.id, buildJsonObject {
                put("name", p.name); put("url", p.baseUrl); secrets[p.id]?.let { put("key", it) }
                p.on?.let { put("on", JsonArray(it.map(::JsonPrimitive))) }
                if (p.onAt.isNotEmpty()) putJsonObject("onAt") { p.onAt.toSortedMap().forEach { (device, at) -> put(device, at) } }
                if (p.was.isNotEmpty()) put("was", JsonArray(p.was.map(::JsonPrimitive)))
            })
        }
        // Apart from the provider, as an older Swarm would leave it out there.
        s.hiddenModels.forEach { (id, hidden) -> put(HIDDEN + id, buildJsonObject { put("all", hidden.all); put("names", JsonArray(hidden.names.sorted().map(::JsonPrimitive))) }) }
        if (mutable.value.central) work(s)
        // Signing in to one is done on each device: the sign-ins renew themselves, which breaks if two share one.
        s.servers.filter { !isThisDevice(it.url) }.forEach { t ->
            put(SERVER + t.id, buildJsonObject {
                put("name", t.name); put("url", t.url); put("asks", t.asks); put("on", t.on)
                secrets[t.id]?.let { put("key", it) }
                t.preset?.let { put("preset", it) }
                t.client?.let { c -> putJsonObject("client") { put("id", c.id); c.tenant?.let { put("tenant", it) } } }
                if (t.mailboxes.isNotEmpty()) put("mailboxes", JsonArray(t.mailboxes.map(::JsonPrimitive)))
                if (t.parts.isNotEmpty()) put("parts", JsonArray(t.parts.sorted().map(::JsonPrimitive)))
                t.rules?.let { r -> putJsonObject("rules") { put("all", r.all.name); putJsonObject("each") { r.each.forEach { (tool, may) -> put(tool, may.name) } } } }
            })
        }
    }

    /**
     * How the work is done. With a server that does it all, this belongs to the
     * person. Without one it's each device's own, and stays out of the account.
     */
    private fun MutableMap<String, JsonElement>.work(s: Settings) {
        val me = host.ownDevice()
        fun ref(it: ModelRef) = buildJsonObject { put("provider", it.providerId); put("model", it.model); (it.device ?: me)?.let { at -> put("device", at) }; if (it.effort.isNotEmpty()) put("effort", it.effort) }
        val usual = Settings()
        if (!s.routine) put(WORK + "routine", JsonPrimitive(false))
        if (!s.serverTools) put(WORK + "serverTools", JsonPrimitive(false))
        if (!s.learn) put(WORK + "learn", JsonPrimitive(false))
        if (s.resting) put(WORK + "resting", JsonPrimitive(true))
        if (s.noImages) put(WORK + "pictures", JsonPrimitive(false)) else s.imageModel?.let { put(WORK + "pictures", ref(it)) }
        if (s.threadsAuto != usual.threadsAuto || s.threadsAtOnce != usual.threadsAtOnce) put(WORK + "threads", buildJsonObject { put("auto", s.threadsAuto); put("most", s.threadsAtOnce) })
        if (s.quietHours != usual.quietHours) put(WORK + "quiet", s.quietHours?.let { buildJsonObject { put("from", it.from); put("to", it.to) } } ?: JsonPrimitive(false))
        s.browser?.let { put(WORK + "browser", JsonPrimitive(if (it == HERE) me ?: it else it)) }
        if (s.threadModels.isNotEmpty()) put(WORK + "threadModels", buildJsonObject { s.threadModels.toSortedMap().forEach { (project, models) -> put(project, JsonArray(models.map(::ref))) } })
    }

    private fun Settings.working(what: String, value: JsonElement?): Settings {
        val me = host.ownDevice()
        fun ref(it: JsonElement?) = (it as? JsonObject)?.let { o -> ModelRef(o.text("provider") ?: return@let null, o.text("model") ?: return@let null, o.text("device")?.takeIf { at -> at != me }, o.text("effort").orEmpty()) }
        val on = (value as? JsonPrimitive)?.booleanOrNull
        val parts = value as? JsonObject
        fun number(name: String) = (parts?.get(name) as? JsonPrimitive)?.longOrNull?.toInt()
        return when (what) {
            "routine" -> copy(routine = on ?: true)
            "serverTools" -> copy(serverTools = on ?: true)
            "learn" -> copy(learn = on ?: true)
            "resting" -> copy(resting = on ?: false)
            "pictures" -> copy(noImages = on == false, imageModel = ref(value))
            "threads" -> copy(threadsAuto = parts?.text("auto") != "false", threadsAtOnce = (number("most") ?: Settings().threadsAtOnce).coerceIn(1, SwarmController.MOST_THREADS))
            "quiet" -> copy(quietHours = if (on == false) null else number("from")?.let { from -> QuietHours(from.coerceIn(0, 23), (number("to") ?: 7).coerceIn(0, 23)) } ?: QuietHours())
            "browser" -> copy(browser = (value as? JsonPrimitive)?.contentOrNull?.let { if (it == me) HERE else it })
            "threadModels" -> copy(threadModels = parts.orEmpty().mapValues { (_, all) -> (all as? JsonArray).orEmpty().mapNotNull(::ref) }.filterValues { it.isNotEmpty() })
            else -> this
        }
    }

    /** Something that's here under this name, but only for this device. */
    private fun isOnlyHere(s: Settings, name: String): Boolean {
        val id = name.substringAfter('/', "")
        return (name.startsWith(PROVIDER) && s.providers.any { it.id == id && it.onlyHere }) || (name.startsWith(SERVER) && s.servers.any { it.id == id && isThisDevice(it.url) })
    }

    /**
     * Runs [change] with nothing being synced halfway through it. Otherwise a
     * key could be paired with an address it isn't for, or a change taken for
     * one that just came in and never sent. Every synced setting needs this.
     */
    @Synchronized fun <T> whole(change: () -> T): T = change()

    /** Puts what the person changed here into the copy. False if nothing. */
    @Synchronized private fun notice(): Boolean {
        val copy = copy ?: return false
        val key = settingsKey
        val settings = mutable.value.settings
        val mine = mine(settings)
        var sections = copy.sections
        val seen = copy.seen.toMutableMap()
        for (name in mine.keys + copy.seen.keys) {
            val sealed = isSealed(name)
            if (if (sealed) !copy.sealed || key == null else !copy.plain) continue
            // Not gone, only not the person's any more.
            if (name.startsWith(WORK) && !mutable.value.central) continue
            val value = mine[name]
            val print = value?.let(::fingerprint)
            if (print == seen[name]?.print) continue
            if (value == null && isOnlyHere(settings, name)) {
                // Moved to localhost here. The others keep theirs.
                seen[name] = seen.getValue(name).copy(print = null)
                continue
            }
            val type = if (name == THEME) SHARED else SWARM
            val section = HiveSection.with(sections[type] ?: HiveSection.EMPTY, name, now()) { at, by ->
                // Sealed even when it's nothing, or the server could take settings away.
                if (sealed) key!!.seal(value ?: JsonNull, copy.userId, type, name, at, by) else JsonObject(value?.let { mapOf("value" to it) }.orEmpty())
            }
            sections = sections + (type to section)
            seen[name] = Seen(print, mark(HiveSection.entries(section).getValue(name)))
        }
        if (seen == copy.seen) return false
        edit { it.copy(sections = sections, seen = seen) }
        return sections != copy.sections
    }

    /** Makes the server and this device the same. When [prompted] by a change there, it waits its turn before writing. */
    private suspend fun exchange(account: MatrixAccount, prompted: Boolean = false): Unit = busy.withLock {
        var patient = prompted
        while (true) {
            val stored = SECTIONS.associateWith { matrix.get(account, it) ?: HiveSection.EMPTY }
            if (stored.values.any(HiveSection::isNewer)) throw ChatException("Your settings were saved by a newer app. Update Swarm to sync them.")
            val joined = takeIn(account.userId, stored) ?: return@withLock
            host.save()
            val behind = joined.filter { (type, section) -> section != stored[type] && HiveSection.entries(section).isNotEmpty() }
            if (behind.isEmpty()) return@withLock
            if (patient) {
                // Every device sees the same gap. Most find it filled if they don't all jump in at once.
                patient = false
                delay(Random.nextLong(second, 5 * second))
                continue
            }
            behind.forEach { (type, section) ->
                if (section.toString().encodeToByteArray().size > MAX_SECTION) throw ChatException("Your settings are too big to sync. Shorter instructions would help.")
                matrix.put(account, type, section)
            }
            return@withLock
        }
    }

    private class Read(val value: JsonElement?)

    /** What an entry says, or null when it can't be used. A default is a [Read] with no value. */
    private fun read(entry: JsonObject, user: String, type: String, name: String, key: SettingsKey?): Read? {
        // Anyone who can write to the server could put a plain one where a sealed one belongs, or take one out.
        val value = if (isSealed(name)) key?.open(entry, user, type, name) ?: return null else entry["value"]
        return Read(value?.takeIf { it != JsonNull })
    }

    /** What a Swarm from before shared mailboxes, before permissions for each tool, or before providers said which devices have them, may have left out when it read [name]. */
    private fun mayLack(name: String): List<String> {
        if (name.startsWith(PROVIDER)) return mutable.value.settings.providers.firstOrNull { PROVIDER + it.id == name }?.let { listOfNotNull("on".takeIf { _ -> it.on == null }, "was".takeIf { _ -> it.was.isEmpty() }) }.orEmpty()
        val server = (if (name.startsWith(SERVER)) mutable.value.settings.servers.firstOrNull { SERVER + it.id == name } else null) ?: return emptyList()
        return listOfNotNull("mailboxes".takeIf { server.url == Microsoft365.URL && server.mailboxes.isEmpty() }, "parts".takeIf { server.url == Microsoft365.URL && server.parts.isEmpty() }, "rules".takeIf { server.rules == null })
    }

    private fun rules(value: JsonObject): ToolRules? {
        val said = value["rules"] as? JsonObject ?: return null
        // One this version doesn't know is safest as a question.
        fun may(text: String?) = Permission.entries.firstOrNull { it.name == text } ?: Permission.ASK
        val all = may(said.text("all"))
        return ToolRules(all, (said["each"] as? JsonObject).orEmpty().mapValues { may((it.value as? JsonPrimitive)?.content) }.filterValues { it != all })
    }

    /** Joins what the server has into the copy, uses what's new, and gives the result. Null if the person signed out. */
    @Synchronized private fun takeIn(user: String, stored: Map<String, JsonObject>): Map<String, JsonObject>? {
        notice()
        val before = copy?.takeIf { it.userId == user } ?: return null
        val key = settingsKey
        val joined = SECTIONS.associateWith { HiveSection.join(before.sections[it] ?: HiveSection.EMPTY, stored.getValue(it)) }
        val news = LinkedHashMap<String, JsonElement?>()
        val marks = HashMap<String, String>()
        for ((type, section) in joined) for ((name, entry) in HiveSection.entries(section)) {
            if (!isKnown(type, name) || (name.startsWith(WORK) && !mutable.value.central) || (isSealed(name) && key == null)) continue
            val known = before.seen[name]?.entry == mark(entry)
            val lacks = if (known) mayLack(name) else emptyList()
            if (known && lacks.isEmpty()) continue
            val read = read(entry, user, type, name, key) ?: continue
            if (known && lacks.none { (read.value as? JsonObject)?.get(it).let { had -> had is JsonObject || (had is JsonArray && had.isNotEmpty()) } }) continue
            marks[name] = mark(entry)
            if (!isOnlyHere(mutable.value.settings, name)) news[name] = read.value
        }
        val added = HashSet<String>()
        val used = use(news, matching = key != null && !before.sealed, added)
        val settings = mutable.value.settings
        val here = mine(settings).mapValues { fingerprint(it.value) }
        edit { copy ->
            val seen = copy.seen.toMutableMap()
            for ((name, mark) in marks) if (name in used || name !in news) seen[name] = Seen(if (name in added) "" else here[name], mark)
            // The first time, whatever's here and not there gets added next, except what's from another account's days.
            for ((name, print) in here) if (name !in seen && settings.apart[name] == print && (if (isSealed(name)) key != null else true)) seen[name] = Seen(print, "")
            copy.copy(sections = joined, seen = seen, plain = true, sealed = copy.sealed || key != null)
        }
        // After that, so what it changes goes to the account too.
        if (key != null) host.tidy()
        notice()
        return copy?.sections
    }

    /** Changes the settings here. Gives the names of those it could use, and puts those that this device still knew more about in [added]. */
    private fun use(news: Map<String, JsonElement?>, matching: Boolean, added: MutableSet<String>): Set<String> {
        val used = HashSet<String>()
        val providers = ArrayList<Provider>()
        val servers = ArrayList<ToolServer>()
        fun set(change: Settings.() -> Settings) = mutable.update { it.copy(settings = it.settings.change()) }
        // What's gone goes last, as it may have become part of something that's new.
        for ((name, value) in news.entries.sortedBy { it.value == null }) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val id = name.substringAfter('/', "")
            val now = mutable.value.settings
            val done = when {
                name == THEME -> { set { copy(theme = text?.takeIf { it == "light" || it == "dark" }) }; true }
                name == WEB_PAGES -> { set { copy(webPages = (value as? JsonPrimitive)?.booleanOrNull ?: true) }; true }
                name == MEMORY -> { set { copy(memory = (value as? JsonPrimitive)?.booleanOrNull ?: true) }; true }
                name.startsWith(WORK) -> { set { working(id, value) }; true }
                name == INSTRUCTIONS -> { set { copy(instructions = text.orEmpty()) }; true }
                name.startsWith(DEVICE) && value == null -> {
                    val gone = now.known.firstOrNull { cardName(it.id) == name }
                    val me = gone != null && gone.id == host.ownDevice()
                    // At once, or this device would put itself back.
                    if (gone != null) set { copy(known = known.filter { it.id != gone.id }, autoLink = if (me) false else autoLink) }
                    if (me) host.delisted()
                    true
                }
                name.startsWith(DEVICE) -> {
                    val card = (value as? JsonObject)?.let { DeviceCard(it.text("id").orEmpty(), it.text("name").orEmpty().trim().take(60), it.text("ticket").orEmpty()) }
                    if (card == null || cardName(card.id) != name || card.name.isEmpty() || card.ticket.length > 2_000) false else {
                        set { copy(known = known.filter { it.id != card.id } + card) }
                        true
                    }
                }
                name.startsWith(HIDDEN) -> {
                    val names = ((value as? JsonObject)?.get("names") as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
                    val hidden = HiddenModels((value as? JsonObject)?.text("all") == "true", names)
                    set { copy(hiddenModels = if (hidden == HiddenModels()) hiddenModels - id else hiddenModels + (id to hidden)) }
                    true
                }
                value == null -> {
                    // One that's now at localhost was only taken out of the account.
                    if (name.startsWith(PROVIDER)) now.providers.firstOrNull { it.id == id && !it.onlyHere }?.let { host.removeProvider(id) }
                    else now.servers.firstOrNull { it.id == id && !isThisDevice(it.url) }?.let { host.removeServer(id) }
                    true
                }
                value !is JsonObject -> false
                name.startsWith(PROVIDER) -> {
                    fun ids(name: String) = (value[name] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    val here = now.providers.firstOrNull { it.id == id && it.baseUrl == value.text("url") }
                    val at = (value["onAt"] as? JsonObject).orEmpty().mapNotNull { (device, at) -> (at as? JsonPrimitive)?.longOrNull?.let { device to it } }.toMap()
                    // An older Swarm changed something about it, and left these out.
                    var new = Provider(id, value.text("name").orEmpty().trim().take(200), value.text("url").orEmpty(), ids("on") ?: here?.on, ids("was").orEmpty(), at)
                    val said = new
                    if (new.name.isEmpty() || normaliseBaseUrl(new.baseUrl) != new.baseUrl || new.onlyHere) false else {
                        val key = value.text("key")
                        // Added on both before either synced.
                        if (matching && !new.local && now.providers.none { it.id == id }) now.providers.firstOrNull { !it.local && it.baseUrl == new.baseUrl && PROVIDER + it.id !in news && (secrets[it.id] ?: key) == key }?.let { mine ->
                            host.renameProvider(mine.id, id)
                            new = new.copy(was = new.was + mine.was + mine.id)
                        }
                        val old = mutable.value.settings.providers.firstOrNull { it.id == id }
                        val same = old?.baseUrl == new.baseUrl && secrets[id] == key
                        // Two devices may have added themselves at once, and only one of them got to say so.
                        if (old != null && old.baseUrl == new.baseUrl) new = new.withPlaces(old)
                        new = new.copy(was = (new.was + old?.was.orEmpty() - id).distinct().sorted())
                        if (new.on?.toSet() != said.on?.toSet() || new.was.toSet() != said.was.toSet()) added += name
                        // Never the old key with the new address, or the other way round.
                        if (!same) secrets.remove(id)
                        set { copy(providers = if (old == null) this.providers + new else this.providers.map { if (it.id == id) new else it }) }
                        if (key != null) secrets[id] = key
                        // Or this device can get to it only now.
                        val near = { p: Provider? -> p != null && (!p.local || now.me in p.on!!) }
                        if (!same || (near(new) && !near(old))) providers += new
                        true
                    }
                }
                else -> {
                    val client = (value["client"] as? JsonObject)?.let { c -> c.text("id")?.let { OwnClient(it, c.text("tenant")) } }
                    val boxes = try { mailboxes((value["mailboxes"] as? JsonArray).orEmpty().joinToString(" ") { (it as? JsonPrimitive)?.content.orEmpty() }) } catch (_: ChatException) { emptyList() }
                    var new = ToolServer(id = id, name = value.text("name").orEmpty().trim().take(200), url = value.text("url").orEmpty(), asks = value.text("asks") != "false", on = value.text("on") != "false", preset = value.text("preset"), client = client, mailboxes = boxes, parts = (value["parts"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.take(40) }.take(40).toSet()).named()
                    if (new.name.isEmpty() || normaliseServerUrl(new.url) != new.url || isThisDevice(new.url)) false else {
                        val key = value.text("key")
                        // Except here, where the two may be a work and a personal account.
                        if (matching && now.servers.none { it.id == id }) now.servers.firstOrNull { it.url == new.url && new.url != Microsoft365.URL && SERVER + it.id !in news && (secrets[it.id] ?: key) == key }?.let { host.renameServer(it.id, id) }
                        val old = mutable.value.settings.servers.firstOrNull { it.id == id }
                        val same = old?.url == new.url && secrets[id] == key && old.client == new.client
                        if (same) new = new.copy(tools = old.tools)
                        // An older Swarm changed something about it, and left these out. All it can say is that every tool should ask.
                        val kept = old?.rules?.takeIf { old.url == new.url }?.let { if (new.asks && !old.asks) ToolRules(Permission.ASK) else it }
                        (rules(value) ?: kept)?.let { new = new.ruled(it) }
                        if (!same) secrets.remove(id)
                        set { copy(servers = if (old == null) this.servers + new else this.servers.map { if (it.id == id) new else it }) }
                        if (key != null) secrets[id] = key
                        if (!same) servers += new
                        true
                    }
                }
            }
            if (done) used += name
        }
        mutable.update { it.copy(withKey = secrets.keys.toSet()) }
        if (providers.isNotEmpty() || servers.isNotEmpty()) host.arrived(providers, servers)
        return used
    }

    companion object {
        /** Where the secrets are kept, among the API secrets. */
        const val ACCOUNT = "#matrix"
        const val KEY = "#settings-key"

        const val SHARED = "net.hive.settings.shared"
        const val SWARM = "net.hive.settings.swarm"
        const val KEY_TYPE = "net.hive.settings.key"
        /** See [SharedKey]. */
        const val SHARED_KEY = "net.hive.settings.key.devices"
        const val DEFAULT_KEY = "m.secret_storage.default_key"
        private val SECTIONS = listOf(SHARED, SWARM)
        private val WATCHED = SECTIONS + KEY_TYPE + DEFAULT_KEY + SHARED_KEY
        private const val MAX_SECTION = 48 * 1024

        private const val THEME = "theme"
        private const val WEB_PAGES = "webPages"
        private const val MEMORY = "memory"
        private const val INSTRUCTIONS = "instructions"
        const val PROVIDER = "provider/"
        private const val HIDDEN = "hidden/"
        private const val SERVER = "server/"
        private const val DEVICE = "device/"
        private const val WORK = "work/"

        /** Names are readable on the server, and with a device's id anyone could look up where it is. */
        private fun cardName(id: String) = DEVICE + SettingsKey.name("device", id)

        /** Which entry it is, without keeping what's in it. */
        private fun mark(entry: JsonObject) = "${HiveSection.at(entry)} ${HiveSection.by(entry)}"

        private fun HiveCopy.forgetSealed() = copy(sealed = false, seen = seen.filterKeys { !isSealed(it) })

        /** Of the keys that go with settings, and not Swarm's own. */
        fun keysPrint(secrets: Map<String, String>): String = fingerprint(JsonObject(secrets.filterKeys { '#' !in it }.mapValues { JsonPrimitive(it.value) }))

        private fun isSealed(name: String) = name == INSTRUCTIONS || name.startsWith(PROVIDER) || name.startsWith(HIDDEN) || name.startsWith(SERVER) || name.startsWith(DEVICE) || name.startsWith(WORK)

        /** Ids go among this device's own secrets, so they can't be just anything. */
        private val NAMED = Regex("(provider|hidden|server|device|work)/[A-Za-z0-9-]{4,64}")
        private fun isKnown(type: String, name: String) = if (type == SHARED) name == THEME else name == WEB_PAGES || name == MEMORY || name == INSTRUCTIONS || NAMED.matches(name)
    }
}
