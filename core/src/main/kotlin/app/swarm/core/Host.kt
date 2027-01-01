package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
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
    /** How many replies are being written for other devices. */
    private val onBusy: (Int) -> Unit,
) {
    private class Running(val device: String, val folder: String?, /** Whether it can use any folder here. */ val inFolders: Boolean, val now: MutableStateFlow<Message>, val job: Job)
    /** Runs of code for other devices. */
    private val coding: MutableSet<Job> = ConcurrentHashMap.newKeySet()
    private val running = ConcurrentHashMap<String, Running>()
    /** Replies told to stop, in case that got here before the reply itself. */
    private val stopped: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    fun hi(name: String, device: String): Told.Hi {
        val settings = settings()
        return Told.Hi(name, settings.providers.map { Offer(it.id, it.name, settings.models[it.id].orEmpty(), it.home) }, if (trusted(device)) settings.sharedFolders else emptyList(), threads = true, projectFolders = true, watches = watches, server = server, channels = true, chatsIn = chatsIn(), sandbox = box() != null, docs = true)
    }

    suspend fun serve(device: String, ask: Ask, wire: Wire) {
        when (ask) {
            is Ask.Run -> run(device, ask, wire)
            is Ask.Follow -> mine(device, ask.messageId)?.let { follow(it, wire) } ?: wire.send(GONE)
            is Ask.Reply -> mine(device, ask.messageId)?.let { engine.answer(ask.messageId, ask.step, ask.call, ask.answer); wire.send(Told.Ok) } ?: wire.send(GONE)
            is Ask.Stop -> { stopped += device to ask.messageId; mine(device, ask.messageId)?.job?.cancel(); wire.send(Told.Ok) }
            is Ask.Made -> {
                val file = mine(device, ask.messageId)?.now?.value?.files?.firstOrNull { it.id == ask.id }
                val bytes = file?.let { withContext(Dispatchers.IO) { store.readFile(it.id) } } ?: return wire.send(GONE)
                wire.send(Told.Ok)
                wire.send(bytes)
            }
            is Ask.Code -> code(ask, wire)
            is Ask.Ready -> wire.send(if (box()?.ready() == true) Told.Ok else Told.No(NO_BOX))
            is Ask.Hello, is Ask.Pair, is Ask.Compare, is Ask.Buried, is Ask.File -> Unit
            is Ask.Folder -> if (trusted(device)) folders.serve(ask, wire) else wire.send(Told.No(NO_FOLDERS))
        }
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

    private fun mine(device: String, messageId: String) = running[messageId]?.takeIf { it.device == device }

    private suspend fun run(device: String, ask: Ask.Run, wire: Wire) {
        val id = ask.blank.id
        // Asked twice, because the first answer got lost on the way.
        mine(device, id)?.let { return follow(it, wire) }
        if (running.containsKey(id)) return wire.send(GONE)
        val settings = settings()
        val provider = settings.providers.firstOrNull { it.id == ask.model.providerId }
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
        val work = Work("$device/${ask.chatId}", ask.folder, ask.blank, provider, key(provider.id), ask.model, ask.history, ask.instructions, ask.notes, ask.files, team = ask.team, folders = folders.mounts(linked, device),
            docs = ask.docs.map { h -> DocShelf(h.project, { h.docs }, { withContext(Dispatchers.IO) { store.readFile(it) } }, live = false) }, docsOnlyRead = ask.docsOnlyRead, secrets = trusted(device))
        val job = scope.launch(start = CoroutineStart.LAZY) {
            withTimeoutOrNull(LONGEST_MS) { engine.reply(work, checkpoint = {}) {
                // Only the person who asked can stop it without anyone wondering why.
                now.value = if (it.notice == STOPPED && device to id !in stopped) it.copy(notice = "This was stopped on the device it ran on, before it finished.") else it
            } }
        }
        val mine = Running(device, ask.folder, ask.folder != null || linked.isNotEmpty(), now, job)
        running.putIfAbsent(id, mine)?.let { return if (it.device == device) follow(it, wire) else wire.send(GONE) }
        // Either could have changed while the files were arriving.
        if (device to id in stopped || barred() || (ask.folder != null && ask.folder !in settings().sharedFolders)) job.cancel()
        busy()
        job.invokeOnCompletion {
            // Stopped before it even began.
            if (now.value.state == MessageState.STREAMING) now.value = now.value.stopped(STOPPED)
            busy()
            // Kept a while, for a device that dropped off and comes back for it.
            scope.launch { delay(KEEP_MS); running.remove(id, mine) }
        }
        job.start()
        follow(mine, wire)
    }

    /** One at a time, so an older count can't land on top of a newer one. */
    @Synchronized
    private fun busy() = onBusy(running.values.count { it.job.isActive || it.now.value.state == MessageState.STREAMING })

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
    fun drop(device: String) = running.values.filter { it.device == device }.forEach { it.job.cancel(CancellationException("Unlinked")) }

    /** Stops what a device has working in folders, once it may not. The rest carries on. */
    fun dropFolders(device: String) = running.values.filter { it.device == device && it.inFolders }.forEach { it.job.cancel() }

    /** Stops whatever is working in a folder that's no longer shared. */
    fun dropFolder(folder: String) = running.values.filter { it.folder == folder }.forEach { it.job.cancel() }

    /** Stops everything, running commands included, before the app closes. */
    suspend fun stop() { stopCode(); running.values.map { it.job }.forEach { it.cancelAndJoin() } }

    /** Ends the code that runs here for other devices. */
    suspend fun stopCode() = coding.toList().forEach { it.cancelAndJoin() }

    private companion object {
        val GONE = Told.No("The other device no longer has this reply. Swarm may have restarted there.")
        const val NO_FOLDERS = "That device doesn't let this one use its folders yet. Turn that on there, in Settings under Devices."
        const val NO_BOX = "That computer can't run code for other devices now."
        const val MAX_SENT_FILES = 20
        const val PACE_MS = 100L
        const val KEEP_MS = 6 * 60 * 60 * 1000L
        const val LONGEST_MS = 24 * 60 * 60 * 1000L
    }
}
