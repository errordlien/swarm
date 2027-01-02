package app.swarm.core

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/*
 * The way from the server to what's on the network where one of the person's
 * devices is, like their router. The work is done on the server: it signs in,
 * and the device only passes bytes along. So no password gets to the device,
 * and a phone will do as well as a PC.
 */

/** The device's end. */
internal object Networks {
    /**
     * Only what's on a private network. The rest the server can reach itself. What's only for
     * programs on the device trusts whoever gets there, so nothing else should.
     */
    fun lets(address: InetAddress): Boolean = PublicOnly.isHome(address) && !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isLinkLocalAddress && !address.isMulticastAddress

    /** The networks this device is on, like 192.168.1.0/24. */
    fun here(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback && !INNER.containsMatchIn("${it.name} ${it.displayName}") }
            .flatMap { it.interfaceAddresses.asSequence() }.filter { it.address.address.size == 4 && lets(it.address) }
            .map { net(it.address.address, it.networkPrefixLength.toInt()) }.distinct().take(10).toList()
    } catch (_: IOException) { emptyList() }

    /** Networks between this computer and its own virtual ones. */
    private val INNER = Regex("docker|veth|hyper-v|virtualbox|vmware|^br-|^lxc|^virbr", RegexOption.IGNORE_CASE)

    fun net(address: ByteArray, bits: Int): String = number(address).let { n -> val first = n and mask(bits); "${first shr 24 and 255}.${first shr 16 and 255}.${first shr 8 and 255}.${first and 255}/$bits" }
    private fun number(address: ByteArray) = address.fold(0L) { all, b -> (all shl 8) or (b.toLong() and 255) }
    private fun mask(bits: Int) = if (bits <= 0) 0L else (0xFFFFFFFFL shl (32 - bits.coerceAtMost(32))) and 0xFFFFFFFFL

    /** The four bytes of an address written as numbers, or null if it's a name. */
    fun ip(host: String): ByteArray? = host.split('.').map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }.takeIf { it.size == 4 && null !in it }?.map { it!!.toByte() }?.toByteArray()

    /** How many bits of [net] match if [address] is in it, or null if it isn't. */
    fun fits(net: String, address: ByteArray): Int? {
        val bits = net.substringAfter('/', "").toIntOrNull()?.takeIf { it in 0..32 } ?: return null
        val first = ip(net.substringBefore('/')) ?: return null
        return bits.takeIf { number(first) and mask(bits) == number(address) and mask(bits) }
    }

    /** Every address in something like 192.168.1.0/24, without the first and last. Null if that's too many. */
    fun all(net: String): List<String>? {
        val bits = net.substringAfter('/', "").toIntOrNull()?.takeIf { it in 24..32 } ?: return null
        val first = number(ip(net.substringBefore('/')) ?: return null) and mask(bits)
        val size = 1L shl (32 - bits)
        return (if (size <= 2) 0 until size else 1 until size - 1).map { n -> (first + n).let { "${it shr 24 and 255}.${it shr 16 and 255}.${it shr 8 and 255}.${it and 255}" } }
    }

    /** Joins whoever asked to something on the network here, until either has nothing more to say. */
    suspend fun serve(ask: Ask.Reach, wire: Wire) {
        val socket = Socket()
        try {
            withContext(Dispatchers.IO) {
                if (ask.port !in 1..65535) throw ChatException("There's no port ${ask.port}.")
                val all = try { InetAddress.getAllByName(ask.host) } catch (_: IOException) { throw ChatException("That device can't find \"${visible(ask.host).take(100)}\" on its network.") }
                // All of them, or a name could be two things at once.
                if (all.isEmpty() || !all.all(::lets)) throw ChatException("\"${visible(ask.host).take(100)}\" isn't on a private network there.")
                try { socket.connect(InetSocketAddress(all.first(), ask.port), ask.waitMs.coerceIn(100, 20_000)) } catch (e: IOException) { throw ChatException("Nothing answers at ${visible(ask.host).take(100)}, port ${ask.port}.", e) }
                socket.tcpNoDelay = true
            }
            wire.send(Told.Ran)
            coroutineScope {
                launch(Dispatchers.IO) {
                    val piece = ByteArray(PIECE)
                    while (true) {
                        val n = try { socket.getInputStream().read(piece) } catch (_: IOException) { -1 }
                        if (n < 0) break
                        wire.send(piece.copyOf(n))
                    }
                    wire.send(ByteArray(0))
                }
                try {
                    while (true) {
                        val bytes = wire.read(MOST)
                        withContext(Dispatchers.IO) { if (bytes.isEmpty()) socket.shutdownOutput() else socket.getOutputStream().write(bytes) }
                    }
                } finally {
                    // Also ends the reading above.
                    socket.close()
                }
            }
        } catch (e: ChatException) {
            wire.send(Told.No(e.message!!))
        } finally {
            socket.close()
        }
    }

    const val PIECE = 32 * 1024
    const val MOST = 256 * 1024
}

/** The server's end of one connection, for code that expects a stream. */
internal class Tunnel(val coming: Channel<ByteArray>, val going: Channel<ByteArray>) {
    @Volatile var patience = 0
    @Volatile var closed = false

    val input = object : InputStream() {
        private var piece = ByteArray(0)
        private var at = 0
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        override fun read(into: ByteArray, from: Int, most: Int): Int {
            if (most == 0) return 0
            if (at == piece.size) {
                val wait = patience
                piece = runBlocking {
                    if (wait == 0) coming.receiveCatching() else withTimeoutOrNull(wait.toLong()) { coming.receiveCatching() }
                }.let { it ?: throw SocketTimeoutException("Read timed out") }.getOrNull() ?: return -1
                at = 0
            }
            val n = minOf(most, piece.size - at)
            piece.copyInto(into, from, at, at + n)
            at += n
            return n
        }
        override fun available() = piece.size - at
        override fun close() = end()
    }

    val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(bytes: ByteArray, from: Int, most: Int) {
            var at = from
            while (at < from + most) {
                val next = minOf(at + Networks.PIECE, from + most)
                val sent = runBlocking { runCatching { going.send(bytes.copyOfRange(at, next)) } }
                if (sent.isFailure) throw IOException("The connection dropped.")
                at = next
            }
        }
        override fun close() = end()
    }

    fun end() {
        closed = true
        going.close()
        coming.cancel()
    }

    /** As a socket that's there already, wherever it's told to connect. */
    fun socket(): Socket = object : Socket() {
        private var there = false
        override fun connect(endpoint: SocketAddress?) { there = true }
        override fun connect(endpoint: SocketAddress?, timeout: Int) { there = true }
        override fun isConnected() = there
        override fun isClosed() = closed
        override fun isInputShutdown() = false
        override fun isOutputShutdown() = false
        override fun getInputStream() = input
        override fun getOutputStream() = output
        override fun shutdownInput() = Unit
        override fun shutdownOutput() { going.close() }
        override fun setSoTimeout(timeout: Int) { patience = timeout }
        override fun getSoTimeout() = patience
        override fun setTcpNoDelay(on: Boolean) = Unit
        override fun setKeepAlive(on: Boolean) = Unit
        override fun getInetAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        override fun close() = end()
    }
}

/** Coroutines may wrap what's thrown in another of the same kind, so it isn't always the nearest cause. */
private inline fun <reified T> Throwable.comesFrom() = generateSequence(this) { it.cause }.take(6).any { it is T }

/** A device that lets the server on its network. */
internal class Nearby(val id: String, val name: String, val nets: List<String>)

/** SSH over a [Tunnel]. */
internal object Ssh {
    class Login(val user: String, val password: String?, val key: String?)
    /** [key] is set when the server showed one that isn't known. */
    class Strange(val key: String) : ChatException("The other side showed a key that Swarm doesn't know.")

    private fun session(host: String, port: Int, tunnel: Tunnel, user: String, login: Login?, known: SftpDrive.Known): Session {
        val jsch = JSch()
        jsch.hostKeyRepository = known
        if (login?.key != null) try {
            jsch.addIdentity("swarm", login.key.trim().plus("\n").encodeToByteArray(), null, login.password?.encodeToByteArray())
        } catch (e: JSchException) { throw ChatException("That private key couldn't be read. If it has a passphrase, save it in the same entry as the password.", e) }
        val session = jsch.getSession(user, host, port)
        if (login?.key == null) session.setPassword(login?.password.orEmpty().encodeToByteArray())
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", if (login?.key == null) "password,keyboard-interactive" else "publickey")
        SftpDrive.quantumSafe(session)
        // Routers can be very old. These come last, so nothing better is passed over for them.
        for ((what, old) in OLD) session.setConfig(what, (session.getConfig(what).split(',') + old).distinct().joinToString(","))
        SftpDrive.prefer(session, known.key, old = true)
        session.userInfo = SftpDrive.Answers(login?.password.orEmpty())
        session.setDaemonThread(true)
        session.setProxy(object : Proxy {
            override fun connect(factory: SocketFactory?, host: String?, port: Int, timeout: Int) = Unit
            override fun getInputStream() = tunnel.input
            override fun getOutputStream() = tunnel.output
            override fun getSocket(): Socket? = null
            override fun close() = tunnel.end()
        })
        return session
    }

    private val OLD = mapOf(
        "kex" to listOf("diffie-hellman-group14-sha256", "diffie-hellman-group14-sha1", "diffie-hellman-group1-sha1"),
        "server_host_key" to listOf("rsa-sha2-512", "rsa-sha2-256", "ssh-rsa"), "PubkeyAcceptedAlgorithms" to listOf("ssh-rsa"),
        "cipher.c2s" to listOf("aes128-cbc", "aes256-cbc"), "cipher.s2c" to listOf("aes128-cbc", "aes256-cbc"), "mac.c2s" to listOf("hmac-sha1"), "mac.s2c" to listOf("hmac-sha1"),
    )

    /** The key the other side has, without signing in. */
    suspend fun keyOf(host: String, port: Int, tunnel: Tunnel): String = withContext(Dispatchers.IO) {
        val known = SftpDrive.Known(null)
        val session = session(host, port, tunnel, "swarm", null, known)
        try { runInterruptible { session.connect(20_000) } } catch (e: JSchException) { known.shown?.let { return@withContext Base64.getEncoder().encodeToString(it) }; throw ChatException("Couldn't start SSH with $host. ${e.message.orEmpty()}".trim(), e) } finally { session.disconnect(); tunnel.end() }
        throw ChatException("Couldn't tell which key $host has.")
    }

    suspend fun run(host: String, port: Int, tunnel: Tunnel, login: Login, key: String, command: String, screen: Boolean, seconds: Long): ToolResult = withContext(Dispatchers.IO) {
        val known = SftpDrive.Known(key)
        val session = session(host, port, tunnel, login.user, login, known)
        try {
            try { runInterruptible { session.connect(20_000) } } catch (e: JSchException) {
                val shown = known.shown?.let { Base64.getEncoder().encodeToString(it) }
                if (shown != null && shown != key) throw Strange(shown)
                throw if ("auth" in e.message.orEmpty().lowercase()) ChatException("$host didn't accept that name and ${if (login.key == null) "password" else "key"}.", e) else ChatException("Couldn't connect to $host. ${e.message.orEmpty()}".trim(), e)
            }
            if (screen) typed(session, command, seconds) else once(session, command, seconds)
        } finally {
            session.disconnect()
            tunnel.end()
        }
    }

    private suspend fun once(session: Session, command: String, seconds: Long): ToolResult {
        val channel = session.openChannel("exec") as ChannelExec
        val said = Said()
        channel.setCommand(command)
        channel.outputStream = said
        channel.setErrStream(said, true)
        channel.setInputStream(null)
        channel.connect(20_000)
        val done = withTimeoutOrNull(seconds * 1000) { while (!channel.isClosed) kotlinx.coroutines.delay(50); true } == true
        val status = channel.exitStatus
        channel.disconnect()
        if (!done) return ToolResult("Stopped after $seconds seconds.\n${said.text()}".trim(), failed = true)
        // Some routers don't say how it went.
        return ToolResult(if (status <= 0) said.text().ifBlank { "Done. It printed nothing." } else "It ended with error $status.\n${said.text()}".trim(), failed = status > 0)
    }

    /** For devices that only take commands typed at their prompt. */
    private suspend fun typed(session: Session, commands: String, seconds: Long): ToolResult {
        val channel = session.openChannel("shell") as ChannelShell
        val said = Said()
        channel.setPtyType("dumb", 200, 1000, 0, 0)
        channel.outputStream = said
        val keys = channel.outputStream
        channel.connect(20_000)
        suspend fun quiet() {
            var size = -1
            // It has answered once nothing new has come for a moment.
            while (!channel.isClosed && (size != said.size())) { size = said.size(); kotlinx.coroutines.delay(QUIET_MS) }
        }
        val done = withTimeoutOrNull(seconds * 1000) {
            quiet()
            for (line in commands.lines()) { if (channel.isClosed) break; keys.write((line + "\r").encodeToByteArray()); keys.flush(); quiet() }
            true
        } == true
        channel.disconnect()
        return ToolResult((if (done) "" else "Stopped after $seconds seconds.\n") + said.text().ifBlank { "It printed nothing." }, failed = !done)
    }

    private const val QUIET_MS = 1_500L

    /** What a command prints, up to a point. */
    private class Said : OutputStream() {
        private val all = ByteArrayOutputStream()
        @Synchronized override fun write(b: Int) { if (all.size() < MOST) all.write(b) }
        @Synchronized override fun write(bytes: ByteArray, from: Int, most: Int) { all.write(bytes, from, minOf(most, MOST - all.size()).coerceAtLeast(0)) }
        @Synchronized fun size() = all.size()
        // Without the codes that move a cursor or colour something.
        @Synchronized fun text() = shorten(visible(all.toString(Charsets.UTF_8.name()).replace(CODES, "").replace("\r\n", "\n").replace("\r", "\n")).trim())
        private companion object { const val MOST = 1024 * 1024; val CODES = Regex("\u001B(\\[[0-9;?]*[ -/]*[@-~]|[()][A-Z0-9]|[=>78])") }
    }
}

internal const val USE_SSH = "use_ssh"
internal const val OPEN_LOCAL = "open_local_address"
internal const val FIND_ON_NETWORK = "find_on_network"

/**
 * Tools for what's on the network of the person's [devices]. [reach] opens a connection
 * from one of them. [keys] are the SSH keys the person has said yes to, and [learn] adds one.
 */
internal class NetworkTools(
    private val devices: List<Nearby>, private val vault: Vault?,
    private val reach: suspend (device: String, host: String, port: Int, waitMs: Int, with: suspend (Tunnel) -> Unit) -> Unit,
    private val keys: () -> Map<String, String>, private val learn: (String, String) -> Unit,
) {
    private val through = Triple("through?", "string", "Which device to go through: ${devices.joinToString { d -> "\"${visible(d.name).take(60)}\"" + if (d.nets.isEmpty()) "" else " (${d.nets.joinToString()})" }}. Left out, it's the one on that network.")

    /** The same each time it's asked about the same call, so what runs is what the person saw. */
    private fun device(args: JsonObject, host: String): Nearby {
        args.text("through")?.trim()?.ifEmpty { null }?.let { name -> return devices.singleOrNull { it.name.equals(name, ignoreCase = true) } ?: throw ChatException("There's no single device called \"${visible(name).take(60)}\" to go through now. These can be: ${devices.joinToString { visible(it.name) }}.") }
        devices.singleOrNull()?.let { return it }
        val ip = Networks.ip(host.substringBefore('/'))
        if (ip != null) devices.mapNotNull { d -> d.nets.mapNotNull { Networks.fits(it, ip) }.maxOrNull()?.let { d to it } }.maxByOrNull { it.second }?.let { return it.first }
        // All in the same place.
        if (devices.all { it.nets.isNotEmpty() && it.nets.toSet() == devices[0].nets.toSet() }) return devices[0]
        throw ChatException("Say which device to go through: ${devices.joinToString { visible(it.name) }}. None of them says it's on the network of ${visible(host).take(100)}.")
    }

    private fun host(args: JsonObject): String = args.text("host")?.trim()?.trim('[', ']')?.takeIf { HOST.matches(it) } ?: throw ChatException("Give the address of one device, like 192.168.1.1.")
    private fun port(args: JsonObject) = args.text("port")?.let { it.toDoubleOrNull()?.toInt()?.takeIf { p -> p in 1..65535 } ?: throw ChatException("That isn't a port.") } ?: 22

    private suspend fun words(args: JsonObject): String? {
        val asked = listOfNotNull(args.text("login")?.trim()?.ifEmpty { null }, args.text("key")?.trim()?.ifEmpty { null }?.substringBefore('/')).distinct()
        if (asked.isEmpty()) return null
        val vault = vault ?: throw ChatException(NO_VAULT)
        return asked.map { "\"${visible(vault.item(it).title).take(100)}\"" }.joinToString(" and ")
    }

    private suspend fun login(args: JsonObject, host: String): Ssh.Login {
        val vault = vault ?: throw ChatException(NO_VAULT)
        val login = args.text("login")?.trim()?.ifEmpty { null }?.let { vault.login(vault.item(it), "sign in to $host") }
        val key = args.text("key")?.trim()?.ifEmpty { null }?.let { vault.field(vault.item(it.substringBefore('/')), it.substringAfter('/', "private_key"), "sign in to $host") }
        if (login?.password == null && key == null) throw ChatException("Signing in takes a login or a key from ${vault.name}. Find one with ${Vault.FIND}. If there's none, ask the person to save it there. Never ask for a password in the chat.")
        return Ssh.Login(args.text("user")?.trim()?.ifEmpty { null } ?: login?.user ?: throw ChatException("That login has no username, so say which one to use."), login?.password, key)
    }

    /** The key shown for a call that was asked about. */
    private val shown = ConcurrentHashMap<JsonObject, String>()

    /** Keys that weren't what they were before, by place. */
    private val changed = ConcurrentHashMap<String, String>()

    private suspend fun keyOf(device: Nearby, host: String, port: Int): String {
        var key = ""
        reach(device.id, host, port, 10_000) { key = Ssh.keyOf(host, port, it) }
        return key
    }

    private fun ssh() = Tool(
        USE_SSH, "Use SSH",
        "Signs in over SSH to something on the person's home network, like a router, switch or NAS, and runs a command there. Swarm signs in with a login from the person's password manager, which you never see. First read how it's set up now, then change only what was asked, and say how to undo it. The person is asked about each command.",
        schema(Triple("host", "string", "Its address, like 192.168.1.1"), Triple("command", "string", "The command"), Triple("login?", "string", "The id of the login, from ${Vault.FIND}"), Triple("key?", "string", "For a private key: the entry's id and field, like 3f2a91c0de/private_key"), Triple("user?", "string", "The username, if it isn't the login's"),
            Triple("port?", "integer", "22 unless set"), through, Triple("screen?", "boolean", "True for devices that only take commands typed at their own prompt. Then put each on a line of its own."), Triple("timeout_seconds?", "integer", "60 unless set, 600 at most")),
        doubt = { args, _ ->
            val host = host(args)
            val port = port(args)
            val device = device(args, host)
            val name = words(args) ?: throw ChatException(if (vault == null) NO_VAULT else "Say which login to use, by its id from ${Vault.FIND}.")
            val place = "$host:$port"
            val known = keys()[place]
            val other = changed[place]
            val now = other ?: known ?: keyOf(device, host, port)
            shown[args] = now
            Doubt("This signs in to $host with $name from ${vault!!.name}, through ${visible(device.name).take(60)}." + if (other != null) " CAREFUL: its key isn't the one it had last time. Unless you reset or updated it, something else may be pretending to be it, and would get the password. The new key is ${SftpDrive.fingerprint(Base64.getDecoder().decode(other))}" else if (known == null) " It's the first time, so check that its key is right if you can: ${SftpDrive.fingerprint(Base64.getDecoder().decode(now))}" else "",
                covers = listOf(listOf(device.id, place, args.text("login").orEmpty(), args.text("key").orEmpty(), args.text("user").orEmpty(), args.text("command").orEmpty(), args.text("screen").orEmpty()).joinToString("\n")), once = other != null, always = "Always allow this exact command there in this chat")
        },
        covers = { "nothing" },
    ) { args ->
        val host = host(args)
        val port = port(args)
        val command = args.text("command")?.ifBlank { null } ?: return@Tool ToolResult("There was no command.", failed = true)
        val device = device(args, host)
        val place = "$host:$port"
        val key = shown.remove(args) ?: keys()[place] ?: return@Tool ToolResult("Swarm hasn't signed in there before, so the person has to see this first. Try again.", failed = true)
        val login = login(args, host)
        var result: ToolResult? = null
        try {
            reach(device.id, host, port, 20_000) { result = Ssh.run(host, port, it, login, key, command, args.text("screen") == "true", (args.text("timeout_seconds")?.toDoubleOrNull()?.toLong() ?: 60).coerceIn(1, 600)) }
        } catch (e: Ssh.Strange) {
            changed[place] = e.key
            throw ChatException("$host has another key than when Swarm last signed in (now ${SftpDrive.fingerprint(Base64.getDecoder().decode(e.key))}), so nothing was sent. It may have been reset or updated, or it's something else at that address, or someone is pretending to be it. Tell the person. If they expected it, do the same again, and they'll be asked about the new key.", e)
        }
        learn(place, key)
        changed -= place
        result!!
    }

    private fun address(args: JsonObject): HttpUrl = args.text("url")?.trim()?.toHttpUrlOrNull() ?: throw ChatException("Give a full address, like http://192.168.1.1/status.")
    private fun method(args: JsonObject) = (args.text("method")?.trim()?.uppercase()?.ifEmpty { null } ?: "GET").also { if (it !in METHODS) throw ChatException("The method is one of ${METHODS.joinToString()}.") }

    private fun web() = Tool(
        OPEN_LOCAL, "Open an address at home",
        "Makes one web request to something on the person's home network, like the page or API of a router, printer or NAS, and returns the answer. For public addresses use other tools. The person is asked first.",
        schema(Triple("url", "string", "Full address"), Triple("method?", "string", "GET unless set"), Triple("body?", "string", "What to send"), Triple("type?", "string", "The kind of body, application/json unless set"), Triple("login?", "string", "The id of a login from ${Vault.FIND}, sent as basic authentication"), Triple("certificate?", "string", "Only after an answer that its certificate can't be checked: the fingerprint it gave"), through),
        doubt = { args, _ ->
            val url = address(args)
            val device = device(args, url.host)
            val login = args.text("login")?.trim()?.ifEmpty { null }
            val where = "${url.scheme}://${url.host}:${url.port}"
            val plain = method(args) == "GET" && login == null && args.text("body").isNullOrEmpty()
            val why = listOfNotNull("This goes to ${url.host} through ${visible(device.name).take(60)}.", words(args)?.let { "It's sent $it from ${vault?.name}" + if (url.isHttps) "." else ", and not encrypted." },
                args.text("certificate")?.ifBlank { null }?.let { "Nobody vouches for its certificate, which is usual for devices at home. Its fingerprint is ${visible(it).take(100)}" })
            Doubt(why.joinToString(" "), covers = listOf(if (plain) "${device.id} $where ${args.text("certificate").orEmpty()}" else "${device.id}\n$args"), always = if (plain) "Always allow reading from ${url.host} in this chat" else "Always allow this exact request in this chat")
        },
        covers = { "nothing" },
    ) { args ->
        val url = address(args)
        val device = device(args, url.host)
        val method = method(args)
        val login = args.text("login")?.trim()?.ifEmpty { null }?.let { id -> (vault ?: throw ChatException(NO_VAULT)).let { it.login(it.item(id), "open $url".take(200)) } }
        val body = args.text("body")
        val request = Request.Builder().url(url).method(method, if (method == "GET" || method == "HEAD") null else body.orEmpty().toRequestBody(null)).header("User-Agent", "Swarm")
        if (method != "GET" && method != "HEAD") try { request.header("Content-Type", args.text("type")?.ifBlank { null } ?: "application/json") } catch (_: IllegalArgumentException) { throw ChatException("That isn't a kind of body.") }
        login?.let { request.header("Authorization", Credentials.basic(it.user.orEmpty(), it.password.orEmpty(), Charsets.UTF_8)) }
        var result: ToolResult? = null
        reach(device.id, url.host, url.port, 15_000) { tunnel ->
            val pin = Pin(args.text("certificate")?.trim()?.ifEmpty { null })
            try {
                result = client(tunnel, pin).fetch(request.build(), url.host) { response ->
                    val type = response.body.contentType()
                    val text = if (method == "HEAD") "" else response.peekBody(3L * 1024 * 1024).string()
                    val moved = response.header("Location")?.let { url.resolve(it) }
                    val readable = type == null || type.type == "text" || listOf("json", "xml", "javascript").any { it in type.subtype }
                    ToolResult("HTTP ${response.code}" + (if (moved != null) ", moved to $moved" else "") + "\n\n" + if (readable) shorten(if (type?.subtype?.contains("html") == true) htmlToText(text) else text) else "That's a $type file, not text.", failed = response.code >= 400)
                }
            } catch (e: ChatException) {
                val seen = pin.seen
                if (seen == null || !e.comesFrom<SSLException>()) throw e
                result = ToolResult(if (pin.wanted == null) "Nothing was sent, because nobody vouches for the certificate of ${url.host}. That's usual for devices at home. To go on, ask for the same again with certificate set to $seen" else "Nothing was sent, because ${url.host} has another certificate now: $seen", failed = true)
            }
        }
        result!!
    }

    /** Trusts who the system trusts, or one certificate the person was shown. */
    private class Pin(val wanted: String?) : X509TrustManager {
        @Volatile var seen: String? = null
        private val usual = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run { init(null as KeyStore?); trustManagers.filterIsInstance<X509TrustManager>().first() }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, kind: String?) = throw CertificateException()
        override fun checkServerTrusted(chain: Array<out X509Certificate>, kind: String?) {
            val print = Base64.getEncoder().withoutPadding().encodeToString(sha256(chain[0].encoded))
            seen = print
            if (wanted == null) usual.checkServerTrusted(chain, kind) else if (!MessageDigest.isEqual(print.encodeToByteArray(), wanted.trimEnd('=').encodeToByteArray())) throw CertificateException("Another certificate")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = usual.acceptedIssuers
    }

    /** Not from [baseHttp], whose rules are about where the server itself may go. This one can't go anywhere but down [tunnel]. */
    private fun client(tunnel: Tunnel, pin: Pin): OkHttpClient = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS)
        .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getByAddress(hostname, byteArrayOf(0, 0, 0, 0))) })
        .socketFactory(object : javax.net.SocketFactory() {
            override fun createSocket() = tunnel.socket()
            override fun createSocket(host: String?, port: Int) = throw IOException()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int) = throw IOException()
            override fun createSocket(host: InetAddress?, port: Int) = throw IOException()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int) = throw IOException()
        })
        .sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(pin), null) }.socketFactory, pin)
        // The one certificate the person was shown says enough, whatever name is in it.
        .apply { if (pin.wanted != null) hostnameVerifier { _, _ -> true } }
        .build()

    private fun find() = Tool(
        FIND_ON_NETWORK, "Look around the network",
        "Finds out what answers on the person's home network: tries ports on one address, or on a range like 192.168.1.0/24. Only says what's open.",
        schema(Triple("where", "string", "An address, or a range of at most 256"), Triple("ports?", "string", "Up to 10, with commas. 22,80,443 unless set."), through),
        doubt = { args, _ ->
            val where = args.text("where").orEmpty().trim()
            val device = device(args, where)
            Doubt("This tries what's open at ${visible(where).take(100)}, through ${visible(device.name).take(60)}.", covers = listOf("${device.id} $where"), always = "Always allow looking there in this chat")
        },
        covers = { "nothing" },
    ) { args ->
        val where = args.text("where").orEmpty().trim()
        val hosts = if ('/' in where) Networks.all(where) ?: throw ChatException("That's too many, or not a range. Try one like 192.168.1.0/24.") else listOf(where.takeIf { HOST.matches(it) } ?: throw ChatException("That isn't an address."))
        val ports = (args.text("ports")?.ifBlank { null } ?: "22,80,443").split(',', ' ').filter { it.isNotBlank() }.map { it.trim().toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: throw ChatException("The ports are numbers with commas.") }.distinct()
        if (ports.size > 10) throw ChatException("That's more than 10 ports.")
        val device = device(args, where)
        val few = Semaphore(32)
        val open = coroutineScope {
            hosts.flatMap { host -> ports.map { port -> async { few.withPermit { var yes = false; try { reach(device.id, host, port, 1_500) { yes = true } } catch (e: ChatException) { if (e.comesFrom<UnreachableException>()) throw e }; if (yes) host to port else null } } } }.awaitAll().filterNotNull()
        }
        ToolResult(if (open.isEmpty()) "Nothing answers there on ${ports.joinToString()}." else open.groupBy({ it.first }, { it.second }).entries.joinToString("\n") { (host, all) -> "$host: ${all.joinToString()}" })
    }

    fun all(): List<Tool> = listOf(ssh(), web(), find())

    private companion object {
        val HOST = Regex("[A-Za-z0-9]([A-Za-z0-9._:-]{0,252}[A-Za-z0-9])?")
        val METHODS = listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
        const val NO_VAULT = "No password manager is connected, so Swarm has nothing to sign in with. The person can connect Proton Pass in Settings, under Tools. Never ask for a password in the chat."
    }
}
