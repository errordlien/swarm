package app.swarm.core

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/*
 * With a server that does the work of the chats, the apps only show them. What
 * the person says goes there as an [Ask.Work], and everything that happens in
 * any chat comes back over an [Ask.Live] that stays open. Chats still travel
 * through [ChatSync] too, which carries what the person changes in the app.
 */
internal class Live(private val state: MutableStateFlow<SwarmState>, private val sync: ChatSync) {
    /** Replies that the server is writing, as far as this app has heard. */
    @Volatile var going: Set<String> = emptySet()

    /** The server's end: tells an app how all chats are, until it hangs up or chats aren't [shared] with it any more. */
    suspend fun tell(me: String, ask: Ask.Live, wire: Wire, shared: () -> Boolean) = coroutineScope {
        val turn = Mutex()
        val saying = launch { while (true) { delay(BEAT_MS); turn.withLock { wire.send(Told.Ok) } } }
        val sent = HashMap<String, Conversation>()
        var waiting: Told.Waiting? = null
        var settings: Map<String, JsonObject>? = null
        var services: Told.Services? = null
        var first = true
        var newsTo = ask.news
        var open: Set<Long>? = null
        state.takeWhile { shared() }.collect { s ->
            turn.withLock {
                // Before the chats, so the app knows that it needn't look for news in those.
                newsTo?.let { since -> s.told(since).let { if (it.news.isNotEmpty() || it.open != open) { wire.send(it); newsTo = maxOf(since, it.upTo); open = it.open } } }
                val gone = sent.keys - s.chats.keys
                if (gone.isNotEmpty()) { sent -= gone; gone.filter(::isWatchChat).ifEmpty { null }?.let { wire.send(Told.Gone(it)) } }
                for ((id, chat) in s.chats) {
                    val before = sent[id]
                    if (before === chat) continue
                    sent[id] = chat
                    if (!first || chat.busy || ask.prints[id].let { it == null || it != sync.print(me, id, chat) }) news(me, before, chat)?.let { wire.send(it) }
                }
                val now = Told.Waiting(s.settings.mail, s.settings.awaited)
                if (now != waiting) { waiting = now; wire.send(now) }
                val set = s.settings.hive?.sections
                if (set != null && set != settings) { settings = set; wire.send(Told.Settings(set)) }
                val able = Told.Services(s.settings.servers.filter { it.on }.associate { it.id to it.tools }, s.withKey.filterTo(HashSet()) { it.endsWith(SwarmController.SIGN_IN) }, s.vaultName?.let { HomeVault(it, s.settings.vault, s.vaultBusy, s.vaultNote) })
                if (able != services) { services = able; wire.send(able) }
                if (first) { first = false; wire.send(Told.Caught) }
            }
            // Changes meanwhile go together in the next one.
            delay(PACE_MS)
        }
        turn.withLock { saying.cancel() }
    }

    /** What's different since [before], or null if nothing an app would see. */
    private fun news(me: String, before: Conversation?, chat: Conversation): Told? {
        if (before == null) return with(ChatSync) { Told.Chat(chat.shared(me)) }
        val had = before.messages.associateBy { it.id }
        val new = chat.messages.filter { had[it.id] != it }
        val same = chat.copy(messages = emptyList()) == before.copy(messages = emptyList())
        if (new.isEmpty() && same) return null
        new.singleOrNull()?.takeIf { same }?.let { m ->
            val old = had[m.id]
            if (old != null && m.text.startsWith(old.text) && m.reasoning.startsWith(old.reasoning) && m.copy(text = old.text, reasoning = old.reasoning) == old)
                return Told.Grew(chat.id, m.id, m.text.substring(old.text.length), m.reasoning.substring(old.reasoning.length))
        }
        return with(ChatSync) { Told.Chat(chat.copy(messages = new).shared(me)) }
    }

    /**
     * The app's end. Returns once the server has nothing more to say, or throws
     * when it can't be heard any more. [onChat] gets the id of each chat that's different.
     */
    suspend fun hear(me: String, ask: Ask.Live, wire: Wire, onChat: suspend (String) -> Unit, onSettings: suspend (Map<String, JsonObject>) -> Unit, onNews: suspend (Told.News) -> Unit = {}, onCaught: suspend () -> Unit) {
        wire.send(ask)
        going = emptySet()
        val heard = HashSet<String>()
        while (true) when (val told = withTimeoutOrNull(SILENT_MS) { wire.told() } ?: throw UnreachableException()) {
            is Told.Chat -> {
                val (on, off) = told.chat.messages.partition { it.state == MessageState.STREAMING }
                going = going - off.map { it.id }.toSet() + on.map { it.id }
                heard += told.chat.id
                if (sync.show(me, told.chat)) onChat(told.chat.id)
            }
            is Told.Gone -> forget(told.chats.filter(::isWatchChat), onChat)
            is Told.Grew -> { grow(told); onChat(told.chatId) }
            is Told.Waiting -> state.update { it.copy(settings = it.settings.copy(mail = told.mail, awaited = told.awaited)) }
            is Told.Settings -> onSettings(told.sections)
            is Told.News -> onNews(told)
            // Those at home are this device's own to ask.
            is Told.Services -> state.update { s -> s.copy(homeKeys = told.signedIn, homeVault = told.vault, settings = s.settings.copy(servers = s.settings.servers.map { if (it.public) it.copy(tools = told.tools[it.id] ?: it.tools) else it })) }
            Told.Caught -> { forget(state.value.chats.keys.filter { isWatchChat(it) && it !in heard }, onChat); onCaught() }
            is Told.No -> throw ChatException(told.reason)
            else -> Unit
        }
    }

    private suspend fun forget(chats: List<String>, onChat: suspend (String) -> Unit) {
        if (chats.isEmpty()) return
        state.update { it.copy(chats = it.chats - chats.toSet(), openId = it.openId.takeIf { id -> id !in chats }) }
        chats.forEach { onChat(it) }
    }

    private fun grow(more: Told.Grew) = state.update { s ->
        val chat = s.chats[more.chatId] ?: return@update s
        val reply = chat.messages.firstOrNull { it.id == more.messageId } ?: return@update s
        s.copy(chats = s.chats + (chat.id to chat.replace(reply.copy(text = reply.text + more.text, reasoning = reply.reasoning + more.reasoning))))
    }

    companion object {
        fun SwarmState.told(since: Long) = Told.News(news.filter { it.id > since }, news.filter { it.question != null }.mapTo(HashSet()) { it.id }, maxOf(since, news.lastOrNull()?.id ?: 0))
        private const val PACE_MS = 80L
        private const val BEAT_MS = 15_000L
        /** A few beats, as a phone may have slept through one. */
        private const val SILENT_MS = 50_000L
    }
}
