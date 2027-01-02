package app.swarm.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps chats the same on linked devices. The two compare a fingerprint of
 * each chat, swap the ones that differ, and join each pair of copies. Both
 * come to the same result whichever goes first, so there's no main copy.
 */
internal class ChatSync(
    private val state: MutableStateFlow<SwarmState>,
    private val store: ChatStore,
    /** Saves these chats, or deletes the files of those that are gone. */
    private val onChanged: suspend (Set<String>) -> Unit,
) {
    private val prints = ConcurrentHashMap<String, Pair<Conversation, String>>()

    /** Asks the device at the other end of [wire] to compare. [me] is this device. Stops once chats aren't [shared] any more. */
    suspend fun ask(me: String, wire: Wire, trusted: () -> Boolean, shared: () -> Boolean) {
        wire.send(Ask.Compare(overview(me), projects(), notes(), skills(), guides()))
        val told = when (val answer = wire.told()) {
            is Told.Differ -> answer
            is Told.No -> throw ChatException(answer.reason)
            else -> throw ChatException("That device gave an odd answer.")
        }
        bury(told.deleted)
        adopt(told.projects, told.notes, told.skills, me.takeIf { !trusted() }, told.guides)
        repeat(told.coming.size) { check(shared); receive(me, wire) }
        told.want.forEach { check(shared); send(me, it, wire) }
        wire.send(Ask.Buried(buried(told.coming), if (told.sameProjects) emptyList() else state.value.settings.projects, if (told.sameNotes) emptyList() else state.value.settings.notes, if (told.sameSkills) emptyList() else state.value.settings.skills, if (told.sameGuides) emptyList() else state.value.settings.guides))
        wire.end()
        wire.told()
    }

    suspend fun serve(me: String, ask: Ask.Compare, wire: Wire, trusted: () -> Boolean, shared: () -> Boolean) {
        val gone = buried(ask.chats.keys)
        val mine = overview(me)
        fun differs(id: String) = mine[id] != ask.chats[id] && mine[id] != BUSY && ask.chats[id] != BUSY
        val coming = mine.keys.filter(::differs)
        val want = ask.chats.keys.filter(::differs)
        val same = ask.projects == projects()
        // Blank from a device that's yet to be updated.
        val sameNotes = ask.notes.isEmpty() || ask.notes == notes()
        val sameSkills = ask.skills.isEmpty() || ask.skills == skills()
        val sameGuides = ask.guides.isEmpty() || ask.guides == guides()
        wire.send(Told.Differ(want, coming, gone, if (same) emptyList() else state.value.settings.projects, same, if (sameNotes) emptyList() else state.value.settings.notes, sameNotes, if (sameSkills) emptyList() else state.value.settings.skills, sameSkills, if (sameGuides) emptyList() else state.value.settings.guides, sameGuides))
        coming.forEach { check(shared); send(me, it, wire) }
        repeat(want.size) { check(shared); receive(me, wire) }
        (wire.ask(Wire.MAX_FRAME) as? Ask.Buried)?.let { bury(it.chats); adopt(it.projects, it.notes, it.skills, me.takeIf { !trusted() }, it.guides) }
        wire.send(Told.Ok)
    }

    private fun check(shared: () -> Boolean) { if (!shared()) throw ChatException("That device isn't sharing chats.") }

    /** Which of these were deleted here. */
    private fun buried(ids: Collection<String>) = state.value.run { ids.filter { it !in chats }.mapNotNull { id -> settings.deleted[id]?.let { id to it } }.toMap() }

    /** A fingerprint of every chat. One with a reply still arriving waits its turn. */
    private fun overview(me: String): Map<String, String> {
        // What a watch does stays where it does it. Its reports are in its channel.
        val chats = state.value.chats.filterKeys { !isWatchChat(it) }
        prints.keys.retainAll(chats.keys)
        return chats.mapValues { (id, chat) -> if (chat.busy) BUSY else print(me, id, chat) }
    }

    fun print(me: String, id: String, chat: Conversation): String = prints[id]?.takeIf { it.first === chat }?.second ?: print(chat.shared(me)).also { prints[id] = chat to it }

    private suspend fun send(me: String, id: String, wire: Wire) {
        val bytes = state.value.chats[id]?.takeIf { !it.busy }?.let { json.encodeToString(it.shared(me)).encodeToByteArray() }
        // Nothing, if it's been deleted since, or is too big to send at all.
        wire.send(bytes?.takeIf { it.size <= Wire.MAX_FRAME } ?: ByteArray(0))
    }

    private suspend fun receive(me: String, wire: Wire) {
        val bytes = wire.read(Wire.MAX_FRAME)
        if (bytes.isEmpty()) return
        val theirs = json.decodeFromString<Conversation>(bytes.decodeToString())
        if (take(me, theirs) == true) onChanged(setOf(theirs.id))
    }

    /** Joins their copy of a chat into the one here. True if that changed it, which still has to be saved. Null if a reply is being written in it, so it has to wait. */
    fun take(me: String, theirs: Conversation): Boolean? {
        // The id becomes a file's name.
        if (!ID.matches(theirs.id) || theirs.busy || theirs.isWatch) return false
        var changed: Boolean? = false
        state.update { s ->
            changed = false
            val mine = s.chats[theirs.id]
            if (mine?.busy == true) {
                changed = null
                return@update s
            }
            if (theirs.gone(s.settings.deleted[theirs.id])) return@update s
            val joined = (if (mine == null) theirs else join(mine.shared(me), theirs)).local(me)
            if (joined == mine) return@update s
            changed = true
            s.copy(chats = s.chats + (joined.id to joined))
        }
        return changed
    }

    /** What a server needn't send, for [Ask.Live]. */
    fun prints(me: String): Map<String, String> = overview(me).filterValues { it != BUSY }

    /** Shows a chat the way the server that works on it says it is. Its word on a message is the last. False if it's been deleted here. */
    fun show(me: String, theirs: Conversation): Boolean {
        if (!ID.matches(theirs.id)) return false
        var shown = false
        state.update { s ->
            shown = theirs.id !in s.settings.deleted || s.chats.containsKey(theirs.id) || !theirs.gone(s.settings.deleted[theirs.id])
            if (!shown) return@update s
            val mine = s.chats[theirs.id] ?: return@update s.copy(chats = s.chats + (theirs.id to theirs.local(me)))
            val new = theirs.messages.associateBy { it.id }
            val all = mine.shared(me).let { it.copy(messages = (it.messages.filter { m -> m.id !in new } + theirs.messages).sortedWith(inOrder)) }
            s.copy(chats = s.chats + (mine.id to join(all, theirs.copy(messages = all.messages)).local(me)))
        }
        return shown
    }

    /** Deletes what was deleted elsewhere, except chats that have been added to since. */
    suspend fun bury(deleted: Map<String, Set<String>>) {
        if (deleted.isEmpty()) return
        var gone = emptySet<String>()
        var news = false
        state.update { s ->
            val all = s.settings.deleted + deleted.mapValues { (id, messages) -> s.settings.deleted[id].orEmpty() + messages }
            gone = deleted.keys.filterTo(HashSet()) { id -> s.chats[id]?.let { !it.busy && it.gone(all[id]) } == true }
            news = gone.isNotEmpty() || all != s.settings.deleted
            val open = s.open?.takeIf { it.id in gone }
            if (!news) s else s.copy(
                chats = s.chats - gone, openId = s.openId.takeIf { open == null }, settings = s.settings.copy(deleted = all),
                alert = if (open != null) "\"${open.title}\" was deleted on another device." else s.alert,
            )
        }
        if (news) onChanged(gone)
    }

    private fun projects() = print(json.encodeToString(state.value.settings.projects.sortedBy { it.id }))

    private fun notes() = print(json.encodeToString(state.value.settings.notes.sortedBy { it.id }))

    private fun skills() = print(json.encodeToString(state.value.settings.skills.sortedBy { it.id }))

    private fun guides() = print(json.encodeToString(state.value.settings.guides.sortedBy { it.id }))

    /**
     * Joins their projects, notes, skills and instruction files with the ones here. [barred] is this device's id if they
     * come from one that may not use its folders. A watch could get at those just the same, so
     * one that's new or changed waits for the person to resume it here.
     */
    suspend fun adopt(theirs: List<Project>, noted: List<Note>, skilled: List<Skill>, barred: String? = null, guided: List<Guide> = emptyList()) {
        var news = false
        fun Project.checked(s: Settings): Project {
            if (barred == null || links.none { it.id in s.held }) return this
            val before = s.projects.firstOrNull { it.id == id }?.watches.orEmpty().associateBy { it.id }
            fun Watch.asked() = copy(last = null, at = 0, wanted = 0, pick = pick.copy(at = 0))
            return copy(watches = watches.map { w -> if (w.on != barred || w.paused || w.gone || before[w.id]?.asked() == w.asked()) w else w.copy(paused = true, at = maxOf(w.at, w.at + 1)) })
        }
        state.update { s ->
            val joined = (s.settings.projects + theirs).groupBy { it.id }.values.map { it.reduce(Project::join).checked(s.settings) }
            val notes = (s.settings.notes + noted).groupBy { it.id }.values.map { it.reduce(Note::join) }
            val skills = (s.settings.skills + skilled).groupBy { it.id }.values.map { it.reduce(Skill::join) }
            val guides = if (guided.isEmpty()) s.settings.guides else joinGuides(s.settings.guides, guided)
            news = joined != s.settings.projects || notes != s.settings.notes || skills != s.settings.skills || guides != s.settings.guides
            if (news) s.copy(settings = s.settings.copy(projects = joined, notes = notes, skills = skills, guides = guides)) else s
        }
        if (news) onChanged(emptySet())
    }

    /** Attached files the chats mention that aren't on this device. */
    fun missingFiles(): Set<String> = files().filterTo(HashSet()) { !store.hasFile(it) }

    /** An attached file, if a chat or project uses it. */
    fun file(id: String): ByteArray? = if (id in files()) store.readFile(id) else null

    /** The ids of every attached file in use. */
    fun files() = state.value.chats.values.asSequence().flatMap { it.messages }.flatMap { it.files }.map { it.id }.plus(state.value.settings.projects.flatMap { p -> p.files.map { it.id } + p.docs.flatMap { it.files } }).toSet()

    companion object {
        private const val BUSY = ""
        private val ID = Regex("[0-9A-Za-z-]{1,64}")
        private val json = Json { ignoreUnknownKeys = true }
        private val inOrder = compareBy<Message>({ it.createdAt }, { it.id })

        /** Enough of an id to tell a chat's messages apart. */
        private fun mark(message: Message) = message.id.take(8)

        /** What to remember about a chat when it's deleted. */
        internal fun marks(chat: Conversation): Set<String> = chat.messages.mapTo(HashSet(), ::mark)

        /** Deleted, with nothing in it that the device deleting it hadn't seen. */
        private fun Conversation.gone(deleted: Set<String>?) = deleted != null && messages.all { mark(it) in deleted }

        internal fun print(chat: Conversation) = print(json.encodeToString(chat))

        internal fun print(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).take(16).joinToString("") { "%02x".format(it) }

        /** The chat as every device would write it: each model with its device's name, and messages in one order. */
        internal fun Conversation.shared(me: String): Conversation {
            fun ModelRef.named() = if (device == null) copy(device = me) else this
            return copy(changedAt = changed, model = model?.named(), runsOn = if (runsOn == HERE) me else runsOn, messages = messages.map { it.copy(model = it.model?.named()).browsing(HERE, me) }.sortedWith(inOrder))
        }

        /** The other way round, for keeping on this device. */
        internal fun Conversation.local(me: String): Conversation {
            fun ModelRef.here() = if (device == me) copy(device = null) else this
            return copy(model = model?.here(), runsOn = if (runsOn == me) HERE else runsOn, messages = messages.map { it.copy(model = it.model?.here()).browsing(me, HERE) })
        }

        private fun Message.browsing(from: String, to: String) =
            if (steps.none { step -> step.calls.any { it.browser == from } }) this else copy(steps = steps.map { step -> step.copy(calls = step.calls.map { if (it.browser == from) it.copy(browser = to) else it }) })

        /** Every message from both. The title comes from the last rename, the project from the last move, where it runs and whether it's archived from the last choice of those, and the model, folder and version shown from the last change to those. */
        internal fun join(a: Conversation, b: Conversation): Conversation {
            if (a == b) return a
            val newest = if (a.changed != b.changed) maxOf(a, b, compareBy { it.changed }) else maxOf(a, b, compareBy { json.encodeToString(it) })
            val titled = if (a.titledAt != b.titledAt) maxOf(a, b, compareBy { it.titledAt }) else newest
            val messages = (a.messages + b.messages).groupBy { it.id }.values
                // The same message only differs if something went wrong, or an older Swarm dropped the files its tools made. Any choice will do, if both make it.
                .map { copies -> copies.distinct().let { if (it.size == 1) it[0] else it.maxWith(compareBy({ m: Message -> m.files.size }, { m -> m.edits.count { it.state == EditState.UNDONE } }, { m -> json.encodeToString(m) })) } }
            val placed = if (a.projectAt != b.projectAt) maxOf(a, b, compareBy { it.projectAt }) else newest
            val tied = if (a.runsOnAt != b.runsOnAt) maxOf(a, b, compareBy { it.runsOnAt }) else newest
            val kept = if (a.archivedAt != b.archivedAt) maxOf(a, b, compareBy { it.archivedAt }) else newest
            val following = if (a.followsAt != b.followsAt) maxOf(a, b, compareBy { it.followsAt }) else newest
            val reminded = if (a.remindSetAt != b.remindSetAt) maxOf(a, b, compareBy { it.remindSetAt }) else newest
            val pulled = if (a.pullsAt != b.pullsAt) maxOf(a, b, compareBy { it.pullsAt }) else newest
            return newest.copy(pulls = pulled.pulls, pullsAt = pulled.pullsAt, remindAt = reminded.remindAt, remindSetAt = reminded.remindSetAt, follows = following.follows, followsAt = following.followsAt, archived = kept.archived, archivedAt = kept.archivedAt, runsOn = tied.runsOn, runsOnAt = tied.runsOnAt, projectId = placed.projectId, projectAt = placed.projectAt, title = titled.title, titledAt = titled.titledAt, messages = messages.sortedWith(inOrder), createdAt = minOf(a.createdAt, b.createdAt), updatedAt = maxOf(a.updatedAt, b.updatedAt), learnedAt = maxOf(a.learnedAt, b.learnedAt), seenAt = maxOf(a.seenAt, b.seenAt))
        }
    }
}
