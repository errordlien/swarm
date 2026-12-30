package app.swarm.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

data class SwarmState(
    val loaded: Boolean = false,
    val chats: Map<String, Conversation> = emptyMap(),
    /** Null is a new chat that hasn't been sent yet. */
    val openId: String? = null,
    val settings: Settings = Settings(),
    /** Providers with a saved key. The keys themselves never reach the screen. */
    val withKey: Set<String> = emptySet(),
    /** The model picked for a new chat, before its first message. */
    val draftModel: ModelRef? = null,
    /** Something to tell the person once. */
    val alert: String? = null,
) {
    val open: Conversation? get() = openId?.let(chats::get)
    val model: ModelRef? get() = (open?.model ?: draftModel ?: settings.model)?.takeIf { ref -> settings.providers.any { it.id == ref.providerId } }
    val list: List<Conversation> get() = chats.values.sortedByDescending { it.updatedAt }
    val replying: Boolean get() = open?.messages?.any { it.state == MessageState.STREAMING } == true
}

/** Everything the screens can do. Safe to call from the main thread. */
class SwarmController(
    private val store: ChatStore,
    private val secrets: SecretStore,
    private val scope: CoroutineScope,
    private val client: ChatClient = ChatClient(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutable = MutableStateFlow(SwarmState())
    val state: StateFlow<SwarmState> = mutable.asStateFlow()

    private val keys = ConcurrentHashMap<String, String>()
    private val replies = ConcurrentHashMap<String, Job>()
    private val disk = Mutex()

    init {
        scope.launch(Dispatchers.IO) {
            disk.withLock {
                val settings = store.loadSettings()
                val chats = store.loadChats()
                runCatching { secrets.read()?.let { Json.decodeFromString(KEYS, it) } }.getOrNull()?.let(keys::putAll)
                store.pruneFiles(chats.flatMap { c -> c.messages.flatMap { m -> m.attachments.map { it.id } } }.toSet())
                mutable.update { it.copy(loaded = true, settings = settings, chats = chats.associateBy { c -> c.id }, withKey = keys.keys.toSet()) }
            }
        }
    }

    // Chats

    fun open(id: String?, messageId: String? = null) {
        mutable.update { s ->
            val chat = id?.let(s.chats::get)
            val shown = if (chat != null && messageId != null && chat.path().none { it.id == messageId }) chat.showing(messageId) else chat
            s.copy(openId = chat?.id, draftModel = null, chats = if (shown != null) s.chats + (shown.id to shown) else s.chats)
        }
    }

    fun rename(id: String, title: String) {
        val clean = title.trim().ifEmpty { return }
        change(id) { it.copy(title = clean) }
    }

    fun delete(id: String) {
        replies.remove(id)?.cancel()
        mutable.update { it.copy(chats = it.chats - id, openId = it.openId.takeIf { open -> open != id }) }
        scope.launch(Dispatchers.IO) { disk.withLock { store.deleteChat(id) } }
    }

    fun pickModel(ref: ModelRef) {
        val id = state.value.openId
        mutable.update { it.copy(draftModel = if (id == null) ref else it.draftModel, settings = it.settings.copy(model = ref)) }
        if (id != null) change(id) { it.copy(model = ref) }
        saveSettings()
    }

    fun showVersion(messageId: String) {
        val id = state.value.openId ?: return
        if (!state.value.replying) change(id) { it.showing(messageId) }
    }

    /** Returns false, leaving what was typed alone, when it can't be sent yet. */
    fun send(text: String, attachments: List<Attachment> = emptyList()): Boolean {
        val s = state.value
        val model = s.model ?: return alert("Pick a model first.")
        if (text.isBlank() && attachments.isEmpty()) return false
        val chat = s.open ?: Conversation(
            title = titleFor(text, attachments), createdAt = now(), updatedAt = now(), model = model,
        )
        return ask(chat, Message(parentId = chat.leafId, role = Role.USER, text = text.trim(), attachments = attachments, createdAt = now()), model)
    }

    /** Sends a changed copy of [message] as a new version. The old one stays, one tap away. */
    fun edit(message: Message, text: String): Boolean {
        val s = state.value
        val chat = s.open ?: return false
        val model = s.model ?: return alert("Pick a model first.")
        if (text.isBlank() && message.attachments.isEmpty()) return false
        return ask(chat, Message(parentId = message.parentId, role = Role.USER, text = text.trim(), attachments = message.attachments, createdAt = now()), model)
    }

    /** Asks for another version of a reply, from whichever model is picked now. */
    fun retry(reply: Message): Boolean {
        val s = state.value
        val chat = s.open ?: return false
        val model = s.model ?: return alert("Pick a model first.")
        return ask(chat.copy(leafId = reply.parentId), null, model)
    }

    fun stop() {
        state.value.openId?.let(replies::get)?.cancel()
    }

    private fun ask(chat: Conversation, message: Message?, model: ModelRef): Boolean {
        val provider = state.value.settings.providers.firstOrNull { it.id == model.providerId } ?: return alert("Pick a model first.")
        // Going by what's on screen, so a new message can go out while the last reply is still being saved.
        if (state.value.chats[chat.id]?.messages.orEmpty().any { it.state == MessageState.STREAMING }) return false
        val at = now()
        val reply = Message(
            parentId = message?.id ?: chat.leafId, role = Role.ASSISTANT, text = "", model = model,
            // Sorts after the message it answers, even within one millisecond.
            createdAt = at + 1, state = MessageState.STREAMING,
        )
        val started = chat.copy(
            messages = chat.messages + listOfNotNull(message, reply), leafId = reply.id, updatedAt = at, model = model,
        )
        val history = started.path(reply.parentId)
        val job = scope.launch(start = CoroutineStart.LAZY) { receive(started.id, reply, provider, model.model, history) }
        replies[chat.id] = job
        job.invokeOnCompletion {
            replies.remove(chat.id, job)
            // Stopped before it even began.
            mutable.update { s ->
                val current = s.chats[started.id] ?: return@update s
                val left = current.messages.firstOrNull { it.id == reply.id && it.state == MessageState.STREAMING } ?: return@update s
                s.copy(chats = s.chats + (current.id to current.replace(left.copy(state = MessageState.STOPPED, notice = "Stopped."))))
            }
        }
        mutable.update { it.copy(chats = it.chats + (started.id to started), openId = started.id, draftModel = null) }
        job.start()
        return true
    }

    private suspend fun receive(chatId: String, blank: Message, provider: Provider, model: String, history: List<Message>) {
        val text = StringBuilder()
        val reasoning = StringBuilder()
        var last = blank
        fun show(state: MessageState, notice: String? = null) {
            val next = synchronized(text) { blank.copy(text = text.toString(), reasoning = reasoning.toString(), state = state, notice = notice) }
            if (next != last) {
                last = next
                mutable.update { s -> s.chats[chatId]?.let { s.copy(chats = s.chats + (chatId to it.replace(next))) } ?: s }
            }
        }
        save(chatId)
        var finish: String? = null
        try {
            val messages = withContext(Dispatchers.IO) { payload(state.value.settings.instructions, history) }
            coroutineScope {
                // Redraw a few times a second, however fast the words arrive.
                val screen = launch {
                    var ticks = 0
                    while (true) {
                        delay(REDRAW_MS)
                        show(MessageState.STREAMING)
                        if (++ticks % SAVE_EVERY == 0) save(chatId)
                    }
                }
                client.chat(provider, keys[provider.id], model, messages).collect { event ->
                    when (event) {
                        is ChatEvent.Text -> synchronized(text) { text.append(event.text) }
                        is ChatEvent.Reasoning -> synchronized(text) { reasoning.append(event.text) }
                        is ChatEvent.Finished -> finish = event.reason
                    }
                }
                screen.cancel()
            }
            when {
                finish == "length" -> show(MessageState.STOPPED, "The model hit its length limit.")
                finish == "content_filter" -> show(MessageState.STOPPED, "The provider's filter stopped this reply.")
                text.isEmpty() -> show(MessageState.FAILED, "The model sent back an empty reply.")
                else -> show(MessageState.DONE)
            }
        } catch (e: CancellationException) {
            show(MessageState.STOPPED, "Stopped.")
            throw e
        } catch (e: Exception) {
            show(MessageState.FAILED, (e as? ChatException)?.message ?: "Something went wrong: ${e.message ?: e::class.simpleName}")
        } finally {
            withContext(NonCancellable) { save(chatId) }
        }
    }

    private fun payload(instructions: String, history: List<Message>): List<JsonObject> = buildList {
        if (instructions.isNotBlank()) add(entry("system", instructions.trim()))
        for (message in history) {
            if (message.role == Role.ASSISTANT) {
                if (message.text.isNotBlank()) add(entry("assistant", message.text))
                continue
            }
            val text = StringBuilder()
            val images = mutableListOf<JsonObject>()
            for (file in message.attachments) {
                val bytes = store.readFile(file.id) ?: throw ChatException("\"${file.name}\" is no longer on this device.")
                when (file.kind) {
                    AttachmentKind.TEXT -> text.append("File: ${file.name}\n\n${bytes.decodeToString()}\n\n---\n\n")
                    AttachmentKind.IMAGE -> images += buildJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") { put("url", "data:${file.mime};base64,${Base64.getEncoder().encodeToString(bytes)}") }
                    }
                }
            }
            text.append(message.text)
            if (images.isEmpty()) {
                add(entry("user", text.toString()))
            } else {
                val words = if (text.isBlank()) emptyList() else listOf(buildJsonObject { put("type", "text"); put("text", text.toString()) })
                add(buildJsonObject { put("role", "user"); put("content", JsonArray(words + images)) })
            }
        }
    }

    private fun entry(role: String, text: String) = buildJsonObject { put("role", role); put("content", text) }

    // Files

    /** Keeps a copy of a picked file, or throws a [ChatException] saying why it can't be sent. */
    suspend fun attach(name: String, mime: String?, bytes: ByteArray): Attachment = withContext(Dispatchers.IO) {
        val image = imageType(bytes)
        when {
            image != null && bytes.size > MAX_IMAGE -> throw ChatException("\"$name\" is over 20 MB.")
            image != null -> store.addFile(name, image, bytes, AttachmentKind.IMAGE)
            !isText(bytes) -> throw ChatException("Swarm can't read \"$name\" yet. Pictures, text and code work.")
            bytes.size > MAX_TEXT -> throw ChatException("\"$name\" is over 1 MB of text, more than most models can take.")
            else -> store.addFile(name, mime?.takeIf { it.startsWith("text/") } ?: "text/plain", bytes, AttachmentKind.TEXT)
        }
    }

    suspend fun file(id: String): ByteArray? = withContext(Dispatchers.IO) { store.readFile(id) }

    // Settings

    fun setInstructions(text: String) {
        mutable.update { it.copy(settings = it.settings.copy(instructions = text)) }
        saveSettings()
    }

    /**
     * Checks the provider answers, then saves it and returns its models. A null
     * [key] keeps the saved one, but only while the address stays the same, so a
     * key can't be sent somewhere it wasn't meant for.
     */
    suspend fun saveProvider(provider: Provider, key: String?): List<String> {
        val before = state.value.settings.providers.firstOrNull { it.id == provider.id }
        val use = key?.trim() ?: keys[provider.id]?.takeIf { before?.baseUrl == provider.baseUrl }
        val models = client.models(provider, use)
        if (use.isNullOrEmpty()) keys.remove(provider.id) else keys[provider.id] = use
        mutable.update { s ->
            val known = s.settings.providers.any { it.id == provider.id }
            val providers = if (known) s.settings.providers.map { if (it.id == provider.id) provider else it } else s.settings.providers + provider
            val model = s.settings.model ?: models.singleOrNull()?.let { ModelRef(provider.id, it) }
            s.copy(settings = s.settings.copy(providers = providers, model = model, models = s.settings.models + (provider.id to models)), withKey = keys.keys.toSet())
        }
        // Closing the dialog now mustn't leave the key behind.
        withContext(NonCancellable) { saveKeys() }
        saveSettings()
        return models
    }

    suspend fun refreshModels(provider: Provider) {
        val models = client.models(provider, keys[provider.id])
        mutable.update { it.copy(settings = it.settings.copy(models = it.settings.models + (provider.id to models))) }
        saveSettings()
    }

    fun removeProvider(id: String) {
        keys.remove(id)
        mutable.update { s ->
            s.copy(
                settings = s.settings.copy(
                    providers = s.settings.providers.filter { it.id != id },
                    models = s.settings.models - id,
                    model = s.settings.model?.takeIf { it.providerId != id },
                ),
                withKey = keys.keys.toSet(),
            )
        }
        scope.launch { saveKeys() }
        saveSettings()
    }

    fun dismissAlert() = mutable.update { it.copy(alert = null) }

    private fun alert(text: String): Boolean {
        mutable.update { it.copy(alert = text) }
        return false
    }

    // Saving. Each writes whatever is current when its turn comes, so order can't matter.

    private fun change(id: String, edit: (Conversation) -> Conversation) {
        mutable.update { s -> s.chats[id]?.let { s.copy(chats = s.chats + (id to edit(it))) } ?: s }
        scope.launch { save(id) }
    }

    private suspend fun save(id: String) = guarded { state.value.chats[id]?.let(store::saveChat) }

    private fun saveSettings() {
        scope.launch { guarded { store.saveSettings(state.value.settings) } }
    }

    private suspend fun saveKeys() = guarded { secrets.write(Json.encodeToString(KEYS, keys.toMap())) }

    private suspend fun guarded(write: () -> Unit) = withContext(Dispatchers.IO) {
        disk.withLock {
            runCatching(write).onFailure { alert("Couldn't save to this device: ${it.message}") }
        }
        Unit
    }

    companion object {
        private val KEYS = MapSerializer(String.serializer(), String.serializer())
        private const val REDRAW_MS = 60L
        private const val SAVE_EVERY = 50
        private const val MAX_IMAGE = 20 * 1024 * 1024
        private const val MAX_TEXT = 1024 * 1024
        /** Nothing bigger can be attached, so pickers needn't read it. */
        const val MAX_FILE = MAX_IMAGE.toLong()

        internal fun titleFor(text: String, attachments: List<Attachment>): String {
            val line = text.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: attachments.firstOrNull()?.name ?: "New chat"
            if (line.length <= 60) return line
            return line.take(60).substringBeforeLast(' ').trimEnd(',', '.', ' ') + "…"
        }

        /** Going by the bytes, not the name. These four are what vision models accept. */
        internal fun imageType(b: ByteArray): String? {
            fun at(i: Int, s: String) = b.size >= i + s.length && s.indices.all { b[i + it] == s[it].code.toByte() }
            return when {
                b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
                at(1, "PNG\r\n") -> "image/png"
                at(0, "GIF8") -> "image/gif"
                at(0, "RIFF") && at(8, "WEBP") -> "image/webp"
                else -> null
            }
        }

        private fun isText(bytes: ByteArray): Boolean = bytes.none { it == 0.toByte() } &&
            runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.isSuccess
    }
}
