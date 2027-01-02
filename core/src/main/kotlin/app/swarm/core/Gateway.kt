package app.swarm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/*
 * What one device lends another that does the work: single turns of a model
 * it can reach, and its own tools. The chat, the loop around the model and the
 * questions to the person all stay with the device that does the work.
 */

/** A tool on another device, as the model and the person get to see it. */
@Serializable
internal data class FarTool(val name: String, val title: String, val description: String, val schema: JsonObject, val asks: Boolean, val extra: Boolean = false, /** It can be handed secrets. */ val takes: Boolean = false, /** The tool server it's from, if any. */ val server: String? = null, val reads: Boolean = false)

/** What the lending device makes of one call, before it's made. */
@Serializable
internal data class FarLook(
    val about: String? = null, val covers: String = "", val before: String? = null,
    /** Nothing has to be asked about. */
    val fine: Boolean = false,
    val why: String? = null, val once: Boolean = false, val coversAll: List<String>? = null, val always: String? = null, val instead: String? = null,
)

/** Which of a device's tools are meant. [folders] are the ones to run commands in: a name for the model, and what the folder is known by. */
@Serializable
internal data class FarPlace(val folders: Map<String, String> = emptyMap(), val servers: Boolean = false)

/** A file that follows an answer, or a picture only for the model. */
@Serializable
internal data class FarFile(val name: String, val mime: String, val look: Boolean = false)

/** The ways a model can fail that the other end can do something about. */
@Serializable
internal enum class Trouble { OTHER, NO_TOOLS, NO_PICTURES, NO_SYSTEM, TOO_LONG, CRASHED }

/** What a chat's folder on a device is known by there. Project folders go by their own ids. */
internal const val PICKED = "picked:"

/** A model on another device, one turn at a time. */
internal interface FarModel {
    fun chat(messages: List<JsonObject>, tools: List<JsonObject>, withLooks: Boolean): Flow<ChatEvent>
    /** How much it takes at once, if that's known there. */
    suspend fun room(): Int?
}

/** The lending side. Whoever asks has been checked already. */
internal class Lender(
    private val client: ChatClient,
    private val engine: Engine,
    private val settings: () -> Settings,
    private val key: (String) -> String?,
    /** The folder on this device that goes by this, if commands may run there for the one who asks. */
    private val folder: (device: String, id: String) -> Mount?,
    /** The networks here, if the one who asks may use them. */
    private val networks: (device: String) -> List<String>?,
    private val onBusy: () -> Unit,
) {
    private val count = AtomicInteger()
    val busy: Int get() = count.get()

    private suspend fun <T> working(what: suspend () -> T): T {
        count.incrementAndGet()
        onBusy()
        try { return what() } finally { count.decrementAndGet(); onBusy() }
    }

    /** Says it's still there every few seconds. That also finds out when nobody is listening any more, which ends the work. */
    suspend fun alive(wire: Wire, turn: Mutex = Mutex(), work: suspend CoroutineScope.() -> Unit) = coroutineScope {
        val saying = launch { while (true) { delay(BEAT_MS); turn.withLock { wire.send(Told.Ok) } } }
        // Not halfway through saying it, or what comes next couldn't be made out.
        suspend fun hush() = turn.withLock { saying.cancel() }
        try { work() } catch (e: ChatException) { hush(); throw e }
        hush()
    }

    suspend fun chat(ask: Ask.Chat, wire: Wire) = working {
        val provider = settings().provider(ask.providerId) ?: return@working wire.send(Told.No("That model isn't set up on this device any more."))
        val turn = Mutex()
        alive(wire, turn) {
            suspend fun say(told: Told) = turn.withLock { wire.send(told) }
            try {
                client.chat(provider, key(provider.id), ask.model, ask.messages.filterIsInstance<JsonObject>(), ask.tools.filterIsInstance<JsonObject>(), ask.withLooks, ask.effort).collect { event ->
                    say(when (event) {
                        is ChatEvent.Text -> Told.Said(event.text)
                        is ChatEvent.Reasoning -> Told.Said(event.text, thinking = true, field = event.field)
                        is ChatEvent.Calls -> Told.Wants(event.calls)
                        is ChatEvent.Used -> Told.Cost(event.tokens)
                        is ChatEvent.Finished -> Told.End(event.reason)
                    })
                }
                say(Told.Ran)
            } catch (e: ChatException) {
                say(when (e) {
                    is NoToolsException -> Told.Failed(Trouble.NO_TOOLS, e.message!!, certain = e.certain)
                    is NoPicturesException -> Told.Failed(Trouble.NO_PICTURES, e.message!!, certain = e.certain)
                    is NoSystemException -> Told.Failed(Trouble.NO_SYSTEM, e.message!!)
                    is TooLongException -> Told.Failed(Trouble.TOO_LONG, e.message!!, limit = e.limit)
                    is CrashedException -> Told.Failed(Trouble.CRASHED, e.message!!)
                    else -> Told.Failed(Trouble.OTHER, e.message!!)
                })
            }
        }
    }

    suspend fun room(ask: Ask.Room, wire: Wire) {
        val provider = settings().provider(ask.providerId) ?: return wire.send(Told.No("That model isn't set up on this device any more."))
        var room: Int? = null
        // It may have to load the model first.
        alive(wire) { room = engine.rooms.of(provider, key(provider.id), ask.model) }
        wire.send(Told.Room(room))
    }

    private suspend fun tools(device: String, place: FarPlace, secrets: Map<String, String> = emptyMap()): List<Pair<Tool, String?>> =
        engine.lent(place.folders.mapNotNull { (name, id) -> folder(device, id)?.let { Mount(visible(name).take(80), it.where, id, readOnly = false, it.files, it.folder) } }, place.servers, secrets)

    suspend fun kit(device: String, ask: Ask.Kit, wire: Wire) {
        var tools = emptyList<Pair<Tool, String?>>()
        // A tool server may take its time.
        alive(wire) { tools = tools(device, ask.place) }
        wire.send(Told.Kit(tools.map { (tool, server) -> FarTool(tool.name, tool.title, tool.description, tool.schema, tool.asks, tool.extra, takes = server == null && tool.name == "run_command", server, tool.reads) }, networks(device)))
    }

    private suspend fun tool(device: String, place: FarPlace, name: String, secrets: Map<String, String> = emptyMap()) =
        tools(device, place, secrets).firstOrNull { it.first.name == name }?.first ?: throw ChatException("That tool isn't there any more, or this device doesn't allow it.")

    /** For a [Screen] of a tool server that's lent from here. */
    suspend fun service(ask: ServiceAsk, wire: Wire) = working {
        if (settings().servers.none { it.id == ask.server && lends(it) }) return@working wire.send(Told.No(Borrower.NOT_HERE))
        said(wire) { engine.service(ask) }
    }

    suspend fun said(wire: Wire, work: suspend () -> ServiceSaid) {
        var said: ServiceSaid? = null
        alive(wire) { said = work() }
        wire.send(Told.Service(said!!))
    }

    suspend fun look(device: String, ask: Ask.Look, wire: Wire) {
        var look = FarLook()
        alive(wire) {
            val tool = tool(device, ask.place, ask.tool)
            val doubt = engine.doubt(tool, ask.arguments, ask.outside, ask.alone, ask.web)
            look = FarLook(tool.about(ask.arguments), tool.covers(ask.arguments), tool.before(ask.arguments)?.let(engine::hide), fine = doubt == null, why = doubt?.why, once = doubt?.once == true, coversAll = doubt?.covers, always = doubt?.always, instead = doubt?.instead)
        }
        wire.send(Told.Look(look))
    }

    suspend fun use(device: String, ask: Ask.Use, wire: Wire) = working {
        val tool = tool(device, ask.place, ask.tool, ask.secrets)
        var result: ToolResult? = null
        val turn = Mutex()
        alive(wire, turn) {
            val asking = Asking { form ->
                if (!ask.forms) return@Asking null
                turn.withLock { wire.send(Told.Wonders(form)) }
                (wire.ask(MOST_FILLED) as? Ask.Filled)?.filled
            }
            result = try { withContext(asking) { tool.run(ask.arguments) } } catch (e: ChatException) { ToolResult(e.message!!, failed = true) }
        }
        val done = result!!
        wire.send(Told.Used(engine.hide(done.text), done.failed, done.files.map { FarFile(it.name, it.mime) } + done.looks.map { FarFile(it.name, it.mime, look = true) }))
        done.files.forEach { wire.send(it.bytes) }
        done.looks.forEach { wire.send(it.bytes) }
    }

    suspend fun shell(device: String, ask: Ask.Shell, wire: Wire) = working {
        val mount = folder(device, ask.folder)?.folder ?: throw ChatException("Commands can't run in that folder from there.")
        val turn = Mutex()
        alive(wire, turn) {
            val said = Channel<String>(1_000)
            val telling = launch { for (part in said) turn.withLock { wire.send(Told.Said(engine.hide(part))) } }
            val ended = runShell(ask.at?.let(::File) ?: mount, ask.command) { said.trySendBlocking(it) }
            said.close()
            telling.join()
            turn.withLock { wire.send(Told.Exit(ended.exit, ended.at)) }
        }
    }

    companion object {
        const val BEAT_MS = 3_000L
        private const val MOST_FILLED = 1024 * 1024
    }
}

/** The borrowing side: [call] asks a device something, and hangs up when it returns. */
internal class Borrower(private val call: suspend (device: String, talk: suspend (Wire) -> Unit) -> Unit, private val nameOf: (String) -> String) {
    private fun odd() = ChatException("That device gave an odd answer.")

    /** The next thing it says besides that it's still there. */
    private suspend fun Wire.next(device: String): Told {
        while (true) {
            val told = withTimeoutOrNull(SILENT_MS) { told() } ?: throw ChatException("${nameOf(device)} stopped answering. Is Swarm still open there?")
            if (told is Told.No) throw ChatException(told.reason)
            if (told != Told.Ok) return told
        }
    }

    private suspend fun talk(device: String, ask: Ask, then: suspend (Wire) -> Unit) = try {
        call(device) { wire ->
            wire.send(ask)
            // Hanging up is what stops it there, if the person stopped it here.
            try { then(wire) } finally { withContext(NonCancellable) { runCatching { wire.close() } } }
        }
    } catch (e: UnreachableException) {
        throw ChatException("Can't reach ${nameOf(device)}. Open Swarm there, then try again.", e)
    }

    /** Null if [device] doesn't have that service. */
    suspend fun service(device: String, ask: ServiceAsk): ServiceSaid? {
        var said: ServiceSaid? = null
        try { talk(device, Ask.Service(ask)) { wire -> said = (wire.next(device) as? Told.Service ?: throw odd()).said } } catch (e: ChatException) { if (e.message != NOT_HERE) throw e }
        return said
    }

    fun model(device: String, providerId: String, model: String, effort: String = "") = object : FarModel {
        override fun chat(messages: List<JsonObject>, tools: List<JsonObject>, withLooks: Boolean): Flow<ChatEvent> = flow {
            var failed: ChatException? = null
            val events = Channel<ChatEvent>(Channel.BUFFERED)
            coroutineScope {
                launch {
                    try {
                        talk(device, Ask.Chat(providerId, model, JsonArray(messages), JsonArray(tools), withLooks, effort)) { wire ->
                            while (true) when (val told = wire.next(device)) {
                                is Told.Said -> events.send(if (told.thinking) ChatEvent.Reasoning(told.text, told.field) else ChatEvent.Text(told.text))
                                is Told.Wants -> events.send(ChatEvent.Calls(told.calls))
                                is Told.Cost -> events.send(ChatEvent.Used(told.tokens))
                                is Told.End -> events.send(ChatEvent.Finished(told.reason))
                                Told.Ran -> return@talk
                                is Told.Failed -> throw told.exception()
                                else -> throw odd()
                            }
                        }
                    } catch (e: ChatException) { failed = e } finally { events.close() }
                }
                for (event in events) emit(event)
            }
            failed?.let { throw it }
        }

        override suspend fun room(): Int? = try {
            var room: Int? = null
            talk(device, Ask.Room(providerId, model)) { wire -> room = (wire.next(device) as? Told.Room ?: throw odd()).tokens }
            room
        } catch (_: ChatException) { null }
    }

    private fun Told.Failed.exception() = when (trouble) {
        Trouble.NO_TOOLS -> NoToolsException(message, certain)
        Trouble.NO_PICTURES -> NoPicturesException(message, certain)
        Trouble.NO_SYSTEM -> NoSystemException(message)
        Trouble.TOO_LONG -> TooLongException(message, limit)
        Trouble.CRASHED -> CrashedException(message)
        Trouble.OTHER -> ChatException(message)
    }

    /** Opens a connection to something on the network of [device], for as long as [with] takes. */
    suspend fun reach(device: String, host: String, port: Int, waitMs: Int, with: suspend (Tunnel) -> Unit) = talk(device, Ask.Reach(host, port, waitMs)) { wire ->
        if (wire.next(device) != Told.Ran) throw odd()
        val tunnel = Tunnel(Channel(16), Channel(16))
        coroutineScope {
            val both = listOf(
                launch { try { while (true) { val bytes = wire.read(Networks.MOST); if (bytes.isEmpty()) break; tunnel.coming.send(bytes) } } catch (e: Exception) { currentCoroutineContext().ensureActive() } finally { tunnel.coming.close() } },
                launch { try { for (bytes in tunnel.going) wire.send(bytes); wire.send(ByteArray(0)) } catch (e: Exception) { currentCoroutineContext().ensureActive() } finally { tunnel.going.cancel() } },
            )
            try { with(tunnel) } finally { tunnel.end(); both.forEach { it.cancel() } }
        }
    }

    /** Runs the person's command in a folder of [device]. */
    suspend fun shell(device: String, folder: String, command: String, at: String?, said: (String) -> Unit): WorkEnded {
        var ended: WorkEnded? = null
        talk(device, Ask.Shell(folder, command, at)) { wire ->
            while (ended == null) when (val told = wire.next(device)) {
                is Told.Said -> said(told.text)
                is Told.Exit -> ended = WorkEnded(told.code, false, told.at)
                else -> throw odd()
            }
        }
        return ended!!
    }

    /** What [device] lends for [place], and which networks it lets this one on. [vault] is what its commands can be handed secrets from. [without] are tool servers that aren't needed from there. Throws a [ChatException] if it can't be asked. */
    suspend fun tools(device: String, place: FarPlace, alone: Boolean, without: Set<String>, vault: Vault?): Pair<List<Tool>, List<String>?> {
        var kit = Told.Kit(emptyList())
        talk(device, Ask.Kit(place)) { wire -> kit = wire.next(device) as? Told.Kit ?: throw odd() }
        return kit.tools.filter { it.server !in without }.take(MOST_TOOLS).map { far(device, place, it, alone, vault?.takeIf { v -> it.takes && v.on && it.schema.obj("properties")?.containsKey("secrets") != true }) } to kit.networks?.take(20)
    }

    private fun far(device: String, place: FarPlace, far: FarTool, alone: Boolean, vault: Vault?): Tool {
        val title = visible(far.title).take(120)
        suspend fun use(arguments: JsonObject): ToolResult {
            var result: ToolResult? = null
            val asking = currentCoroutineContext()[Asking]
            val handed = if (vault == null) emptyMap() else secretsIn(arguments, vault)
            talk(device, Ask.Use(place, far.name, if (vault == null) arguments else arguments.without("secrets"), handed, forms = asking != null)) { wire ->
                var told = wire.next(device)
                while (told is Told.Wonders) {
                    wire.send(Ask.Filled(asking?.ask?.invoke(told.form)))
                    told = wire.next(device)
                }
                val used = told as? Told.Used ?: throw odd()
                if (used.files.size > MOST_FILES) throw odd()
                val came = used.files.map { it to wire.read(SwarmController.MAX_FILE.toInt()) }
                result = ToolResult(used.text, used.failed, came.filter { !it.first.look }.map { (f, bytes) -> MadeFile(f.name, f.mime, bytes) }, looks = came.filter { it.first.look }.map { (f, bytes) -> Look(f.name, f.mime, bytes) })
            }
            return result!!
        }
        val schema = if (vault == null) far.schema else far.schema.with(vault.parameter())
        fun tool(look: FarLook?, secrets: Doubt? = null) = Tool(
            far.name, title, far.description, schema,
            // What it's allowed there by itself has been looked at there, so what comes back from that counts.
            asks = look == null || !look.fine,
            extra = far.extra,
            covers = { "$device ${look?.covers.orEmpty()}" },
            about = { listOfNotNull(look?.about, "On ${nameOf(device)}").joinToString("\n") },
            before = { look?.before },
            doubt = { _, _ -> if (secrets != null) secrets else if (look?.fine == true) null else Doubt(look?.why, look?.once == true, look?.coversAll?.map { "$device $it" }, look?.always, look?.instead) },
            looks = look?.fine == true && secrets == null,
            reads = far.reads,
            ready = null,
            run = ::use,
        )
        val plain = tool(null)
        return Tool(plain.name, plain.title, plain.description, plain.schema, extra = plain.extra, reads = plain.reads, ready = { arguments, outside, web ->
            var look: FarLook? = null
            talk(device, Ask.Look(place, far.name, if (vault == null) arguments else arguments.without("secrets"), outside, alone, web)) { wire -> look = (wire.next(device) as? Told.Look ?: throw odd()).look }
            val doubt = vault?.doubt(arguments)
            tool(if (doubt != null) look!!.copy(fine = false) else look, doubt?.let { Doubt(listOfNotNull(look!!.why, it.why).joinToString(" "), look!!.once, covers = listOf("$device ${look!!.covers}\n${arguments.text("secrets")}"), always = it.always, instead = look!!.instead) })
        }, run = ::use)
    }

    companion object {
        internal const val NOT_HERE = "That service isn't connected on this device."
        /** Several times as long as a device goes without saying something. */
        private const val SILENT_MS = 30_000L
        private const val MOST_TOOLS = 128
        private const val MOST_FILES = 40
    }
}
