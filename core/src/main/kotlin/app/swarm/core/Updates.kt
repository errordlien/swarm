package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.concurrent.TimeUnit

/** A newer Swarm. [build] rises with each one, so it decides what's newer. */
data class Update(val version: String, val build: Int, val size: Long, val sha256: String)

sealed interface UpdateState {
    /** Not looked yet since Swarm was opened. */
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    /** Waits for the person before downloading. */
    data class Available(val update: Update) : UpdateState
    data class Downloading(val update: Update, val percent: Int) : UpdateState
    /** Downloaded and checked. */
    data class Ready(val update: Update) : UpdateState
    /** Swarm has to close now. */
    data class Installing(val update: Update) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Keeps an installed Swarm up to date with the nightly release on GitHub.
 * Beside each installer there is a note, signed with the key that signs the APK
 * (.github/scripts/SignUpdate.java). The Windows installer isn't code-signed, so
 * that note is what proves it's ours. Nothing is installed without the person.
 */
class Updater(
    val version: String,
    private val build: Int,
    /** The installer's name in the release. */
    private val file: String,
    /** Where downloads are kept until they're installed. */
    private val folder: File,
    private val scope: CoroutineScope,
    /** Downloads what it finds straight away. Not on a phone, which may be paying for its data. */
    private val eager: Boolean,
    /** Why the last install failed, if it did. */
    val lastFailure: String? = null,
    private val from: String = "$PAGE_BASE/download/nightly",
    private val signer: String = SIGNER,
    /** Hands the file to the system. True means Swarm has to close for it. */
    private val installer: (File, Update) -> Boolean,
) {
    private val now = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = now.asStateFlow()

    private val busy = Mutex()
    private var next = 0L
    private val http by lazy { baseHttp.newBuilder().followSslRedirects(false).readTimeout(60, TimeUnit.SECONDS).build() }

    /** Looks soon after Swarm opens and every few hours after that, for as long as this runs. */
    suspend fun run() {
        delay(FIRST)
        while (true) {
            // The clock may have been changed meanwhile.
            delay((next - System.currentTimeMillis()).coerceIn(0, EVERY))
            look()
        }
    }

    fun check() { scope.launch { look() } }

    /** Looks for a newer build. Does nothing while something else is going on. */
    suspend fun look() = working {
        val before = now.value
        if (before !is UpdateState.Ready && before !is UpdateState.Available) now.value = UpdateState.Checking
        next = System.currentTimeMillis() + EVERY
        try {
            val update = newest()
            when {
                // The release is made again for every build, so for a few minutes there is none, or not for this device yet.
                update == null -> now.value = if (before is UpdateState.Ready || before is UpdateState.Available) before else UpdateState.UpToDate
                update.build <= build -> { withContext(Dispatchers.IO) { tidy(null) }; now.value = UpdateState.UpToDate }
                withContext(Dispatchers.IO) { intact(update) } -> now.value = UpdateState.Ready(update)
                eager -> fetch(update)
                else -> now.value = UpdateState.Available(update)
            }
        } catch (e: ChatException) {
            next = System.currentTimeMillis() + AGAIN
            // What was found before is still good.
            now.value = if (before is UpdateState.Ready || before is UpdateState.Available) before else UpdateState.Failed(e.message!!)
        }
    }

    /** Downloads what was found. */
    fun download() {
        scope.launch {
            working {
                val update = (now.value as? UpdateState.Available)?.update ?: return@working
                try { fetch(update) } catch (e: ChatException) { now.value = UpdateState.Failed(e.message!!) }
            }
        }
    }

    fun install() {
        scope.launch {
            busy.withLock {
                val update = (now.value as? UpdateState.Ready)?.update ?: return@withLock
                now.value = try {
                    withContext(Dispatchers.IO) {
                        // It has been lying around since it was checked.
                        if (!intact(update)) throw ChatException("The downloaded update was changed or removed. Check again to get it.")
                        if (installer(place(update), update)) UpdateState.Installing(update) else UpdateState.Ready(update)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    UpdateState.Failed((e as? ChatException)?.message ?: "The update couldn't be started. You can install it from the release page instead.")
                }
            }
        }
    }

    private suspend fun working(block: suspend () -> Unit) {
        if (!busy.tryLock()) return
        val before = now.value
        try {
            block()
        } catch (e: CancellationException) {
            now.value = if (before is UpdateState.Ready || before is UpdateState.Available) before else UpdateState.Idle
            // On a phone, the person looked at something else for a moment.
            next = 0
            throw e
        } finally {
            busy.unlock()
        }
    }

    /** What the release has for this device, or null if there's nothing there. */
    private suspend fun newest(): Update? {
        val note = http.fetch(ask("$file.update"), "GitHub") { answer ->
            when {
                answer.code == 404 -> null
                !answer.isSuccessful -> throw ChatException("GitHub answered with an error (${answer.code}). Try again later.")
                else -> answer.source(MAX_NOTE).readUtf8()
            }
        } ?: return null
        return readUpdate(note, file, signer)
    }

    private suspend fun fetch(update: Update) {
        val target = place(update)
        val part = File(folder, "${target.name}.part")
        now.value = UpdateState.Downloading(update, 0)
        try {
            http.fetch(ask(file), "GitHub") { answer ->
                if (!answer.isSuccessful) throw ChatException("GitHub answered with an error (${answer.code}). Try again later.")
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(256 * 1024)
                var done = 0L
                val input = answer.body.byteStream()
                saving { folder.mkdirs(); part.outputStream() }.use { out ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        done += count
                        if (done > update.size) break
                        saving { out.write(buffer, 0, count) }
                        digest.update(buffer, 0, count)
                        now.value = UpdateState.Downloading(update, (done * 100 / update.size).toInt())
                    }
                }
                // Also when a newer build took its place meanwhile.
                if (done != update.size || digest.digest().hex() != update.sha256) throw ChatException("The download isn't the update it should be, so it was thrown away. Check again.")
            }
            withContext(Dispatchers.IO) {
                target.delete()
                if (!part.renameTo(target)) throw ChatException(NO_ROOM)
                tidy(target)
            }
        } finally {
            part.delete()
        }
        now.value = UpdateState.Ready(update)
    }

    private fun <T> saving(block: () -> T): T = try { block() } catch (e: IOException) { throw ChatException(NO_ROOM, e) }

    private fun ask(name: String) = Request.Builder().url("$from/$name").header("User-Agent", "Swarm").build()

    private fun place(update: Update) = File(folder, "${update.build}-$file")

    private fun intact(update: Update): Boolean {
        val here = place(update)
        if (here.length() != update.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(256 * 1024)
        return runCatching {
            here.inputStream().use { while (true) { val count = it.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) } }
            digest.digest().hex() == update.sha256
        }.getOrDefault(false)
    }

    private fun tidy(keep: File?) {
        folder.listFiles { f -> f != keep && (f.name.endsWith(file) || f.name.endsWith("$file.part")) }?.forEach { it.delete() }
    }

    companion object {
        private const val PAGE_BASE = "https://github.com/errordlien/swarm/releases"

        /** Where people read what's new, and find the installers. */
        const val PAGE = "$PAGE_BASE/tag/nightly"

        /** SHA-256 of the certificate every release is signed with. */
        private const val SIGNER = "73af919b334c17f57512514800898c85114c8ed7489e0f6c62223d561e262c79"

        private const val NO_ROOM = "The update couldn't be saved. This device may be out of space."
        private const val MAX_NOTE = 64 * 1024L
        private const val FIRST = 10_000L
        private const val EVERY = 2 * 60 * 60_000L
        private const val AGAIN = 15 * 60_000L
    }
}

/** Reads the note beside an installer, but only if the certificate with the fingerprint [signer] signed it, and it's about [file]. */
internal fun readUpdate(note: String, file: String, signer: String): Update {
    fun refuse(): Nothing = throw ChatException("The update isn't signed with Swarm's key, so it wasn't used.")
    val outer = parse(note) as? JsonObject ?: refuse()
    val inner = try {
        fun bytes(name: String) = Base64.getDecoder().decode(outer.text(name) ?: refuse())
        val certificate = bytes("certificate")
        if (MessageDigest.getInstance("SHA-256").digest(certificate).hex() != signer) refuse()
        val key = CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream()).publicKey
        val signed = bytes("signed")
        val good = Signature.getInstance(if (key.algorithm == "EC") "SHA256withECDSA" else "SHA256withRSA").run {
            initVerify(key)
            update(signed)
            verify(bytes("signature"))
        }
        if (!good) refuse()
        parse(signed.decodeToString()) as? JsonObject
    } catch (e: ChatException) {
        throw e
    } catch (e: Exception) {
        refuse()
    }
    val update = inner?.let {
        Update(it.text("version") ?: return@let null, it.text("build")?.toIntOrNull() ?: return@let null, it.text("size")?.toLongOrNull()?.takeIf { n -> n > 0 } ?: return@let null, it.text("sha256") ?: return@let null)
    }
    // Swapping the notes of two installers mustn't work.
    if (update == null || inner.text("file") != file) throw ChatException("The update isn't one for this device.")
    return update
}

private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
