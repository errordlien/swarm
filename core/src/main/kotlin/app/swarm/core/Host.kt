package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Does work for the person's other devices. A handed-over reply runs here from
 * start to finish, with this device's keys, tools and folders, and carries on
 * if the device that asked goes away.
 */
internal class Host(
    private val scope: CoroutineScope,
    private val store: ChatStore,
    private val engine: Engine,
    private val settings: () -> Settings,
    private val key: (String) -> String?,
    private val folders: LinkedFolders,
    /** Whether a linked device may work in folders here. */
    private val trusted: (String) -> Boolean,
    /** Whether this device runs watches. */
    private val watches: Boolean,
    /** Whether this is an assistant on a server. */
    private val server: Boolean,
    /** See [Told.Hi.chatsIn]. */
    private val chatsIn: () -> String?,
    /** The sandbox here, if there is one and it's on. */
    private val box: () -> DockerCode?,
    /** The browser on this computer, if linked devices may use it. */
    private val browser: () -> PcBrowser?,
    private val hold: (String, Boolean) -> Unit,
    client: ChatClient,
    /** Whether it does the work of the chats it shares. */
    private val home: Boolean,
    /** How many replies are being written for other devices. */
    private val onBusy: (Int) -> Unit,
    /** Whether a linked device may use the network here. Only the server that does the work. */
    private val onNetwork: (String) -> Boolean,
) {
    private class Running(val device: String, val chatId: String, val folder: String?, /** Whether it can use any folder here. */ val inFolders: Boolean, val now: MutableStateFlow<Message>, val job: Job)
    /** Lines to the browser here, by which device has them. */
    private val browsing = ConcurrentHashMap<Job, String>()
    /** Tools of this device at work for another, by which one. */
    private val lending = ConcurrentHashMap<Job, String>()
    /** Runs of code for other devices. */
    private val coding: MutableSet<Job> = ConcurrentHashMap.newKeySet()
    private val running = ConcurrentHashMap<String, Running>()
    internal val lender: Lender = Lender(client, engine, settings, key, { device, id -> if (trusted(device)) folders.forCommands(id) else null }, { device -> if (onNetwork(device)) Networks.here() else null }, ::busy)
    /** Replies told to stop, in case that got here before the reply itself. */
    private val stopped: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    fun hi(name: String, device: String): Told.Hi {
        val settings = settings()
        return Told.Hi(name, settings.offers, if (trusted(device)) settings.sharedFolders else emptyList(), threads = true, projectFolders = true, watches = watches, server = server, channels = true, chatsIn = chatsIn(), sandbox = box() != null, docs = true, skills = true, browser = trusted(device) && browser() != null, lends = true, home = home, coding = CODING, tells = home)
    }

    suspend fun serve(device: String, ask: Ask, wire: Wire) {
        when (ask) {
            is Ask.Run -> run(device, ask, wire)
            is Ask.Follow -> mine(device, ask.messageId)?.let { follow(it, wire) } ?: wire.send(GONE)
            is Ask.Reply -> mine(device, ask.messageId)?.let { engine.answer(ask.messageId, ask.step, ask.call, ask.answer, ask.filled); wire.send(Told.Ok) } ?: wire.send(GONE)
            is Ask.Stop -> { stopped += device to ask.messageId; mine(device, ask.messageId)?.job?.cancel(); wire.send(Told.Ok) }
            is Ask.Made -> {
                val file = mine(device, ask.messageId)?.now?.value?.files?.firstOrNull { it.id == ask.id }
                val bytes = file?.let { withContext(Dispatchers.IO) { store.readFile(it.id) } } ?: return wire.send(GONE)
                wire.send(Told.Ok)
                wire.send(bytes)
            }
            is Ask.Code -> code(ask, wire)
            is Ask.Browse -> browse(device, wire)
            is Ask.Hold -> mine(device, ask.messageId)?.let { hold("$device/${it.chatId}", ask.on); wire.send(Told.Ok) } ?: wire.send(GONE)
            is Ask.Ready -> wire.send(if (box()?.ready() == true) Told.Ok else Told.No(NO_BOX))
            is Ask.Hello, is Ask.Pair, is Ask.Compare, is Ask.Buried, is Ask.File, is Ask.Work, is Ask.Do, is Ask.Live, is Ask.Panel, is Ask.News, is Ask.Phone, is Ask.Settle, is Ask.Settings, is Ask.SignIns, is Ask.Vault, is Ask.Repositories, is Ask.Filled -> Unit
            is Ask.Service -> if (trusted(device)) lending(device) { lender.service(ask.ask, wire) } else wire.send(Told.No(NO_FOLDERS))
            is Ask.Chat -> lender.chat(ask, wire)
            is Ask.Room -> lender.room(ask, wire)
            is Ask.Kit -> if (trusted(device)) lender.kit(device, ask, wire) else wire.send(Told.No(NO_FOLDERS))
            is Ask.Look -> if (trusted(device)) lender.look(device, ask, wire) else wire.send(Told.No(NO_FOLDERS))
            is Ask.Use -> if (trusted(device)) lending(device) { lender.use(device, ask, wire) } else wire.send(Told.No(NO_FOLDERS))
            is Ask.Shell -> if (trusted(device)) lending(device) { lender.shell(device, ask, wire) } else wire.send(Told.No(NO_FOLDERS))
            is Ask.Reach -> if (onNetwork(device)) lending(device) { Networks.serve(ask, wire) } else wire.send(Told.No("That device doesn't let this one on its network."))
            is Ask.Folder -> if (trusted(device)) folders.serve(ask, wire) else wire.send(Told.No(NO_FOLDERS))
        }
    }

    /** Until the device that asked may not use this one any more. */
    private suspend fun lending(device: String, work: suspend () -> Unit) = coroutineScope {
        val me = coroutineContext.job
        lending[me] = device
        me.invokeOnCompletion { lending -= me }
        work()
    }

    /** Stops if the device that asked is gone, as then saying so fails. */
    private suspend fun code(ask: Ask.Code, wire: Wire) = coroutineScope {
        val sites = Sites.of(JsonObject(mapOf("sites" to JsonArray(ask.sites.map(::JsonPrimitive)))))
        val box = box() ?: return@coroutineScope wire.send(Told.No(NO_BOX))
        if (sites == null || ask.names.size > MAX_SENT_FILES || ask.names.distinct().size < ask.names.size) return@coroutineScope wire.send(Told.No("That isn't something the sandbox can run."))
        val me = coroutineContext.job
        coding += me
        me.invokeOnCompletion { coding -= me }
        val saying = launch { while (true) { delay(10_000); wire.send(Told.Ok) } }
        var room = MAX_SENT.toInt()
        val files = ask.names.associateWith { wire.read(room).also { bytes -> room -= bytes.size } }
        val answer = box.run(CodeJob(ask.language, ask.code, ask.seconds.coerceIn(1, if (sites.isEmpty()) 300 else 900), files, ask.look, sites), ask.session)
        saying.cancelAndJoin()
        wire.send(Told.Ran)
        wire.send(answer.toString().encodeToByteArray())
    }

    /** Joins a linked device to the browser here, until either is gone or it's no longer allowed. */
    private suspend fun browse(device: String, wire: Wire) = coroutineScope {
        val browser = browser()?.takeIf { trusted(device) } ?: return@coroutineScope wire.send(Told.No(NO_BROWSER))
        val line = browser.connect()
        val me = coroutineContext.job
        browsing[me] = device
        me.invokeOnCompletion { browsing -= me; line.close() }
        wire.send(Told.Ok)
        val out = Channel<String>(Channel.UNLIMITED)
        launch { for (text in out) wire.send(text.encodeToByteArray()) }
        launch { line.listen { out.trySend(it) }; throw BrowserGoneException() }
        while (true) {
            val text = wire.read(MAX_SAID).decodeToString()
            val said = parse(text) as? JsonObject ?: continue
            if (said.text("method") == AT_HOME) launch {
                val home = PublicOnly.hides(said.inner("params").text("host").orEmpty())
                out.trySend(JsonObject(mapOf("id" to said.getValue("id"), "result" to JsonObject(mapOf("home" to JsonPrimitive(home))))).toString())
            } else if (mayAsk(said)) line.send(text)
            else out.trySend(JsonObject(mapOf("id" to (said["id"] ?: continue), "error" to JsonObject(mapOf("message" to JsonPrimitive("Not allowed"))))).toString())
        }
    }

    private fun mine(device: String, messageId: String) = running[messageId]?.takeIf { it.device == device }

    private suspend fun run(device: String, ask: Ask.Run, wire: Wire) {
        val id = ask.blank.id
        // Asked twice, because the first answer got lost on the way.
        mine(device, id)?.let { return follow(it, wire) }
        if (running.containsKey(id)) return wire.send(GONE)
        val settings = settings()
        val provider = settings.provider(ask.model.providerId)
            ?: return wire.send(Told.No("That model isn't set up on this device any more."))
        fun barred() = !trusted(device) && (ask.folder != null || ask.folders.any { it.id in settings().held })
        if (barred()) return wire.send(Told.No(NO_FOLDERS))
        if (ask.folder != null && ask.folder !in settings.sharedFolders) {
            return wire.send(Told.No("Linked devices aren't allowed to work in ${ask.folder}."))
        }
        val docs = ask.docs.flatMap { h -> h.docs.filter { it.file !in h.missing } }.map { Attachment(it.file, it.name, "text/markdown", it.size, AttachmentKind.TEXT) }
        val files = (ask.history.flatMap { it.files } + docs).distinctBy { it.id }
        val missing = files.filter { store.readFile(it.id) == null }
        wire.send(Told.Need(missing.map { it.id }))
        missing.forEach { file ->
            val bytes = wire.read(SwarmController.MAX_FILE.toInt())
            if (store.addFile(file.name, file.mime, bytes, file.kind).id != file.id) return wire.send(Told.No("\"${file.name}\" was damaged on the way."))
        }
        // It mustn't reach through this device what others only let this one use. Its own way there still works.
        val linked = if (trusted(device)) ask.folders else ask.folders.map { f -> f.copy(on = f.on.filterKeys { it == device }) }
        val now = MutableStateFlow(ask.blank)
        val work = Work("$device/${ask.chatId}", ask.folder, ask.blank, provider, key(provider.id), ask.model, ask.history, ask.instructions, ask.notes, ask.files, team = ask.team, folders = folders.mounts(linked, device), repos = ask.repos.mapNotNull(::repositoryIn).take(Project.MOST_COPIES),
            docs = ask.docs.map { h -> DocShelf(h.project, { h.docs }, { withContext(Dispatchers.IO) { store.readFile(it) } }, live = false) }, docsOnlyRead = ask.docsOnlyRead, skills = ask.skills, browser = trusted(device), secrets = trusted(device), web = ask.web, desk = ask.desk)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(LONGEST_MS) { engine.reply(work, checkpoint = {}) {
                // Only the person who asked can stop it without anyone wondering why.
                now.value = if (it.notice == STOPPED && device to id !in stopped) it.copy(notice = "This was stopped on the device it ran on, before it finished.") else it
            } }
        }
        val mine = Running(device, ask.chatId, ask.folder, ask.folder != null || linked.isNotEmpty(), now, job)
        running.putIfAbsent(id, mine)?.let { return if (it.device == device) follow(it, wire) else wire.send(GONE) }
        // Either could have changed while the files were arriving.
        if (device to id in stopped || barred() || (ask.folder != null && ask.folder !in settings().sharedFolders)) job.cancel()
        busy()
        job.invokeOnCompletion {
            // Stopped before it even began.
            if (now.value.state == MessageState.STREAMING) now.value = now.value.stopped(STOPPED)
            busy()
            // In case the device that had it wait went away.
            hold(work.chatId, false)
            // Kept a while, for a device that dropped off and comes back for it.
            scope.launch { delay(KEEP_MS); running.remove(id, mine) }
        }
        job.start()
        follow(mine, wire)
    }

    /** One at a time, so an older count can't land on top of a newer one. */
    @Synchronized
    private fun busy() { onBusy(running.values.count { it.job.isActive || it.now.value.state == MessageState.STREAMING } + lender.busy) }

    private suspend fun follow(it: Running, wire: Wire) {
        var sent: Message? = null
        it.now.transformWhile { message -> emit(message); message.state == MessageState.STREAMING }.collect { message ->
            val before = sent
            sent = message
            if (before != null && message.text.startsWith(before.text) && message.reasoning.startsWith(before.reasoning) &&
                message.copy(text = before.text, reasoning = before.reasoning) == before
            ) {
                wire.send(Told.More(message.text.substring(before.text.length), message.reasoning.substring(before.reasoning.length)))
            } else {
                wire.send(Told.Now(message))
            }
            // Changes meanwhile go together in the next one.
            if (message.state == MessageState.STREAMING) delay(PACE_MS)
        }
    }

    /** Stops everything a device asked for, once it's no longer linked. */
    fun drop(device: String) { running.values.filter { it.device == device }.forEach { it.job.cancel(CancellationException("Unlinked")) }; dropLent(device); dropBrowser(device) }

    private fun dropBrowser(device: String?) = browsing.filterValues { device == null || it == device }.keys.forEach { it.cancel() }

    /** Stops what a device has working in folders, once it may not. The rest carries on. */
    fun dropFolders(device: String) { running.values.filter { it.device == device && it.inFolders }.forEach { it.job.cancel() }; dropLent(device); dropBrowser(device) }

    private fun dropLent(device: String) = lending.filterValues { it == device }.keys.forEach { it.cancel() }

    /** Stops whatever is working in a folder that's no longer shared. */
    fun dropFolder(folder: String) = running.values.filter { it.folder == folder }.forEach { it.job.cancel() }.also { lending.keys.forEach { it.cancel() } }

    /** Stops everything, running commands included, before the app closes. */
    suspend fun stop() { lending.keys.forEach { it.cancelAndJoin() }; stopCode(); dropBrowser(null); running.values.map { it.job }.forEach { it.cancelAndJoin() } }

    /** Ends the code that runs here for other devices. */
    suspend fun stopCode() = coding.toList().forEach { it.cancelAndJoin() }

    private companion object {
        val GONE = Told.No("The other device no longer has this reply. Swarm may have restarted there.")
        const val NO_FOLDERS = "That device doesn't let this one use its folders yet. Turn that on there, in Settings under Devices."
        const val NO_BOX = "That computer can't run code for other devices now."
        const val NO_BROWSER = "That computer doesn't let this device use its browser. Turn that on there, in Settings under Devices."
        const val MAX_SAID = 4 * 1024 * 1024
        const val MAX_SENT_FILES = 20
        const val PACE_MS = 100L
        const val KEEP_MS = 6 * 60 * 60 * 1000L
        const val LONGEST_MS = 24 * 60 * 60 * 1000L
    }
}

/** Asks the other end of a line, rather than the browser, whether a site is on the network there. */
internal const val AT_HOME = "Swarm.atHome"

/** What a linked device needs of the browser here. The rest, like reading files or the sign-ins of every site, it can't have. */
private val MAY_ASK = setOf(
    "Target.setDiscoverTargets", "Target.getTargets", "Target.attachToTarget", "Target.detachFromTarget", "Target.createTarget", "Target.closeTarget", "Target.activateTarget",
    "Page.enable", "Page.getFrameTree", "Page.navigate", "Page.reload", "Page.stopLoading", "Page.getNavigationHistory", "Page.navigateToHistoryEntry", "Page.createIsolatedWorld", "Page.captureScreenshot", "Page.startScreencast", "Page.stopScreencast",
    "Page.screencastFrameAck", "Page.bringToFront", "Page.handleJavaScriptDialog", "Page.setInterceptFileChooserDialog", "Page.setDownloadBehavior", "Page.getLayoutMetrics",
    "DOM.enable", "DOM.describeNode", "DOM.resolveNode", "DOM.getFrameOwner", "DOM.getContentQuads", "DOM.scrollIntoViewIfNeeded", "DOM.focus", "Accessibility.enable", "Accessibility.getFullAXTree",
    "Runtime.callFunctionOn", "Runtime.releaseObject", "Input.dispatchMouseEvent", "Input.dispatchKeyEvent", "Input.insertText", "Input.dispatchTouchEvent", "Input.synthesizePinchGesture",
    "Emulation.setFocusEmulationEnabled", "Fetch.enable", "Fetch.disable", "Fetch.continueRequest", "Fetch.failRequest",
)

internal fun mayAsk(said: JsonObject): Boolean {
    val method = said.text("method")
    val params = said.inner("params")
    if (method == "Page.setDownloadBehavior" && params.text("behavior") !in setOf("deny", "default")) return false
    // With more, this could answer requests in the place of a site.
    if (method == "Fetch.continueRequest" && params.keys != setOf("requestId")) return false
    return method in MAY_ASK && (method != "Page.navigate" && method != "Target.createTarget" || params.text("url").let { it == "about:blank" || it?.toHttpUrlOrNull() != null })
}
