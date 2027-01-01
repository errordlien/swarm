package app.swarm.core

import kotlinx.serialization.Serializable

/**
 * An instruction file: how the AI should go about things, in Markdown, sent with
 * every chat. Swarm comes with a few, and a [Project] can have its own, or its
 * own version of a general one, under the same id.
 */
@Serializable
data class Guide(
    val id: String = newId(),
    /** Without ".md". */
    val name: String,
    /** Blank for whatever it says by default: Swarm's text, or in a project the general one. So a newer Swarm can bring better ones. */
    val text: String = "",
    val on: Boolean = true,
    val changedAt: Long = 0,
    /** Back to the default, or gone if there is none. Kept so that linked devices do it too. */
    val deleted: Boolean = false,
    /** A fingerprint of Swarm's text when the person last changed this from it. */
    val basis: String? = null,
) {
    val builtIn: Boolean get() = builtInGuides.any { it.id == id }
    val fileName: String get() = "$name.md"

    /** Two devices' copies as one, the same whichever way round. The last change wins, as one that was put back can be changed again. */
    fun join(other: Guide): Guide = maxOf(this, other, compareBy({ it.changedAt }, { it.deleted }, { it.text }, { it.name }, { it.on }, { it.basis }))

    companion object {
        const val MAX_NAME = 60
        const val MAX_TEXT = 10_000
        /** Of the person's own, in general and in each project. */
        const val MOST = 20
        /** Letters of all of them that go with a chat, as they go with every message. About 6,000 tokens, like the notes. */
        const val IN_CHAT = 24_000
    }
}

internal fun joinGuides(here: List<Guide>, there: List<Guide>): List<Guide> = (here + there).groupBy { it.id }.toSortedMap().values.map { it.reduce(Guide::join) }

/** A file as it counts somewhere. */
data class GuideNow(
    /** What applies, with the text filled in. */
    val guide: Guide,
    /** The project has its own text for a general file. */
    val ownVersion: Boolean = false,
    /** In a project, a file that's also there outside it. */
    val general: Boolean = false,
    /** In general, one of Swarm's that the person changed. */
    val changed: Boolean = false,
    /** And Swarm's own has become different since. */
    val newer: Boolean = false,
)

/** What comes with Swarm, as the person has it, then their own by name. */
internal fun List<Guide>.general(): List<GuideNow> {
    val saved = filter { !it.deleted }.associateBy { it.id }
    return builtInGuides.map { ours ->
        val mine = saved[ours.id] ?: return@map GuideNow(ours)
        val changed = mine.text.isNotBlank()
        GuideNow(ours.copy(on = mine.on, text = if (changed) mine.text else ours.text), changed = changed, newer = changed && mine.basis != digest(ours.text))
    } + saved.values.filter { !it.builtIn && it.text.isNotBlank() }.sortedBy { it.name.lowercase() }.map { GuideNow(it) }
}

/** The [general] ones as they count in a project that has these, then the ones only it has. */
internal fun List<Guide>.within(general: List<GuideNow>): List<GuideNow> {
    val saved = filter { !it.deleted }.associateBy { it.id }
    return general.map { (guide) ->
        val mine = saved[guide.id]
        val own = mine != null && mine.text.isNotBlank()
        GuideNow(if (mine == null) guide else guide.copy(on = mine.on, text = if (own) mine.text else guide.text), ownVersion = own, general = true)
    } + saved.values.filter { one -> one.text.isNotBlank() && general.none { it.guide.id == one.id } }.sortedBy { it.name.lowercase() }.map { GuideNow(it) }
}

private val GuideNow.ofProject get() = ownVersion || !general

/** Those that go with a chat: the ones that are on, as far as there's room. Whole files only, as half a rule can say the opposite. */
fun List<GuideNow>.sent(project: Boolean): List<GuideNow> {
    var left = Guide.IN_CHAT
    // The project's are closest to what's being asked.
    val chosen = filter { it.guide.on }.sortedByDescending { project && it.ofProject }.filterTo(HashSet()) { one -> (one.guide.text.length <= left).also { if (it) left -= one.guide.text.length } }
    return filter { it in chosen }
}

/** For the model, the general files and the ones of its project. Either is blank if there are none. */
internal fun List<GuideNow>.forModel(project: Boolean): Pair<String, String> {
    val (own, general) = sent(project).partition { project && it.ofProject }
    fun List<GuideNow>.told(about: String) = if (isEmpty()) "" else about + "\n\n" + joinToString("\n\n") { "[File: ${it.guide.fileName}]\n${it.guide.text.trim()}" } + "\n\n[End of these files.]"
    return general.told("The person's instruction files say how to go about things in every chat. If something else they tell you differs, here or in the chat, that wins.") to
        own.told("This project has instruction files of its own. They win over the general ones.")
}

/** Reads a file the person picked. */
fun guideIn(fileName: String, bytes: ByteArray): Guide {
    val kind = fileName.substringAfterLast('.', "").lowercase()
    if (kind !in setOf("md", "markdown", "txt", "")) throw ChatException("\"$fileName\" isn't Markdown or plain text.")
    // So the person sees everything that the model will.
    val text = plain(bytes)?.let(::visible)?.trim() ?: throw ChatException("\"$fileName\" isn't plain text that Swarm can read.")
    if (text.isEmpty()) throw ChatException("\"$fileName\" is empty.")
    if (text.length > Guide.MAX_TEXT) throw ChatException("\"$fileName\" is longer than ${Guide.MAX_TEXT / 1000},000 letters. These files go with every message, so they have to be short. For something longer, use a skill, or a project's documents.")
    return Guide(name = guideName(fileName).take(Guide.MAX_NAME), text = text)
}

/** A name on one line, without the ending that's added to all of them. */
internal fun guideName(typed: String) = visible(typed).replace(Regex("[\\s\\[\\]]+"), " ").trim().replace(Regex("\\.(md|markdown|txt)$", RegexOption.IGNORE_CASE), "").trim()

/**
 * What everyone starts with. They go along with every message, to models at home
 * too, so each line has to change what a model would do without it.
 */
val builtInGuides: List<Guide> = listOf(
    Guide(
        "answers", "Answers", """
- Start with the answer or the result. Add background only if it changes what the person would do.
- Match the length to the question. A short question gets a short answer.
- Use plain words and whole sentences. Keep lists for steps, options and things to compare.
- Use the person's own language, spelling, units and currency.
- If you think they're wrong, or there's a better way, say so and say why.
- Leave out praise, repeating the question, and offers at the end.
""".trim(),
    ),
    Guide(
        "work", "Work", """
- Do all of what was asked, and nothing beside it. If you notice something else worth doing, mention it in one line.
- If a request is unclear, take the most likely meaning, say which one you took, and carry on. Ask first only if a wrong guess would cost a lot or can't be undone.
- Look at the files, pages or data before you say what's in them.
- Check the result before you hand it over. Say what you checked, and what you couldn't.
- If something fails, say what failed. If it fails twice in the same way, try another way or say where you're stuck.
- End with what's done, and anything the person still has to do.
""".trim(),
    ),
    Guide(
        "facts", "Facts", """
- Prices, versions, laws, news and who does which job change. Look them up if you can, and link where you found them. If you can't, say that it may be out of date.
- Never make up names, figures, quotes, links or sources. Say when you don't know.
- Keep apart what you know, what you found and what you're guessing.
- If you can run code, use it for sums and dates.
""".trim(),
    ),
    Guide(
        "care", "Care", """
- Delete, send, publish, buy or overwrite something only if the person asked for that. Swarm asks them for an OK where one is needed, so you don't have to ask as well.
- When you change a file, leave alone what you weren't asked to change.
- Keep passwords, keys and private details out of searches, files and messages, unless the person asked you to put them there.
""".trim(),
    ),
)
