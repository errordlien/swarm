package app.swarm.core

import kotlinx.serialization.Serializable

/** How a document was at some point. */
@Serializable
data class DocVersion(
    /** The SHA-256 of its text, which is in `projects/<project>/docs/`. */
    val file: String,
    val size: Long,
    val at: Long,
    /** The reply that wrote it, or blank for the person. */
    val by: String = "",
)

/**
 * One of a project's documents: Markdown that its chats and the person keep up
 * to date together. This says what there is, and goes wherever the [Project]
 * does. The text itself travels like an attached file.
 */
@Serializable
data class ProjectDoc(
    /** Like `architecture.md`. There's one of each name in a project, whatever its capitals. */
    val name: String,
    val file: String = "",
    val size: Long = 0,
    val at: Long = 0,
    val by: String = "",
    /** What it said before, newest first. */
    val past: List<DocVersion> = emptyList(),
    /** When one of this name was last deleted. Nothing from before that comes back. */
    val cleared: Long = 0,
    /** Only kept so that linked devices delete it too. */
    val gone: Boolean = false,
) {
    val key: String get() = name.lowercase()
    val version: DocVersion get() = DocVersion(file, size, at, by)
    /** Every text it needs kept. */
    val files: List<String> get() = if (gone) emptyList() else listOf(file) + past.map { it.file }

    /** Two devices' copies as one, the same whichever way round. What the older one said stays as an earlier version. */
    fun join(other: ProjectDoc): ProjectDoc {
        if (this == other) return this
        val newest = maxOf(this, other, compareBy({ it.at }, { it.gone }, { it.file }, { it.by }, { it.name }, { it.size }))
        val cleared = maxOf(cleared, other.cleared)
        if (newest.gone) return newest.copy(cleared = cleared)
        return newest.copy(past = earlier(listOf(this, other).filter { !it.gone }.flatMap { it.past + it.version }, newest.file, cleared), cleared = cleared)
    }

    companion object {
        /** How many earlier versions are kept. */
        const val MOST_PAST = 10
        /** The longest one, in bytes. */
        const val MAX_SIZE = 200_000
        /** How many a project can have. */
        const val MOST = 100
        private const val MAX_NAME = 80

        internal fun earlier(versions: List<DocVersion>, now: String, cleared: Long): List<DocVersion> = versions.filter { it.file != now && it.at > cleared }
            .sortedWith(compareByDescending<DocVersion> { it.at }.thenBy { it.file }.thenBy { it.by }.thenBy { it.size }).distinctBy { it.file }.take(MOST_PAST)

        /**
         * [typed] as a document is called, or null if one can't be called that.
         * Names are told to models as they are, so only plain characters get in.
         */
        fun nameFor(typed: String): String? {
            val name = typed.trim().removePrefix("./").removePrefix("docs/").trim().replace(Regex("\\.(md|markdown)$", RegexOption.IGNORE_CASE), "").trim().replace(Regex(" +"), " ")
            return if (name.length <= MAX_NAME && (name.firstOrNull()?.isLetterOrDigit() == true) && name.all { it.isLetterOrDigit() || it in " -_.()" }) "$name.md" else null
        }

        /** What a picked file's document is called. Anything a name can't have makes way, so only a file with no name left gets null. */
        internal fun nameFromFile(file: String): String? {
            val plain = file.replace(Regex("\\.(md|markdown|txt)$", RegexOption.IGNORE_CASE), "").map { if (it.isLetterOrDigit() || it in "-_.()") it else ' ' }.joinToString("")
            return nameFor(plain.replace(Regex(" +"), " ").dropWhile { !it.isLetterOrDigit() }.take(MAX_NAME).trim())
        }
    }
}

/** What became of a picked file. */
enum class DocUpload { ADDED, UPDATED, SAME }

/** Its documents, by name. */
val Project.documents: List<ProjectDoc> get() = if (deleted) emptyList() else docs.filter { !it.gone }.sortedBy { it.key }

fun Project.document(name: String): ProjectDoc? = documents.firstOrNull { it.key == name.lowercase() }

/** With [name] now saying what's in [file]. What one reply writes counts as one change, however many goes it takes. */
internal fun Project.writing(name: String, file: String, size: Long, by: String, now: Long): Project {
    val old = docs.firstOrNull { it.key == name.lowercase() }
    if (old != null && !old.gone && old.file == file) return this
    val past = when {
        old == null || old.gone -> emptyList()
        by.isNotEmpty() && old.by == by -> ProjectDoc.earlier(old.past, file, old.cleared)
        else -> ProjectDoc.earlier(old.past + old.version, file, old.cleared)
    }
    val new = ProjectDoc(if (old?.gone == false) old.name else name, file, size, maxOf(now, (old?.at ?: 0) + 1), by, past, old?.cleared ?: 0)
    return copy(docs = (docs.filter { it.key != new.key } + new).sortedBy { it.key })
}

internal fun Project.withoutDoc(name: String, now: Long): Project = copy(docs = docs.map {
    if (it.key != name.lowercase() || it.gone) it else maxOf(now, it.at + 1).let { at -> ProjectDoc(it.name, at = at, cleared = at, gone = true) }
})

internal fun joinDocs(a: List<ProjectDoc>, b: List<ProjectDoc>): List<ProjectDoc> = (a + b).groupBy { it.key }.toSortedMap().values.map { it.reduce(ProjectDoc::join) }
