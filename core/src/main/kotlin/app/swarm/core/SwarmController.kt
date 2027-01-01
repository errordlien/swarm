package app.swarm.core

import computer.iroh.IrohException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class SwarmState(
    /** What's going on with the sandbox in Docker, while it's being set up or if that failed. */
    val dockerNote: String? = null,
    val dockerBusy: Boolean = false,
    val loaded: Boolean = false,
    val chats: Map<String, Conversation> = emptyMap(),
    /** Null is a new chat that hasn't been sent yet. */
    val openId: String? = null,
    val settings: Settings = Settings(),
    /** Providers with a saved key. The keys themselves never reach the screen. */
    val withKey: Set<String> = emptySet(),
    /** The model picked for a new chat, before its first message. */
    val draftModel: ModelRef? = null,
    /** The folder picked for a new chat. */
    val draftFolder: String? = null,
    /** Where a new chat has to run. See [Conversation.runsOn]. */
    val draftRunsOn: String? = null,
    /** The project being looked at. New chats go in it. */
    val projectId: String? = null,
    /** The coordinator's chat is open, though nothing's been said in it yet. */
    val meeting: Boolean = false,
    /** How many tool servers the person is signing in to in their browser. */
    val signingIn: Int = 0,
    /** Linked devices that answered, or didn't, last time they were tried. */
    val reached: Map<String, Boolean> = emptyMap(),
    /** Whether providers on the home network answered this device, for those that another one could reach instead. */
    val nearby: Map<String, Boolean> = emptyMap(),
    /** This device's code to link another, while one is being shown. */
    val code: String? = null,
    /** A code from another device, waiting for the person to say yes. */
    val invitation: String? = null,
    /** Replies being written for linked devices. */
    val hosting: Int = 0,
    /** How syncing settings through the Matrix account in [Settings.hive] is going. */
    val sync: SyncStatus = SyncStatus(),
    val serverChats: ServerChatsStatus = ServerChatsStatus(),
    /** What the person's Honeycomb can do for models. */
    val offers: Offers = Offers(),
    val trust: DeviceTrustStatus = DeviceTrustStatus(),
    /** Goes up when a file that was still missing has come, so the screen looks again. */
    val arrived: Int = 0,
    /** Something to tell the person once. */
    val alert: String? = null,
) {
    val open: Conversation? get() = openId?.let(chats::get)
    /** The model that was picked, and where that last was. See [model] for where it is now. */
    val picked: ModelRef? get() = open?.model ?: draftModel ?: settings.model
    /** The one device this chat may run on, or [HERE], or null if any will do. */
    val tied: String? get() = open.let { chat -> if (chat != null) chat.tied else draftRunsOn ?: draftFolder?.let { picked?.device ?: HERE } }
    /** What the next reply comes from, and where. */
    val model: ModelRef? get() = usable(picked, tied)
    /** Why that wouldn't work now, if there's a reason to think so. */
    val obstacle: String? get() = obstacle(picked, tied)
    /** Deleting something here deletes it on other devices as well. */
    val synced: Boolean get() = settings.devices.any { it.chats } || settings.hive?.chats == true

    /** Whether chats are the same here and on [device] through the person's server, so it makes no difference if the two swap them as well. */
    fun sharesThroughServer(device: Device): Boolean = device.chatsInAccount && serverChats.state == ServerChatsState.ON

    /** Whether models here can search the web. On another device, that's up to what it has. */
    val searches: Boolean get() = model?.device != null || (offers.search && settings.serverTools) || settings.servers.any { it.on && it.preset in SEARCHERS && (it.tools.isEmpty() || it.offered.isNotEmpty()) }

    /** The linked device the picked model runs on, or null for this one. */
    val device: Device? get() = model?.device?.let { id -> settings.devices.firstOrNull { it.id == id } }
    val folder: String? get() = if (openId == null) draftFolder else open?.let { allowed(it.folder, it.tied?.takeIf { place -> place != HERE }) }

    /** [folder], if the AI may work there. A chat from a linked device can name one that nobody allowed. */
    fun allowed(folder: String?, device: String?): String? = folder?.takeIf {
        if (device == null) it in settings.pickedFolders.orEmpty() || it in settings.sharedFolders
        else settings.devices.any { d -> d.id == device && it in d.folders }
    }

    val notes: List<Note> get() = settings.notes.filter { !it.deleted }.sortedBy { it.changedAt }
    /** Projects and channels. */
    internal val all: List<Project> get() = settings.projects.filter { !it.deleted }
    val projects: List<Project> get() = all.filter { !it.isChannel }.sortedBy { it.name.lowercase() }
    /** The main one first. It's there even before it's been used. */
    val channels: List<Project> get() = all.filter { it.isChannel }.let { some -> listOf(some.firstOrNull { it.id == MAIN_CHANNEL.id } ?: MAIN_CHANNEL) + some.filter { it.id != MAIN_CHANNEL.id }.sortedBy { it.name.lowercase() } }
    /** Reports the person hasn't seen on this device. */
    fun unread(project: Project): Int = coordinator(project.id)?.let { chat -> val seen = settings.seen[project.id] ?: 0; chat.messages.count { it.fromWatch && it.createdAt > seen } } ?: 0
    /** The watch a chat is the workplace of. */
    fun watch(chat: Conversation): Watch? = if (chat.isWatch) project(chat.projectId)?.watching?.firstOrNull { it.chatId == chat.id } else null
    /** Projects as the sidebar shows them: the ones in no group first, under "". "work" and "Work" are the same group. */
    val groups: List<ProjectGroup> get() = projects.groupBy { it.group.lowercase() }.toSortedMap().map { (key, all) -> ProjectGroup(if (key.isEmpty()) "" else all.minOf { it.group }, all) }
    /** The project on screen, if any. */
    val project: Project? get() = project(projectId)
    fun project(id: String?): Project? = id?.let { all.firstOrNull { p -> p.id == it } }
    /** What a thread, or its project's coordinator, is up to. */
    fun threadState(chat: Conversation): ThreadState {
        val leaf = chat.messages.firstOrNull { it.state == MessageState.STREAMING } ?: chat.leafId?.let { id -> chat.messages.firstOrNull { it.id == id } }
        // A report comes by itself, and says nothing about how the chat was going.
        val last = if (leaf?.fromWatch == true) chat.path().lastOrNull { !it.fromWatch } ?: return ThreadState.DONE else leaf
        return when {
            last?.state == MessageState.STREAMING -> if (last.steps.lastOrNull()?.calls.orEmpty().any { it.asking }) ThreadState.NEEDS_YOU else ThreadState.WORKING
            // Empty, with nothing for it here: another device has it queued.
            last == null || settings.mail.any { it.to == chat.id } -> ThreadState.QUEUED
            // Stopped before it was answered.
            last.role == Role.USER -> ThreadState.STOPPED
            last.state == MessageState.FAILED -> ThreadState.FAILED
            last.state == MessageState.STOPPED -> ThreadState.STOPPED
            else -> ThreadState.DONE
        }
    }
    /** A project's threads, newest first. */
    fun threads(projectId: String): List<Conversation> = chats.values.filter { it.projectId == projectId && it.isThread }.sortedByDescending { it.createdAt }
    /** Whether [ref] runs on somebody's own hardware, which usually does one thing at a time. A device that doesn't say counts as that. */
    fun atHome(ref: ModelRef): Boolean = if (ref.device == null) settings.providers.firstOrNull { it.id == ref.providerId }?.home == true
        else settings.devices.firstOrNull { it.id == ref.device }?.offers?.firstOrNull { it.providerId == ref.providerId }?.home != false
    /** Whether [thread] can start, beside the ones that are working. */
    internal fun hasRoom(thread: Conversation): Boolean {
        val working = chats.values.filter { it.isThread && it.busy }
        if (working.size >= settings.threadsAtOnce) return false
        val model = modelOf(thread)
        return !settings.threadsAuto || model == null || !atHome(model) || working.none { modelOf(it)?.let { m -> m.device == model.device && m.providerId == model.providerId } == true }
    }
    /** Part of a project that still exists, as its coordinator or a thread. */
    fun onTeam(chat: Conversation): Boolean = (chat.isThread || chat.isCoordinator) && project(chat.projectId) != null
    fun coordinator(projectId: String): Conversation? = chats[coordinatorOf(projectId)]?.takeIf { it.projectId == projectId }
    /** What's waiting for a chat to be free, oldest first. */
    fun mailFor(chatId: String?): List<Mail> = settings.mail.filter { it.to == chatId }
    /** The coordinator has news from its threads, but the person stopped it, or it has had enough turns for now. */
    fun waitsForPerson(chat: Conversation): Boolean = chat.isCoordinator && !chat.busy && mailFor(chat.id).isNotEmpty() && chat.path().let { path ->
        path.lastOrNull { !it.fromWatch }?.let { it.state == MessageState.STOPPED && it.notice == STOPPED } == true ||
            path.takeLastWhile { it.role != Role.USER || it.fromTeam }.count { it.role == Role.ASSISTANT } >= MAX_ROUNDS
    }
    /** Something here will carry on by itself, even if nothing is being written this very moment. */
    val working: Boolean get() = chats.values.any { it.busy } || settings.mail.any { m -> chats[m.to]?.let { onTeam(it) && !waitsForPerson(it) } == true }

    /** Chats in the project on screen, or all of them. */
    val list: List<Conversation> get() = project.let { p -> chats.values.filter { !it.isWatch && (p == null || it.projectId == p.id) } }.sortedByDescending { it.updatedAt }
    val replying: Boolean get() = open?.messages?.any { it.state == MessageState.STREAMING } == true
}

/** Everything the screens can do. Safe to call from the main thread. */
class SwarmController(
    private val store: ChatStore,
    private val secrets: SecretStore,
    private val scope: CoroutineScope,
    private val client: ChatClient = ChatClient(),
    private val now: () -> Long = System::currentTimeMillis,
    /** Makes the tools for working in a folder, on devices where that's possible. */
    private val computer: ((File) -> List<Tool>)? = null,
    /** What linked devices call this one until the person names it. */
    private val usualName: String = "This device",
    private val network: Network = Network.Everywhere,
    /** Which folders this device can hold for projects. None unless it's set. */
    private val places: FolderPlaces? = null,
    /** Shorter in tests. */
    private val second: Long = 1_000,
    /** More tools, for the chat with this id. */
    tools: (String) -> List<Tool> = { emptyList() },
    /** What was allowed for good in a chat, where that should outlast this run. */
    allowed: MutableSet<List<String>> = ConcurrentHashMap.newKeySet(),
    /** Where browsers come back to after signing in, if that isn't a port on this device. */
    door: suspend () -> Door = { BrowserReturn.open() },
    /** Whether chats can be kept on the person's own server, and fetched from there. */
    private val keepsChats: Boolean = true,
    private val pdf: PdfTools? = null,
    /** Where code runs and searches go, if that isn't the Honeycomb of the account signed in here. */
    helper: (suspend () -> Helper?)? = null,
    /** Runs code on this device, where that's possible. */
    private val localCode: LocalCode? = null,
    /** Runs code in Docker on this computer. */
    private val docker: DockerCode? = null,
    /** Whether the only image model there is may be used without being picked. Not where nobody can turn it off. */
    picksImages: Boolean = true,
    /** Whether watches can run here. */
    private val runsWatches: Boolean = false,
    /** Set where there's no screen to follow them on. */
    private val watchKeeper: WatchKeeper? = null,
    /** Whether finished chats are read here for notes that were missed. */
    private val catchesUp: Boolean = false,
) {
    private val mutable = MutableStateFlow(SwarmState())
    val state: StateFlow<SwarmState> = mutable.asStateFlow()

    private val keys = ConcurrentHashMap<String, String>()
    private val replies = ConcurrentHashMap<String, Job>()
    private val unsaved: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val disk = Mutex()
    /** Starting replies happens one at a time, as threads finish on their own time. */
    private val starting = Any()

    private val signIn = SignIn(baseHttp, { id -> keys[id + SIGN_IN]?.let { runCatching { Json.decodeFromString<Tokens>(it) }.getOrNull() } }, ::keepTokens, now, door)
    private val serverTools = ServerTools(baseHttp, helper ?: { account.helper() }, now) { offers -> mutable.update { it.copy(offer

[114562 characters left out]

 return@launch
            trust.phoneNotified(id)
            if (!again && trust.unanswered(id)) askAgain()
        }
    }
    suspend fun acceptCheck() = checking { trust.accept() }
    suspend fun confirmCheck() = checking { trust.confirm() }

    /** Stops the check. [different]: the emoji weren't the same. */
    suspend fun leaveCheck(different: Boolean = false) = checking { trust.leave(different) }

    private suspend fun checking(work: suspend () -> Unit) {
        try { work() } catch (e: ChatException) { alert(e.message!!) }
    }

    /** Stops syncing. The settings stay here as they are. */
    fun signOutOfMatrix() {
        // It saves the keys, and there are none here to save.
        if (keysUnreadable) { alert("Your saved keys couldn't be read, so signing out now would lose them. Restart Swarm first."); return }
        links.leaving = true
        scope.launch { try { account.signOut() } finally { links.leaving = false } }
    }

    /** Keeps chats, projects and memory on the person's server too, encrypted. What's there already stays when it's turned off. */
    fun keepChatsOnServer(on: Boolean) {
        serverChats.turnOn(on)
        saveSettings()
    }

    fun setTheme(theme: String?) {
        account.whole { mutable.update { it.copy(settings = it.settings.copy(theme = theme)) } }
        saveSettings()
    }

    private inner class Synced : SettingsSync.Host {
        override suspend fun save() {
            writeKeys()
            writeSettings()
        }

        override fun ownDevice() = links.own()
        override fun delisted() { alert("Another of your devices removed this one from your account's devices, so it no longer links by itself. You can turn that on again in Settings.") }

        override fun removeProvider(id: String) = this@SwarmController.removeProvider(id)
        override fun removeServer(id: String) = this@SwarmController.removeServer(id)

        override fun renameProvider(id: String, to: String) {
            keys.remove(id)?.let { keys[to] = it }
            fun ModelRef.renamed() = if (device == null && providerId == id) copy(providerId = to) else this
            var moved = emptyList<String>()
            mutable.update { s ->
                val chats = s.chats.values.filter { it.model?.let { m -> m.renamed() != m } == true }.map { it.copy(model = it.model!!.renamed(), changedAt = maxOf(now(), it.changed + 1)) }
                moved = chats.map { it.id }
                s.copy(
                    chats = s.chats + chats.associateBy { it.id }, draftModel = s.draftModel?.renamed(),
                    settings = s.settings.copy(
                        providers = s.settings.providers.map { if (it.id == id) it.copy(id = to) else it }, model = s.settings.model?.renamed(),
                        models = s.settings.models.mapKeys { if (it.key == id) to else it.key },
                    ),
                )
            }
            unsaved += moved
            scope.launch { moved.forEach { save(it) } }
            links.changed()
        }

        override fun renameServer(id: String, to: String) {
            for (kind in listOf("", SIGN_IN)) keys.remove(id + kind)?.let { keys[to + kind] = it }
            engine.forget(id)
            mutable.update { s -> s.copy(settings = s.settings.copy(servers = s.settings.servers.map { if (it.id == id) it.copy(id = to) else it })) }
        }

        override fun arrived(providers: List<Provider>, servers: List<ToolServer>) {
            // If one doesn't answer, Settings shows that it has nothing yet.
            providers.forEach { provider ->
                scope.launch { try { refreshModels(provider) } catch (_: ChatException) { } }
            }
            servers.forEach { server ->
                engine.forget(server.id)
                scope.launch { try { refreshTools(server) } catch (_: ChatException) { } }
            }
        }
    }

    /** Asks [server] again what tools it has. */
    suspend fun refreshTools(server: ToolServer) {
        val tools = engine.open(server, keys[server.id] ?: signIn.access(server))
        mutable.update { s -> s.copy(settings = s.settings.copy(servers = s.settings.servers.map { if (it.id == server.id && it.url == server.url) it.copy(tools = tools) else it })) }
        saveSettings()
    }

    /** Sets what [tools] of a server may do, or all it has and ever adds. */
    fun permit(id: String, permission: Permission, tools: Collection<String>? = null) {
        account.whole { mutable.update { s -> s.copy(settings = s.settings.copy(servers = s.settings.servers.map { if (it.id == id) it.permit(permission, tools) else it })) } }
        saveSettings()
    }

    fun switchServer(id: String, on: Boolean) {
        account.whole { mutable.update { s -> s.copy(settings = s.settings.copy(servers = s.settings.servers.map { if (it.id == id) it.copy(on = on) else it })) } }
        saveSettings()
    }

    fun removeServer(id: String) {
        engine.forget(id)
        scope.launch { signIn.replace(id, null)?.let { signIn.revoke(it) } }
        account.whole {
            keys.remove(id)
            mutable.update { s -> s.copy(settings = s.settings.copy(servers = s.settings.servers.filter { it.id != id }), withKey = keys.keys.toSet()) }
        }
        scope.launch { saveKeys() }
        saveSettings()
    }

    fun allowWebPages(on: Boolean) {
        account.whole { mutable.update { it.copy(settings = it.settings.copy(webPages = on)) } }
        saveSettings()
    }

    /** The model that makes pictures, on this device, or null to turn that off. */
    fun pickImageModel(ref: ModelRef?) {
        mutable.update { it.copy(settings = it.settings.copy(imageModel = ref, noImages = ref == null)) }
        saveSettings()
    }

    /** What there is to pick from at a provider. If it can't be asked now, what it had last time. */
    suspend fun pictureModels(provider: Provider): PictureModels = try {
        client.pictureModels(provider, keys[provider.id])
    } catch (e: ChatException) {
        val (known, others) = state.value.settings.models[provider.id].orEmpty().partition(::makesPictures)
        PictureModels(known, others, e.message)
    }

    fun useServerTools(on: Boolean) {
        mutable.update { it.copy(settings = it.settings.copy(serverTools = on)) }
        saveSettings()
    }

    /** Whether this device can run code by itself. */
    val runsCode: Boolean get() = localCode != null

    fun runCodeHere(on: Boolean) {
        mutable.update { it.copy(settings = it.settings.copy(localCode = on)) }
        saveSettings()
    }

    /** Whether this device could run code in Docker. */
    val runsDocker: Boolean get() = docker != null

    private fun ownBox(): DockerCode? = docker?.takeIf { state.value.settings.run { dockerCode && dockerTried == it.version } }

    /** The sandbox to use when the server's can't be: here, or else on a linked computer. */
    private suspend fun nearBox(): NearBox? {
        val all = Offers(code = true, office = true, powershell = true, internet = true)
        ownBox()?.takeIf { it.ready() }?.let { return NearBox(all, it::run) }
        val there = state.value.run { settings.devices.firstOrNull { it.sandbox && reached[it.id] == true && links.runsCode(it.id) } } ?: return null
        return NearBox(all) { job, session -> links.code(there.id, job, session) }
    }

    private var preparing: Job? = null

    /** Turns the sandbox in Docker on, once it's here and turned out to be closed off, or off. */
    @Synchronized
    fun useDocker(on: Boolean) {
        val docker = docker ?: return
        preparing?.cancel()
        // Not used while it's tried out again. The name of an older one stays, so it's clear that the chat is waiting for it.
        mutable.update { it.copy(settings = it.settings.copy(dockerCode = on, dockerTried = it.settings.dockerTried.takeIf { tried -> tried != docker.version }), dockerNote = null, dockerBusy = on) }
        saveSettings()
        if (!on) {
            scope.launch(Dispatchers.IO) { host.stopCode(); docker.forget(all = true) }
            return links.refresh()
        }
        preparing = scope.launch {
            val me = coroutineContext[Job]
            fun mine(change: (SwarmState) -> SwarmState) = mutable.update { if (me?.isActive == true) change(it) else it }
            while (true) {
                try {
                    docker.prepare(state.value.settings.dockerTried) { note -> mine { it.copy(dockerNote = note) } }
                    mine { it.copy(settings = it.settings.copy(dockerTried = docker.version), dockerNote = null, dockerBusy = false) }
                    break
                } catch (e: DockerCode.UnsafeException) {
                    mine { it.copy(settings = it.settings.copy(dockerCode = false), dockerNote = e.message, dockerBusy = false) }
                    break
                } catch (e: ChatException) {
                    // Often Docker just hasn't started yet.
                    mine { it.copy(dockerNote = "${e.message} Swarm tries again every two minutes.", dockerBusy = false) }
                    delay(2 * 60_000)
                }
            }
            saveSettings()
            links.refresh()
        }
    }

    /** Asks the person's Honeycomb what it can do. */
    fun checkOffers() { scope.launch { serverTools.offers(fresh = true) } }

    /** Stops any replies and saves everything, before the app closes. */
    suspend fun close() {
        closing = true
        val running = replies.values.toList()
        val chats = replies.keys.toList()
        running.forEach { it.cancelAndJoin() }
        chats.forEach { save(it) }
        writeSettings()
        preparing?.cancelAndJoin()
        host.stop()
        docker?.forget(all = true)
        // Anything queued before this has had its turn once the last write is done.
        unsaved.toList().forEach { save(it) }
        links.stop()
        serverChats.finish()
    }

    fun dismissAlert() = mutable.update { it.copy(alert = null) }

    private fun alert(text: String): Boolean {
        mutable.update { it.copy(alert = text) }
        return false
    }

    // Saving. Each writes whatever is current when its turn comes, so order can't matter.

    private fun change(id: String, edit: (Conversation) -> Conversation) {
        mutable.update { s -> s.chats[id]?.let { s.copy(chats = s.chats + (id to edit(it).copy(changedAt = maxOf(now(), it.changed + 1)))) } ?: s }
        unsaved += id
        scope.launch { save(id) }
        links.changed()
    }

    private suspend fun save(id: String) = guarded {
        unsaved -= id
        state.value.chats[id]?.let(store::saveChat)
    }

    /** Makes the disk match, for a chat that may be gone. */
    private suspend fun keep(id: String) = guarded { state.value.chats[id]?.let(store::saveChat) ?: store.deleteChat(id) }

    private fun saveSettings() {
        scope.launch { writeSettings() }
        account.poke()
    }

    // Until they've been read, what's here is empty, and closing straight after opening would lose them.
    private suspend fun writeSettings() = guarded { if (state.value.loaded) store.saveSettings(state.value.settings.copy(keysPrint = SettingsSync.keysPrint(keys))) }

    private suspend fun saveKeys() {
        writeKeys()
        account.poke()
    }

    private suspend fun writeKeys() = guarded { if (state.value.loaded) secrets.write(Json.encodeToString(KEYS, keys.toMap())) }

    private suspend fun guarded(write: () -> Unit) = withContext(Dispatchers.IO) {
        disk.withLock {
            runCatching(write).onFailure { alert("Couldn't save to this device: ${it.message}") }
        }
        Unit
    }

    companion object {
        private val KEYS = MapSerializer(String.serializer(), String.serializer())
        const val MAX_TOOLS = Engine.MAX_TOOLS
        /** About 15,000 tokens, which fits most local models. */
        private const val MAX_RECENT = 60_000
        private const val MAX_RECENT_MESSAGES = 60
        private const val MAX_IMAGE = 20 * 1024 * 1024
        internal const val MAX_TEXT = 1024 * 1024
        private const val MAX_PROJECT = 2 * 1024 * 1024
        /** Files and pictures that code on a linked computer made, as base64. */
        private const val MAX_RAN = 64 * 1024 * 64
        /** Nothing bigger than 24 MB together. */
        const val MAX_FILE = MAX_IMAGE.toLong()

        /** Where this device keeps its own secret, among the API keys. */
        private const val DEVICE_KEY = "#device"
        /** After a tool server's id: what signing in to it gave. */
        const val SIGN_IN = "#sign-in"
        private const val STRANGER = "That device doesn't know this one. Link them again."
        const val COORDINATOR = "Coordinator"
        const val MOST_THREADS = 20
        private const val REPEATED_MS = 60_000L
        /** Threads a coordinator is told about. */
        private const val MAX_LISTED = 40
        private const val SAVE_MS = 3_000L
        private const val WATCH_PACE_MS = 15_000L
        /** Runs of a watch to look back at. */
        private const val RUNS_KEPT = 10
        private const val NEWS_MS = 24 * 3_600_000L
        private const val SYNC_PAUSE_MS = 500L
        private const val INVITE_MS = 10 * 60 * 1000L

        /** The ticket and secret in a code, if it is one. */
        internal fun readCode(code: String)? =
            Regex("swarm://link\\?t=([a-z0-9]{20,2000})&s=([0-9a-f]{32})").matchEntire(code.trim())?.destructured?.let { (t, s) -> t to s }

        internal fun titleFor(text: String, attachments: List<Attachment>): String {
            val line = text.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: attachments.firstOrNull()?.name ?: "New chat"
            if (line.length <= 60) return line
            return line.take(60).substringBeforeLast(' ').trimEnd(',', '.', ' ') + "…"
        }

        /** Going by the bytes, not the name. These four what vision models accept. */
        internal fun imageType(b: ByteArray): String? {
            fun at(i: Int, s: String) = b.size >= i + s.length && b.indices.all { b[i + it] == s[it].code.toByte() }
            return when {
                b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
                at(1, "PNG\r\n") -> "image/png"
                at(0, "GIF8") -> "image/gif"
                at(0, "RIFF") && at(8, "WEBP") -> "image/webp"
                else -> null
            }
        }

        /** Also what a file with a password might look like. */
        private fun isOldOffice(b: ByteArray) = b.size > 8 && b[0] == 0xD0.toByte() && b[1] == 0xCF.toByte() && b[2] == 0x11.toByte() && b[3] == 0xE0.toByte()

        internal fun isText(bytes: ByteArray): Boolean = bytes.none { it == 0.toByte() } &&
            runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.isSuccess
    }

    /** Starts a new global coordinator session. */
    fun startMeeting() {
        mutable.update { it.copy(meeting = true, openId = "meeting") }
    }
}
