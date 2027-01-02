package app.swarm.server

import app.swarm.core.Outbound
import app.swarm.core.ProtonPass
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.RandomAccessFile
import kotlin.system.exitProcess

/** Everything running, so tests can start and stop it. */
class Server(private val config: Config) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock: AutoCloseable
    private val bot: Bot
    private val web: Web
    val port: Int get() = web.port

    init {
        config.data.mkdirs()
        // Two of these saving the same things would undo each other's work.
        lock = RandomAccessFile(java.io.File(config.data, "lock"), "rw").let { file -> file.channel.tryLock() ?: error("Another copy of this is already running on the same folder.") }
        ProtonPass.clearOld()
        val rules = Rules(config)
        Outbound.refuse = rules::refuse
        Outbound.shortcut = rules::shortcut
        val tickets = Tickets()
        bot = Bot(config, Homeserver(config), scope) { "${config.page}#t=${tickets.make(it)}" }
        // Where the chat's keys were for a while.
        java.io.File(config.data, "matrix").deleteRecursively()
        bot.load()
        web = Web(config, bot, tickets)
        web.start()
        scope.launch { bot.start(Server::class.java.getResourceAsStream("/swarm.png")!!.readBytes()) }
        scope.launch { bot.keeper.run() }
        scope.launch { while (true) { delay(5_000); bot.secure() } }
        scope.launch { while (true) { delay(5_000); bot.all.forEach { a -> try { a.tick() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; log("Tasks had a problem: $e") } } } }
    }

    fun stop() {
        web.stop()
        // Gives replies that were being written time to be saved.
        runBlocking { withTimeoutOrNull(8_000) { bot.all.map { launch(Dispatchers.Default) { it.close() } }.joinAll() } }
        runBlocking { withTimeoutOrNull(2_000) { bot.close() } }
        lock.close()
    }
}

fun main() {
    val server = try {
        Server(Config.read(System.getenv()))
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        exitProcess(1)
    }
    log("Listening on port ${server.port}.")
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    Thread.currentThread().join()
}
