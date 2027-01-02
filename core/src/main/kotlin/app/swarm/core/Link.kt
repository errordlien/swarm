package app.swarm.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointId
import computer.iroh.EndpointOptions
import computer.iroh.EndpointTicket
import computer.iroh.IrohException
import computer.iroh.Preset
import computer.iroh.RecvStream
import computer.iroh.SecretKey
import computer.iroh.SendStream
import computer.iroh.presetN0
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Models another device can run, by the provider they're set up under there. */
@Serializable
data class Offer(val providerId: String, val name: String, val models: List<String>, /** It runs on that device or its network. Null from an older Swarm, which doesn't say. */ val home: Boolean? = null, /** At localhost there, so the same one on another device has other models, even of the same name. */ val own: Boolean = false)

/** Another of the person's devices. */
@Serializable
data class Device(
    /** Its public key. Nothing else can answer to it. */
    val id: String,
    val name: String,
    /** Where it was last seen, to find it sooner. */
    val ticket: String,
    val offers: List<Offer> = emptyList(),
    /** Folders there that linked devices may work in. */
    val folders: List<String> = emptyList(),
    /** Keep the same chats on both. Off for links from before this existed, as nobody agreed to it then. */
    val chats: Boolean = false,
    /** Its Swarm is new enough to work for a coordinator and its threads. */
    val threads: Boolean = false,
    /** Its Swarm is new enough for folders linked to projects. */
    val projectFolders: Boolean = false,
    /** Its Swarm is new enough for projects' documents. */
    val docs: Boolean = false,
    /** Its Swarm is new enough to use [Skill]s in the replies it writes. */
    val skills: Boolean = false,
    /** It runs watches by itself. */
    val watches: Boolean = false,
    /** An assistant on a server, which can be locked after a restart. */
    val server: Boolean = false,
    /** Its Swarm is new enough for Main to read the other channels there. */
    val channels: Boolean = false,
    /** It keeps its chats in the same account on the person's server as this one does, or would. */
    val chatsInAccount: Boolean = false,
    /** Linked by itself, through the person's Matrix account. It goes when it's gone from there. */
    val auto: Boolean = false,
    /** It can run code in a sandbox for the others. */
    val sandbox: Boolean = false,
    /** This device may use the browser there. */
    val browser: Boolean = false,
    /** It may work in folders here, and use the browser. One that linked by itself may not until the person says so. */
    val folderAccess: Boolean = true,
    /** Its Swarm is new enough to lend its models and tools to one that does the work: see [Lender]. */
    val lends: Boolean = false,
    /** It does all the work of the chats it shares, as a server does, and this one only shows them. See [Home]. */
    val home: Boolean = false,
    /** What its Swarm can do for work on code. See [CODING]. */
    val coding: Int = 0,
    /** It says itself what's worth telling the person, and can wake this device for it. */
    val tells: Boolean = false,
)

/** One of the person's devices as their Matrix account lists it, encrypted. Whoever is on the list gets linked. */
@Serializable
data class DeviceCard(val id: String, val name: String, val ticket: String)

/** What the person chose for a device, kept while it's hidden or away, so it comes back the same. */
@Serializable
data class DeviceChoice(val chats: Boolean, val folderAccess: Boolean, val auto: Boolean)

/** What one device asks another. Each goes on its own stream. */
@Serializable
internal sealed interface Ask {
    /** Link up, with the secret from the other device's code. */
    @Serializable data class Pair(val secret: String, val name: String, val ticket: String) : Ask
    @Serializable data class Hello(val name: String, val ticket: String, val sandbox: Boolean = false, /** What this device can run. Null from an older Swarm. */ val offers: List<Offer>? = null, val browser: Boolean = false, val lends: Boolean = false) : Ask
    /** Write this whole reply and send back how it's going. [Follow] picks it up again after a lost connection. */
    @Serializable data class Run(val chatId: String, val folder: String?, val model: ModelRef, val instructions: String, val blank: Message, val history: List<Message>, val notes: Map<String, String>? = null, val files: Boolean = false, val team: Team? = null, val folders: List<ProjectFolder> = emptyList(), val docs: List<HandedDocs> = emptyList(), /** Nobody is there, so it can only read [docs]. */ val docsOnlyRead: Boolean = false, val skills: List<Skill> = emptyList(), /** Linked to the project, like "owner/name". */ val repos: List<String> = emptyList(), val web: Boolean = false, val desk: Desk? = null) : Ask
    @Serializable data class Follow(val messageId: String) : Ask
    @Serializable data class Reply(val messageId: String, val step: Int, val call: Int, val answer: Answer, /** What they filled in, for a [Form]. */ val filled: Map<String, List<String>>? = null) : Ask
    @Serializable data class Stop(val messageId: String) : Ask
    /** Get both devices' chats the same. This is a fingerprint of each one here. */
    @Serializable data class Compare(val chats: Map<String, String>, val projects: String = "", val notes: String = "", val skills: String = "", val guides: String = "") : Ask
    /** The end of a comparison: these were deleted here. The projects, notes, skills and instruction files are all of them, or none if they already match. */
    @Serializable data class Buried(val chats: Map<String, Set<String>>, val projects: List<Project> = emptyList(), val notes: List<Note> = emptyList(), val skills: List<Skill> = emptyList(), val guides: List<Guide> = emptyList()) : Ask
    /** A file that a tool made for this reply, over there. */
    @Serializable data class Made(val messageId: String, val id: String) : Ask
    /** A file attached to a chat both have. */
    @Serializable data class File(val id: String) : Ask
    /** Run this code in the sandbox there. As many files come next as there are [names]. */
    @Serializable data class Code(val language: String, val code: String, val seconds: Int, val names: List<String>, val look: List<String>, val sites: List<String>, val session: String?) : Ask
    /** A line to the browser on that computer. After [Told.Ok], both sides send the browser's own messages, a frame each. */
    @Serializable data object Browse : Ask
    /** The person is using a reply's browser themselves, so it has to wait, or they're done. */
    @Serializable data class Hold(val messageId: String, val on: Boolean) : Ask
    /** One turn of a model there: [Told.Said] and the like, then [Told.Ran] or [Told.Failed]. */
    @Serializable data class Chat(val providerId: String, val model: String, val messages: JsonArray, val tools: JsonArray, val withLooks: Boolean = false, val effort: String = "") : Ask
    /** How much that model takes at once. */
    @Serializable data class Room(val providerId: String, val model: String) : Ask
    /** Which tools there are for [place]. */
    @Serializable data class Kit(val place: FarPlace) : Ask
    /** What to ask the person about a call of one of those, if anything. */
    @Serializable data class Look(val place: FarPlace, val tool: String, val arguments: JsonObject, val outside: Boolean, val alone: Boolean, val web: Boolean = false) : Ask
    /** Use it. The person has been asked, if they had to be. */
    @Serializable data class Use(val place: FarPlace, val tool: String, val arguments: JsonObject, /** For a command, by the names it knows them by. */ val secrets: Map<String, String> = emptyMap(), /** It can show a [Told.Wonders] to the person. */ val forms: Boolean = false) : Ask
    /** What the person filled in, or null if they said no. */
    @Serializable data class Filled(val filled: Map<String, List<String>>?) : Ask
    /** Run a command of the person's own in this folder, from the terminal beside a chat. [Told.Said] as it goes, then [Told.Exit]. Hanging up stops it. */
    @Serializable data class Shell(val folder: String, val command: String, /** A folder there that one before ended in. */ val at: String? = null) : Ask
    /** A connection to something on the network there. After [Told.Ran], both sides send what's said, and an empty frame when they're done. */
    @Serializable data class Reach(val host: String, val port: Int, val waitMs: Int = 10_000) : Ask
    /**
     * The person said something, and the server is to answer it. [chat] is how it looks here, with what they [said]
     * and the blank [reply], and the rest of its messages only after a [Told.Behind]. [next]: it goes at the end of
     * the chat, rather than being another version of something in it.
     */
    @Serializable data class Work(val chat: Conversation, val said: List<String>, val reply: String, val next: Boolean, val project: Project? = null) : Ask
    /** What else the person can do to chats that a server works on. */
    @Serializable data class Do(val act: Act, val id: String) : Ask
    /** Has the server use the person's settings, and answers with a [Told.Settings]. Only ever sent to one they let do the work. */
    @Serializable data class Settings(val settings: HandedSettings) : Ask
    /** Sign-ins to services move to the server, as two that share one would undo each other's. [fresh]: the person just made them. Answered with a [Told.Taken]. */
    @Serializable data class SignIns(val tokens: Map<String, Tokens>, val fresh: Boolean) : Ask
    /** Connects the person's password manager on the server, or with null disconnects it. [moving]: it was connected on a device before, so one that's there already stays. */
    @Serializable data class Vault(val token: String?, val moving: Boolean = false) : Ask
    /** From the panel beside a chat, answered with a [Told.Panel]. */
    @Serializable data class Panel(val chatId: String, val ask: PanelAsk) : Ask
    /** What's on the person's GitHub, answered with a [Told.Repositories]. The server has the token. */
    @Serializable data object Repositories : Ask
    /** Something the person does with a tool server by themselves, answered with a [Told.Service]. */
    @Serializable data class Service(val ask: ServiceAsk) : Ask
    /** Say how the chats are now, and keep saying it. [prints] are of those that are here already. [mail] and [awaited] are left from when this device did the work. */
    @Serializable data class Live(val prints: Map<String, String>, val mail: List<Mail> = emptyList(), val awaited: Map<String, String> = emptyMap(), /** Say what's news too, since this. Null from an older Swarm, which wouldn't understand it. */ val news: Long? = null) : Ask
    /** What's news since then, answered with a [Told.News]. It also says that this device knows of everything before. */
    @Serializable data class News(val since: Long) : Ask
    /** Where this device can be woken for news, or null if it needn't be. [test]: do it now, and say how that went. */
    @Serializable data class Phone(val push: Push?, val test: Boolean = false) : Ask
    /** The person's answer to the question in this [app.swarm.core.News]. */
    @Serializable data class Settle(val news: Long, val answer: Answer) : Ask
    /** Whether an [Code] would get anywhere now. */
    @Serializable data object Ready : Ask
    /** Something with the files in a linked folder. A [size] means that much content comes next. [passOn]: ask the device that holds it, if this one doesn't. */
    @Serializable data class Folder(
        val id: String, val what: FolderAsk, val path: String, val text: String = "", val limit: Long = 0,
        val version: String? = null, val size: Int? = null, val passOn: Boolean = false,
    ) : Ask
}

/** [HALT] and [CARRY_ON] take a chat, [THREAD] a thread, [TEAM] a project, and [REFRESH] a tool server. */
@Serializable
internal enum class Act { HALT, THREAD, TEAM, CARRY_ON, REFRESH, UNDO }

@Serializable
internal enum class FolderAsk { LIST, READ, VERSION, WRITE, SEARCH, DELETE }

@Serializable
internal sealed interface Told {
    @Serializable data class Hi(val name: String, val offers: List<Offer>, val folders: List<String>, val threads: Boolean = false, val projectFolders: Boolean = false, val watches: Boolean = false, val server: Boolean = false, val channels: Boolean = false, /** Whose storage on a server its chats are kept in, as a fingerprint, or null if they aren't. */ val chatsIn: String? = null, val sandbox: Boolean = false, val docs: Boolean = false, val skills: Boolean = false, val browser: Boolean = false, val lends: Boolean = false, val home: Boolean = false, val coding: Int = 0, val tells: Boolean = false) : Told
    /** Attached files it doesn't have yet. They come next, one frame each. */
    @Serializable data class Need(val files: List<String>) : Told
    /** The reply as it stands. */
    @Serializable data class Now(val message: Message) : Told
    /** Added to the end since the last [Now] or [More]. */
    @Serializable data class More(val text: String, val reasoning: String) : Told
    /** This many chats come next, one frame each. Then it wants these back, the same way. The [deleted] ones are gone there. */
    @Serializable data class Differ(val want: List<String>, val coming: List<String>, val deleted: Map<String, Set<String>>, val projects: List<Project> = emptyList(), val sameProjects: Boolean = true, val notes: List<Note> = emptyList(), val sameNotes: Boolean = true, val skills: List<Skill> = emptyList(), val sameSkills: Boolean = true, val guides: List<Guide> = emptyList(), val sameGuides: Boolean = true) : Told
    /** What came of an [Ask.Folder]. A [size] means a file's content comes next. */
    @Serializable data class Folder(val entries: List<FolderEntry> = emptyList(), val version: String? = null, val size: Int? = null, val hits: List<String> = emptyList(), val more: Boolean = false) : Told
    /** What came of an [Ask.Code] comes next. Until then it says [Ok] now and again. */
    @Serializable data object Ran : Told
    /** The next words from the model of an [Ask.Chat]. */
    @Serializable data class Said(val text: String, val thinking: Boolean = false, val field: String? = null) : Told
    @Serializable data class Exit(val code: Int, val at: String) : Told
    @Serializable data class Wants(val calls: List<ToolCall>) : Told
    @Serializable data class Cost(val tokens: Long) : Told
    @Serializable data class End(val reason: String?) : Told
    @Serializable data class Failed(val trouble: Trouble, val message: String, val certain: Boolean = false, val limit: Int? = null) : Told
    @Serializable data class Room(val tokens: Int?) : Told
    @Serializable data class Kit(val tools: List<FarTool>, /** The networks it lets this one on, or null if it doesn't. */ val networks: List<String>? = null) : Told
    @Serializable data class Look(val look: FarLook) : Told
    /** The tool of an [Ask.Use] wants something from the person first. The answer is an [Ask.Filled] on the same stream. */
    @Serializable data class Wonders(val form: Form) : Told
    /** What came of an [Ask.Use]. Its [files] come next, one frame each. */
    @Serializable data class Used(val text: String, val failed: Boolean, val files: List<FarFile> = emptyList()) : Told
    /** It doesn't have the message that this goes after, so it needs the whole chat. */
    @Serializable data object Behind : Told
    /** A chat as it is now, with the messages that are new or different since the last time, or all of them the first time. */
    @Serializable data class Chat(val chat: Conversation) : Told
    /** More of a reply. */
    @Serializable data class Grew(val chatId: String, val messageId: String, val text: String, val reasoning: String) : Told
    /** Watches' own chats that aren't there any more. Other chats go by [Buried]. */
    @Serializable data class Gone(val chats: List<String>) : Told
    /** What's waiting for threads and coordinators. */
    @Serializable data class Waiting(val mail: List<Mail>, val awaited: Map<String, String>) : Told
    @Serializable data class Settings(val sections: Map<String, JsonObject>) : Told
    @Serializable data class Taken(val ids: List<String>) : Told
    @Serializable data class Panel(val answer: PanelAnswer) : Told
    @Serializable data class Repositories(val all: List<GitHubRepository>, /** Why there are none. */ val problem: String? = null) : Told
    @Serializable data class Service(val said: ServiceSaid) : Told
    /** The tools of each tool server that the server can use, and which it's signed in to. */
    @Serializable data class Services(val tools: Map<String, List<ServerTool>>, val signedIn: Set<String>, val vault: HomeVault? = null) : Told
    /** What to tell the person, which questions among everything told so far are still [open], and up to when this goes. */
    @Serializable data class News(val news: List<app.swarm.core.News>, val open: Set<Long>, val upTo: Long) : Told
    /** That's everything there was. From here on, it's news. */
    @Serializable data object Caught : Told
    @Serializable data object Ok : Told
    /** Asking again won't help. */
    @Serializable data class No(val reason: String) : Told
}

private val wireJson = Json { ignoreUnknownKeys = true }

/** One question and its answers. Frames are a length and then that many bytes. */
internal class Wire(private val out: SendStream, private val into: RecvStream) {
    suspend fun send(ask: Ask) {
        try {
            send(wireJson.encodeToString(ask).encodeToByteArray())
        } catch (_: IrohException) {
            // It may have stopped listening because it already said no. Reading the answer shows which.
        }
    }
    suspend fun send(told: Told) = send(wireJson.encodeToString(told).encodeToByteArray())
    suspend fun ask(limit: Int): Ask = wireJson.decodeFromString(read(limit).decodeToString())
    suspend fun told(): Told = wireJson.decodeFromString(read(MAX_FRAME).decodeToString())

    suspend fun send(bytes: ByteArray) = out.writeAll(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())

    suspend fun read(limit: Int): ByteArray {
        val size = ByteBuffer.wrap(into.readExact(4u)).int
        if (size !in 0..limit) throw ChatException("The other device sent something too big.")
        return if (size == 0) ByteArray(0) else into.readExact(size.toUInt())
    }

    /** Finished with this question. If the other side is still sending, that tells it not to. */
    suspend fun close() {
        out.finish()
        into.stop(0u)
    }

    /** Nothing more to send. What was sent still arrives. */
    suspend fun end() = out.finish()

    companion object { const val MAX_FRAME = 48 * 1024 * 1024 }
}

/** How devices find each other. */
class Network(val preset: () -> Preset, val relayed: Boolean) {
    companion object {
        /** Anywhere with internet, helped by the relays iroh's makers run. */
        val Everywhere = Network(::presetN0, relayed = true)
    }
}

/** The other device can't be reached just now. */
class UnreachableException(cause: Throwable? = null) : ChatException("Can't reach that device. Is Swarm open there?", cause)

/**
 * This device's encrypted line to the others. They connect straight to each
 * other when their networks allow it, and through a relay that can't read
 * anything when not. [serve] answers one question from the device it names.
 *
 * Both ends offer post-quantum key exchange (X25519MLKEM768) first, which is
 * iroh's default, so that's what two Swarms use. LinkTest notices if it stops.
 * It isn't made compulsory, because that would hold for the relays as well.
 */
internal class Link(private val secret: ByteArray, private val network: Network, private val serve: suspend (String, Wire) -> Unit) {
    /** What other devices know this one by. */
    val id: String = idOf(secret)

    private val scope = CoroutineScope(SupervisorJob())
    private val opening = Mutex()
    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var waited = !network.relayed
    private val connections = ConcurrentHashMap<String, Connection>()
    private val incoming: MutableSet<Connection> = ConcurrentHashMap.newKeySet()

    private suspend fun endpoint(): Endpoint = opening.withLock {
        endpoint ?: Endpoint.bind(EndpointOptions(preset = network.preset(), secretKey = secret, alpns = listOf(ALPN))).also { made ->
            endpoint = made
            scope.launch { while (true) { val next = made.acceptNext() ?: break; launch { answer { next.accept().connect() } } } }
        }
    }

    suspend fun start() { attempt { endpoint() } }

    /** Where to find this device, relay included if one answers in time. */
    suspend fun ticket(): String = attempt {
        val here = endpoint()
        // Once is enough: with no internet there's no relay to wait for, and home networks work without.
        if (!waited) { waited = true; withTimeoutOrNull(5_000) { here.online() } }
        EndpointTicket.fromAddr(here.addr()).toString()
    }

    private suspend fun answer(connect: suspend () -> Connection) {
        val connection = try { withTimeout(CONNECT_MS) { connect() } } catch (e: CancellationException) { return } catch (e: Exception) { return }
        val from = connection.remoteId().toString()
        incoming += connection
        try {
            while (true) {
                val stream = connection.acceptBi()
                scope.launch {
                    val wire = Wire(stream.send(), stream.recv())
                    // A device that hangs up, or talks nonsense, only spoils its own question.
                    try {
                        serve(from, wire)
                    } catch (e: IrohException) {
                        return@launch
                    } catch (e: Exception) {
                        if (e is CancellationException && e !is TimeoutCancellationException) throw e
                        // Say why, or the other device would wait for nothing.
                        runCatching { wire.send(Told.No((e as? ChatException)?.message ?: "Something went wrong on that device: ${e.message ?: e::class.simpleName}")) }
                    }
                    runCatching { wire.close() }
                }
            }
        } catch (_: IrohException) {
        } finally {
            incoming -= connection
        }
    }

    /** Asks [id] something. [ticket] helps find it. */
    suspend fun <T> call(id: String, ticket: String, talk: suspend (Wire) -> T): T = attempt {
        val stream = try {
            connect(id, ticket).openBi()
        } catch (e: IrohException) {
            // The old connection may have died while nobody was looking.
            connections.remove(id)
            connect(id, ticket).openBi()
        }
        talk(Wire(stream.send(), stream.recv()))
    }

    private suspend fun connect(id: String, ticket: String): Connection {
        connections[id]?.takeIf { it.closeReason() == null }?.let { return it }
        val target = EndpointId.fromString(id)
        // Only ever to that key, whatever the ticket says.
        val hint = runCatching { EndpointTicket.fromString(ticket).endpointAddr() }.getOrNull()
        val address = EndpointAddr(target, hint?.relayUrl(), hint?.directAddresses().orEmpty())
        val made = withTimeoutOrNull(CONNECT_MS) { endpoint().connect(address, ALPN) } ?: throw UnreachableException()
        connections[id] = made
        return made
    }

    private suspend fun <T> attempt(action: suspend () -> T): T = try {
        action()
    } catch (e: IrohException) {
        throw UnreachableException(e)
    }

    /** Drops a device that's no longer linked. */
    fun hangUp(id: String) {
        val gone = listOfNotNull(connections.remove(id)) + incoming.filter { it.remoteId().toString() == id }
        gone.forEach { runCatching { it.close(0, ByteArray(0)) } }
    }

    fun networkChanged(): Job = scope.launch { runCatching { endpoint?.networkChange() } }

    suspend fun stop() {
        scope.cancel()
        withTimeoutOrNull(2_000) { runCatching { endpoint?.shutdown() } }
    }

    companion object {
        private val ALPN = "swarm/1".encodeToByteArray()
        private const val CONNECT_MS = 20_000L
        fun idOf(secret: ByteArray): String = SecretKey.fromBytes(secret).public().toString()
        fun newSecret(): ByteArray = SecretKey.generate().toBytes()
        fun idIn(ticket: String): String? = runCatching { EndpointTicket.fromString(ticket).endpointAddr().id().toString() }.getOrNull()
    }
}

/** The dark squares of a QR code, row by row. */
fun qrCode(text: String): List<BooleanArray> {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(com.google.zxing.EncodeHintType.MARGIN to 2))
    return List(matrix.height) { y -> BooleanArray(matrix.width) { x -> matrix[x, y] } }
}
