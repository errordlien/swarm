package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** A place that serves models over the OpenAI-compatible API, in the cloud or at home. */
@Serializable
data class Provider(
    val id: String = newId(),
    val name: String,
    /** Up to and including the version, like `http://localhost:11434/v1`. */
    val baseUrl: String,
    /** The person's devices that can get to it, if it's local to them, localhost being each one's own. Empty if any device can, and null if nobody has said. */
    val on: List<String>? = null,
    /** Ids of others that turned out to be this same one. Chats may still name them. */
    val was: List<String> = emptyList(),
    /** When each device was last added to [on], or as a minus, taken out. So two devices that change it at once don't undo each other. */
    val onAt: Map<String, Long> = emptyMap(),
) {
    /** This with what changed about [on] since [before] marked as done [now]. */
    internal fun marked(before: Provider?, now: Long): Provider {
        val old = before?.takeIf { it.baseUrl == baseUrl }
        val marks = old?.onAt.orEmpty() + onAt
        fun later(id: String) = maxOf(now, kotlin.math.abs(marks[id] ?: 0) + 1)
        val had = old?.on.orEmpty()
        return copy(onAt = marks + (on.orEmpty() - had.toSet()).associateWith(::later) + (if (local) had - on!!.toSet() else emptyList()).associateWith { -later(it) })
    }

    /** What two devices say about one that's local for both, with the last word on each device. */
    internal fun withPlaces(other: Provider): Provider {
        if (!local || !other.local) return this
        fun Provider.mark(id: String) = onAt[id] ?: if (id in on!!) 1 else 0
        val marks = (on!! + other.on!! + onAt.keys + other.onAt.keys).toSortedSet().associateWith { id -> maxOf(mark(id), other.mark(id), compareBy({ kotlin.math.abs(it) }, { it })) }.filterValues { it != 0L }
        // Never nowhere, as that would mean anywhere.
        val places = marks.filterValues { it > 0 }.keys.toList().ifEmpty { on }
        return copy(on = places, onAt = marks)
    }

    val local: Boolean get() = !on.isNullOrEmpty()

    /** At localhost, without saying whose. It means nothing on any other device. */
    internal val onlyHere: Boolean get() = !local && isThisDevice(baseUrl)
}

/** Models of one provider the person doesn't want to see: these, or with [all], every one except these. That also covers ones it adds later. */
@Serializable
data class HiddenModels(val all: Boolean = false, val names: Set<String> = emptySet()) {
    operator fun contains(model: String) = (model in names) != all
    fun with(model: String, hide: Boolean) = copy(names = if (hide != all) names + model else names - model)
}

@Serializable
data class ModelRef(
    val providerId: String,
    val model: String,
    /** The linked device it runs on, or null for this one. The whole reply is written there, tools included. */
    val device: String? = null,
    /** How hard it's to think, one of [EFFORTS], or blank for what's usual for it. */
    val effort: String = "",
) {
    /** For the person, in short. */
    val words: String get() = if (effort.isEmpty()) model else "$model, $effort"
}

/** From quick and cheap to slow and thorough. A model that can't be told goes by what's usual for it. */
val EFFORTS = listOf("low", "medium", "high", "xhigh")

/**
 * A model the person set for something that every device of theirs shares, or
 * null for what it otherwise follows. Its device always goes by its id, so it
 * means the same everywhere. Use [SwarmState.here] to run or show it.
 */
@Serializable
data class ModelPick(val model: ModelRef? = null, /** When that last changed. */ val at: Long = 0) {
    fun join(other: ModelPick): ModelPick = maxOf(this, other, compareBy({ it.at }, { it.toString() }))
}

/** This device, where null would mean that none was chosen. */
const val HERE = "here"

@Serializable
enum class Role { USER, ASSISTANT }

@Serializable
enum class MessageState {
    DONE,
    /** Still arriving. If the app closes meanwhile, it loads as [STOPPED]. */
    STREAMING,
    /** Ended early, by the person or by a limit. */
    STOPPED,
    FAILED,
}

@Serializable
enum class AttachmentKind {
    IMAGE, TEXT,
    /** Anything else, like a PDF or a Word document. Models get the words in it, if there are any. */
    FILE,
}

/** A file sent with a message. The bytes live in [ChatStore] under [id], their SHA-256. */
@Serializable
data class Attachment(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val kind: AttachmentKind,
)

@Serializable
enum class CallState { WAITING, RUNNING, DONE, FAILED, REFUSED, STOPPED }

/** One use of a tool, and what came of it. */
@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    /** For the person, like "Run a command". */
    val title: String = name,
    /** JSON, as the model wrote it. */
    val arguments: String,
    val state: CallState = CallState.RUNNING,
    /** The person has to say yes before it goes ahead. */
    val asking: Boolean = false,
    /** What the arguments don't show, like the note an id stands for. */
    val about: String? = null,
    /** Why the person is asked, if that isn't plain. */
    val why: String? = null,
    /** What the button for "always" says, if not the usual. */
    val always: String? = null,
    /** There's no "always" for this one. */
    val once: Boolean = false,
    /** What the service behind it wants from the person before it goes on. Then it's that they're asked, and not whether it may run. */
    val form: Form? = null,
    /** Where the browser is that it used: [HERE], [BrowserPlace.HONEYCOMB] or a linked device. */
    val browser: String? = null,
    /** What the file it writes held before, if that's short enough to keep. */
    val before: String? = null,
    val result: String? = null,
    /** What it made for the person. */
    val files: List<Attachment> = emptyList(),
    /** Google's own marks on a call, which it wants back unchanged. */
    val extra: JsonObject? = null,
)

/** A part of a reply that ended with the model using tools and then carrying on. */
@Serializable
data class Step(
    val text: String = "",
    val reasoning: String = "",
    val calls: List<ToolCall>,
    /** The provider sent its thinking under this name, and may want it back beside the calls. */
    val reasoningField: String? = null,
)

/**
 * One message in a chat's tree. Editing or retrying never changes a message, it
 * adds a sibling with the same [parentId]. That keeps every version, and lets
 * two devices' copies be joined by taking all the messages from both.
 */
@Serializable
data class Message(
    val id: String = newId(),
    val parentId: String?,
    val role: Role,
    val text: String,
    val reasoning: String = "",
    /** What a reply did before [text], first to last. */
    val steps: List<Step> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
    /** The person wants this looked into properly, with a report. */
    val research: Boolean = false,
    /** The person wants a code review. */
    val review: Boolean = false,
    /** The person wants to approve a plan before anything is changed. */
    val plan: Boolean = false,
    /** The [Skill] the person picked for this, by id. */
    val skill: String? = null,
    /** What wrote it, for replies. */
    val model: ModelRef? = null,
    val createdAt: Long,
    val state: MessageState = MessageState.DONE,
    /** Why it failed or stopped, in words for the person. */
    val notice: String? = null,
    /** Roughly how much the model read and wrote for a reply. Each step reads the chat again. */
    val tokens: Long = 0,
    /** The start of the chat in short, if that had to be made for this reply. */
    val recap: Recap? = null,
    /** The files it changed in folders and repositories. */
    val edits: List<FileEdit> = emptyList(),
    /** How many more it changed than are in [edits]. */
    val moreEdits: Int = 0,
) {
    /** Everything the reply said, including between tools. */
    val fullText: String get() = (steps.map { it.text } + text).filter { it.isNotBlank() }.joinToString("\n\n")

    /** Everything that came with it or that its tools made, in order. */
    val files: List<Attachment> get() = if (steps.isEmpty()) attachments else attachments + steps.flatMap { it.calls }.flatMap { it.files }

    /** This reply, cut off where it was. */
    fun stopped(why: String): Message = copy(
        state = MessageState.STOPPED, notice = why,
        steps = steps.map { step ->
            step.copy(calls = step.calls.map { if (it.state == CallState.WAITING || it.state == CallState.RUNNING) it.copy(state = CallState.STOPPED, asking = false, form = null) else it })
        },
    )
}

@Serializable
data class Conversation(
    val id: String = newId(),
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<Message> = emptyList(),
    /** The last message of the version being shown. */
    val leafId: String? = null,
    val model: ModelRef? = null,
    /** The folder the AI may work in, on the device its model runs on. That ties the chat to the device, like [runsOn]. */
    val folder: String? = null,
    /** The [Project] it's in. One that's been deleted counts as none. */
    val projectId: String? = null,
    /** When it was last moved in or out of a project. */
    val projectAt: Long = 0,
    /** When the version shown, model or folder last changed. See [changed]. */
    val changedAt: Long = 0,
    /** When the person last renamed it. */
    val titledAt: Long = 0,
    /** How far it has been read for things to remember. See [CatchUp]. */
    val learnedAt: Long = 0,
    /** The device the person wants this chat to run on, or [HERE], or null for wherever suits. Its [model] then only says where that last was. */
    val runsOn: String? = null,
    /** When they last chose that. An older Swarm drops both, and this shows that it wasn't the person. */
    val runsOnAt: Long = 0,
    /** Put away, or taken back out, by the person or a coordinator. Anything said in it since undoes that. See [stage]. */
    val archived: Boolean = false,
    val archivedAt: Long = 0,
    /** A thread that runs on whatever its project has for threads. Its [model] then only says what that last was. */
    val follows: Boolean = false,
    val followsAt: Long = 0,
    /** When the person wants to come back to this, or 0. See [reminds]. */
    val remindAt: Long = 0,
    val remindSetAt: Long = 0,
    /** Up to when the person has seen it, on any device. */
    val seenAt: Long = 0,
    /** The pull requests it looks after, and when that was last written down. */
    val pulls: List<Pull> = emptyList(),
    val pullsAt: Long = 0,
) {
    /** Whether it's time to come back to this. Whatever happened in it since counts as that. */
    fun reminds(now: Long) = remindAt in updatedAt + 1..now

    /** The one device this may run on, or [HERE], or null if any will do. */
    val tied: String? get() = runsOn ?: folder?.let { model?.device ?: HERE }

    val changed: Long get() = maxOf(changedAt, updatedAt)
    /** A reply is still arriving. */
    val busy: Boolean get() = messages.any { it.state == MessageState.STREAMING }

    /** The version being shown, first message to last. */
    fun path(leaf: String? = leafId): List<Message> {
        val byId = messages.associateBy { it.id }
        val out = ArrayDeque<Message>()
        val seen = HashSet<String>()
        var at = leaf?.let(byId::get)
        while (at != null && seen.add(at.id)) {
            out.addFirst(at)
            at = at.parentId?.let(byId::get)
        }
        return out
    }

    /** Every version of [message], itself included, oldest first. */
    fun versions(message: Message): List<Message> =
        messages.filter { it.parentId == message.parentId && it.role == message.role }.sortedBy { it.createdAt }

    /** Shows the version of the chat that goes through [messageId], at its newest end. */
    fun showing(messageId: String): Conversation {
        val children = messages.groupBy { it.parentId }
        val seen = hashSetOf(messageId)
        var at = messageId
        while (true) {
            val next = children[at]?.maxByOrNull { it.createdAt } ?: break
            if (!seen.add(next.id)) break
            at = next.id
        }
        return copy(leafId = at)
    }

    fun replace(message: Message): Conversation =
        copy(messages = messages.map { if (it.id == message.id) message else it })
}

/** A repository linked to a project. */
data class LinkedRepo(val name: String, /** Otherwise the AI only knows its name. */ val copied: Boolean)

/** Chats that go together, with instructions and files every one of them gets. */
@Serializable
data class Project(
    val id: String = newId(),
    val name: String,
    val instructions: String = "",
    /** Text only. */
    val files: List<Attachment> = emptyList(),
    /** When each part last changed, so changes made on two devices can be joined. */
    val namedAt: Long = 0,
    val instructedAt: Long = 0,
    /** By file, when it was last added or taken out. */
    val filesAt: Map<String, Long> = emptyMap(),
    /** Only kept so that linked devices delete it too. */
    val deleted: Boolean = false,
    /** Linked folders, and what's left of ones taken out. Use [links]. */
    val folders: List<ProjectFolder> = emptyList(),
    /** An emoji, or the name of one of Swarm's own symbols. */
    val icon: String = "",
    /** The name of one of Swarm's colours. */
    val color: String = "",
    val iconAt: Long = 0,
    val colorAt: Long = 0,
    /** The heading it's under in the sidebar, like "Work". */
    val group: String = "",
    val groupAt: Long = 0,
    /** What the AI does here by itself, and what's left of ones taken out. Use [watching]. */
    val watches: List<Watch> = emptyList(),
    /** What its chats and the person write down about it, and what's left of ones deleted. Use [documents]. */
    val docs: List<ProjectDoc> = emptyList(),
    /** Instruction files of its own, and what's different here about the general ones. Use [SwarmState.guides]. */
    val guides: List<Guide> = emptyList(),
    /** The models set for it, by what they're for, like [WATCHES]. */
    val picks: Map<String, ModelPick> = emptyMap(),
    /** What it's for, in a line. */
    val goal: String = "",
    val goalAt: Long = 0,
    /** Where its code is, one to a line. Use [repositories]. */
    val repos: String = "",
    val reposAt: Long = 0,
    /** Whether its chats get what Swarm remembers about the person, and may add to that. */
    val memory: Boolean = true,
    val memoryAt: Long = 0,
    /** Use [todoList], which leaves out what was taken off. */
    val todos: List<Todo> = emptyList(),
    /** Use [standing]. */
    val rules: List<StandingRule> = emptyList(),
    val drafts: List<Draft> = emptyList(),
    /** Other projects' AIs can't read it or write to it, and the other way round. */
    val apart: Boolean = false,
    val apartAt: Long = 0,
    /** What the workspaces of its chats start with. */
    val build: BuildSetup = BuildSetup(),
    val buildAt: Long = 0,
    /** Names of the secrets its commands are handed. Only the server that does the work has what they stand for, and it's the one that changes this. */
    val secrets: List<String> = emptyList(),
    val secretsAt: Long = 0,
) {
    val repositories: List<String> get() = repos.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    /** Those on GitHub, like "owner/name". Chats get a copy of each to work in. */
    val onGitHub: List<String> get() = if (deleted) emptyList() else repositories.mapNotNull(::repositoryIn).distinctBy { it.lowercase() }.take(MOST_COPIES)

    /** Everything that's linked, as people see it, and whether chats here get a copy of it. */
    val linkedRepos: List<LinkedRepo> get() = onGitHub.map { it.lowercase() }.toSet().let { copied -> repositories.map { LinkedRepo(repositoryIn(it) ?: it, repositoryIn(it)?.lowercase() in copied) } }.distinctBy { it.name.lowercase() }

    fun linkingRepo(typed: String): Project {
        val name = repositoryIn(typed) ?: throw ChatException("Type a repository as owner/name, or paste its link from GitHub.")
        if (onGitHub.any { it.equals(name, ignoreCase = true) }) return this
        if (onGitHub.size >= MOST_COPIES) throw ChatException("A project can have $MOST_COPIES repositories. Remove one first.")
        val all = (repositories + name).joinToString("\n")
        if (all.length > MAX_REPOS) throw ChatException("That's too many repositories for one project. Remove some first.")
        return copy(repos = all)
    }

    fun unlinkingRepo(name: String): Project = copy(repos = repositories.filterNot { (repositoryIn(it) ?: it).equals(name, ignoreCase = true) }.joinToString("\n"))
    val watching: List<Watch> get() = if (deleted) emptyList() else watches.filter { !it.gone }
    /** Changes one watch, if it's still here. */
    fun watch(id: String, edit: (Watch) -> Watch) = copy(watches = watches.map { if (it.id == id && !it.gone) edit(it) else it })

    /** Folders its chats can work in, wherever they are. */
    val links: List<ProjectFolder> get() = if (deleted) emptyList() else folders.filter { !it.gone }

    /** Links [folder], or changes the link that has its id. */
    fun linking(folder: ProjectFolder) = copy(folders = folders.filter { it.id != folder.id } + folder)
    fun unlinking(id: String) = copy(folders = folders.filter { it.id != id })

    /** This project with only what the person changed between [before] and [after]. */
    fun changed(before: Project?, after: Project, now: Long): Project {
        val old = before?.files.orEmpty()
        val added = after.files - old.toSet()
        val removed = old - after.files.toSet()
        val gone = removed.map { it.id }.toSet()
        fun later(than: Long) = maxOf(now, than + 1)
        val oldLinks = before?.links.orEmpty()
        val linked = after.links.filter { it !in oldLinks }.associateBy { it.id }
        val unlinked = oldLinks.map { it.id }.toSet() - after.links.map { it.id }.toSet()
        val here = folders.associateBy { it.id }
        val links = here + linked.mapValues { (id, folder) -> folder.copy(at = later(here[id]?.at ?: 0)) } +
            unlinked.mapNotNull { here[it] }.associate { it.id to ProjectFolder(it.id, "", it.kind, at = later(it.at), gone = true) }
        return copy(
            folders = links.values.sortedBy { it.id },
            name = if (after.name != before?.name) after.name.trim() else name,
            namedAt = if (after.name != before?.name) later(namedAt) else namedAt,
            instructions = if (after.instructions != before?.instructions) after.instructions else instructions,
            instructedAt = if (after.instructions != before?.instructions) later(instructedAt) else instructedAt,
            files = (files.filter { it.id !in gone } + added).distinctBy { it.id },
            // In order, so both devices write it the same.
            filesAt = (filesAt + (added + removed).associate { it.id to later(filesAt[it.id] ?: 0) }).toSortedMap(),
            icon = if (after.icon != before?.icon) after.icon else icon,
            iconAt = if (after.icon != before?.icon.orEmpty()) later(iconAt) else iconAt,
            color = if (after.color != before?.color) after.color else color,
            colorAt = if (after.color != before?.color.orEmpty()) later(colorAt) else colorAt,
            group = if (after.group != before?.group) after.group.trim().take(MAX_GROUP) else group,
            groupAt = if (after.group != before?.group.orEmpty()) later(groupAt) else groupAt,
            goal = if (after.goal != before?.goal.orEmpty()) after.goal.trim().take(MAX_GOAL) else goal,
            goalAt = if (after.goal != before?.goal.orEmpty()) later(goalAt) else goalAt,
            repos = if (after.repos != before?.repos.orEmpty()) after.repos.trim().take(MAX_REPOS) else repos,
            reposAt = if (after.repos != before?.repos.orEmpty()) later(reposAt) else reposAt,
            memory = if (after.memory != (before?.memory ?: true)) after.memory else memory,
            memoryAt = if (after.memory != (before?.memory ?: true)) later(memoryAt) else memoryAt,
            apart = if (after.apart != (before?.apart ?: false)) after.apart else apart,
            apartAt = if (after.apart != (before?.apart ?: false)) later(apartAt) else apartAt,
            // How its app starts is noted by the chats, and nobody types that.
            build = if (after.build != (before?.build ?: BuildSetup())) runCatching { after.build.checked() }.getOrNull()?.copy(app = build.app) ?: build else build,
            buildAt = if (after.build != (before?.build ?: BuildSetup())) later(buildAt) else buildAt,
        )
    }

    /** Two devices' copies as one, the same whichever way round. */
    fun join(other: Project): Project {
        if (this == other) return this
        if (deleted || other.deleted) return Project(id, "", deleted = true)
        fun pick(a: Pair<Long, String>, b: Pair<Long, String>) = maxOf(a, b, compareBy({ it.first }, { it.second }))
        val (namedAt, name) = pick(namedAt to name, other.namedAt to other.name)
        val (instructedAt, instructions) = pick(instructedAt to instructions, other.instructedAt to other.instructions)
        val (iconAt, icon) = pick(iconAt to icon, other.iconAt to other.icon)
        val (colorAt, color) = pick(colorAt to color, other.colorAt to other.color)
        val (groupAt, group) = pick(groupAt to group, other.groupAt to other.group)
        val (goalAt, goal) = pick(goalAt to goal, other.goalAt to other.goal)
        val (reposAt, repos) = pick(reposAt to repos, other.reposAt to other.repos)
        val (memoryAt, memory) = maxOf(memoryAt to memory, other.memoryAt to other.memory, compareBy({ it.first }, { it.second }))
        val (apartAt, apart) = maxOf(apartAt to apart, other.apartAt to other.apart, compareBy({ it.first }, { it.second }))
        val (buildAt, build) = maxOf(buildAt to build, other.buildAt to other.build, compareBy({ it.first }, { it.second.toString() }))
        val (secretsAt, secrets) = maxOf(secretsAt to secrets, other.secretsAt to other.secrets, compareBy({ it.first }, { it.second.toString() }))
        val files = (files + other.files).sortedWith(compareBy({ it.name }, { it.id }, { it.mime })).distinctBy { it.id }.filter { file ->
            val here = filesAt[file.id] ?: 0
            val there = other.filesAt[file.id] ?: 0
            // In the copy that last had a say about it.
            (here >= there && this.files.any { it.id == file.id }) || (there >= here && other.files.any { it.id == file.id })
        }
        val filesAt = (filesAt.keys + other.filesAt.keys).sorted().associateWith { maxOf(filesAt[it] ?: 0, other.filesAt[it] ?: 0) }
        val folders = (folders + other.folders).groupBy { it.id }.toSortedMap().values.map { copies -> copies.maxWith(compareBy({ it.at }, { it.toString() })) }
        val watches = (watches + other.watches).groupBy { it.id }.toSortedMap().values.map { it.reduce(Watch::join) }
        return Project(id, name, instructions, files, namedAt, instructedAt, filesAt, folders = folders, icon = icon, color = color, iconAt = iconAt, colorAt = colorAt, group = group, groupAt = groupAt, watches = watches, docs = joinDocs(docs, other.docs), guides = joinGuides(guides, other.guides),
            picks = (picks.keys + other.picks.keys).sorted().associateWith { (picks[it] ?: ModelPick()).join(other.picks[it] ?: ModelPick()) },
            goal = goal, goalAt = goalAt, repos = repos, reposAt = reposAt, memory = memory, memoryAt = memoryAt,
            todos = joinTodos(todos, other.todos), rules = joinRules(rules, other.rules), drafts = joinDrafts(drafts, other.drafts), apart = apart, apartAt = apartAt, build = build, buildAt = buildAt, secrets = secrets, secretsAt = secretsAt)
    }

    companion object {
        const val MAX_GROUP = 40
        const val MAX_GOAL = 200
        const val MAX_REPOS = 4_000
        /** Repositories that chats get a copy of. */
        const val MOST_COPIES = 20
        /** In [picks]: what its coordinator runs on, rather than what was last picked in that chat. */
        const val COORDINATOR = "coordinator"
        /** In [picks]: what its threads run on, unless one has its own. */
        const val THREADS = "threads"
        /** In [picks]: what its watches run on, unless one has its own. */
        const val WATCHES = "watches"
    }
}

/** Projects under one heading in the sidebar. */
data class ProjectGroup(val name: String, val projects: List<Project>)

/** The first whole character in [text] if it's an emoji, however many parts it's made of. */
fun emojiIn(text: String): String? {
    val clean = text.trim()
    val end = java.text.BreakIterator.getCharacterInstance().run { setText(clean); next() }
    if (end <= 0) return null
    val first = clean.substring(0, end)
    // Letters and digits are left out, but not a digit in a box, or a flag.
    return first.takeIf { it.length <= 32 && it.codePoints().anyMatch { c -> c >= 0x2190 && !Character.isLetter(c) } }
}

/** What kind of place a linked folder is in. */
@Serializable
enum class FolderKind {
    DEVICE, SMB, SFTP, WEBDAV,
    ONEDRIVE, GOOGLE_DRIVE, DROPBOX,
}

/** A folder linked to a [Project], as every device knows it. The devices in [on] know how to reach it, and do so for the others. */
@Serializable
data class ProjectFolder(
    val id: String = newId(),
    val name: String,
    val kind: FolderKind,
    /** Where it is, for the person to read. */
    val where: String = "",
    /** The AI can't change anything in it. */
    val readOnly: Boolean = false,
    /** Devices that hold it, with their names. */
    val on: Map<String, String> = emptyMap(),
    /** When this last changed. */
    val at: Long = 0,
    /** Only kept so that linked devices take it out too. */
    val gone: Boolean = false,
    /** Threads all work in the folder itself, also if it's a Git repository. Otherwise each has a working tree of its own. */
    val shared: Boolean = false,
) {
    /** Whether threads could have working trees of it. Only a PC's own folders have Git and commands. */
    val forTrees: Boolean get() = kind == FolderKind.DEVICE && !readOnly
}

/** How this device reaches a [ProjectFolder]. Never leaves it, and any password is kept with the API keys. */
@Serializable
data class HeldFolder(
    val kind: FolderKind,
    val address: String,
    val readOnly: Boolean = false,
    /** Who to sign in as, for a network folder. */
    val user: String? = null,
    /** The key an SFTP server has to show, once the person has said it's the right one. */
    val hostKey: String? = null,
    /** The sign-in for a cloud drive. */
    val account: CloudAccount? = null,
)

@Serializable
data class Settings(
    val providers: List<Provider> = emptyList(),
    /** What new chats start with. */
    val model: ModelRef? = null,
    /** Sent ahead of every chat, like "Answer in Australian English". */
    val instructions: String = "",
    /** Models each provider listed last time, so the picker works offline. */
    val models: Map<String, List<String>> = emptyMap(),
    /** What the pickers leave out, by provider. */
    val hiddenModels: Map<String, HiddenModels> = emptyMap(),
    /** What the person's other devices know this one as, once it has a name for that. */
    val me: String? = null,
    val servers: List<ToolServer> = emptyList(),
    /** Offer to read web pages. */
    val webPages: Boolean = true,
    /** Go ahead with what's routine and ask only about the rest: see [Doubt]. Not synced, or the server could turn it back on. */
    val routine: Boolean = true,
    /** Run code and search on the person's Honeycomb, where it offers that. Not synced: the server could turn it on, and files used with code go there. */
    val serverTools: Boolean = true,
    /** Whether code may run on this device when no server does it. Only for this device. */
    val localCode: Boolean = true,
    /** Whether code may run in Docker on this computer, for linked devices too, and the image that was tried out for it. Only for this device. */
    val dockerCode: Boolean = false,
    val dockerTried: String? = null,
    /** Whether a password manager is connected on this device, and how many entries it showed. Its token is with the API keys, and isn't synced either. */
    val vault: Int? = null,
    /** Where the AI's browser runs: a [BrowserPlace], or [BrowserPlace.OFF]. Null until the person picks. Only for this device. */
    val browser: String? = null,
    /** Makes pictures, for any chat model. Every picture costs something, so the person picks it, on each device. Null until they do: see [pictureModel]. */
    val imageModel: ModelRef? = null,
    /** They turned pictures off, so none is picked for them. */
    val noImages: Boolean = false,
    /** The person's other devices. */
    val devices: List<Device> = emptyList(),
    /** What the person's Matrix account lists, this device included. */
    val known: List<DeviceCard> = emptyList(),
    /** Those of [known] the person doesn't want linked to this one. */
    val hidden: Set<String> = emptySet(),
    val choices: Map<String, DeviceChoice> = emptyMap(),
    /** Link with the others in the account, and be listed there. Null until it's been decided, and then it's on. See [linksItself]. */
    val autoLink: Boolean? = null,
    /** What the others call this one. Blank until it's changed from the usual name. */
    val deviceName: String = "",
    /** Folders on this computer that linked devices may work in. */
    val sharedFolders: List<String> = emptyList(),
    /** Replies stopped here that a linked device hasn't been told about yet: message to device. */
    val unsentStops: Map<String, String> = emptyMap(),
    /** The server that has taken over this device's work, so nothing's left here for it. */
    val movedTo: String? = null,
    /** Servers the person does or doesn't let do the work. One from their Matrix account may without asking. */
    val homes: Map<String, Boolean> = emptyMap(),
    /** The keys of what's been signed in to over SSH, by address and port. */
    val sshKeys: Map<String, String> = emptyMap(),
    /**
     * Chats that were deleted, with the start of each message's id. Linked
     * devices delete them too, unless theirs has a message that isn't here.
     */
    val deleted: Map<String, Set<String>> = emptyMap(),
    val projects: List<Project> = emptyList(),
    /** Let models use and add to [notes]. */
    val memory: Boolean = true,
    val notes: List<Note> = emptyList(),
    /** The person's own, and which of Swarm's are off. Use [SwarmState.skills]. */
    val skills: List<Skill> = emptyList(),
    /** The person's general instruction files, and what they changed about Swarm's. Use [SwarmState.guides]. */
    val guides: List<Guide> = emptyList(),
    /** Read finished chats for notes that were missed. Not synced: the server could turn it on, and it spends tokens. */
    val learn: Boolean = true,
    /** Tokens that may take here in a day, what it has used, and on which day. */
    val learnLimit: Long = 100_000,
    val learnSpent: Long = 0,
    val learnSpentOn: String = "",
    /** What was said before this is left alone, as memory was off. [Long.MAX_VALUE] while it still is. */
    val learnFrom: Long = 0,
    /** Up to when the person was told of threads to come back to, here. */
    val remindedTo: Long = 0,
    /** Folders on this computer the person has picked here. A synced chat can name others, but the AI may not work there. */
    val pickedFolders: Set<String>? = null,
    /** How this device reaches the linked folders it holds, by [ProjectFolder.id]. */
    val held: Map<String, HeldFolder> = emptyMap(),
    /** Project groups that are closed in this device's sidebar, in lower case. */
    val foldedGroups: Set<String> = emptySet(),
    /** On its way to a thread or a coordinator from this device. */
    val mail: List<Mail> = emptyList(),
    /** Replies that a coordinator is waiting for, with the thread each is in. */
    val awaited: Map<String, String> = emptyMap(),
    /** The most threads that may work at once on this device. The others wait their turn. */
    val threadsAtOnce: Int = 8,
    /** Run fewer than that where more wouldn't be faster: a server at home does one thing at a time. */
    val threadsAuto: Boolean = true,
    /** What each project's threads may run on, going by this device. The first is the usual one. None means whatever the coordinator runs on. */
    val threadModels: Map<String, List<ModelRef>> = emptyMap(),
    /** What "always" was said to while a watch worked. It outlasts a restart, as nobody is there to say it again. */
    val watchGrants: Set<List<String>> = emptySet(),
    /** How often each standing rule was used here, and on which day. */
    val ruleUses: Map<String, Int> = emptyMap(),
    val ruleUsesOn: String = "",
    /** What happened, for watches here that haven't dealt with it. */
    val events: List<WatchEvent> = emptyList(),
    /** Up to where GitHub was looked through for each watch here. */
    val eventsFrom: Map<String, String> = emptyMap(),
    /** Tokens that watches may use here in a day, what they've used, and on which day. */
    val watchLimit: Long = 500_000,
    val watchSpent: Long = 0,
    val watchSpentOn: String = "",
    /** Null for none. */
    val quietHours: QuietHours? = QuietHours(),
    /** Tell the person about things while they aren't looking. */
    val notify: Boolean = true,
    /** The person has paused everything that goes on by itself: watches, scheduled tasks, threads and reading for memory. */
    val resting: Boolean = false,
    /** Where this phone can be woken, and whether the person picked UnifiedPush over Google. Only for this device. */
    val push: Push? = null,
    val unifiedPush: Boolean = false,
    /** Up to when this device knows the server's news. */
    val noticed: Long = 0,
    /** On a server: the phones to wake, by device. */
    val phones: Map<String, Push> = emptyMap(),
    /** When the person last looked at each channel, or project's coordinator, on this device. */
    val seen: Map<String, Long> = emptyMap(),
    /** "light" or "dark", or null to go by the device. */
    val theme: String? = null,
    /** This device's copy of the settings in the person's Matrix account, while signed in to one. */
    val hive: HiveCopy? = null,
    /** The last account settings were synced with. */
    val lastAccount: String? = null,
    /** What was here already from before [lastAccount], as fingerprints by name. One account's settings don't belong in another's. */
    val apart: Map<String, String> = emptyMap(),
    /** The copy from a sign-in that the server ended, so changes made since aren't lost when the same person signs in again. */
    val paused: HiveCopy? = null,
    /** A fingerprint of the saved keys these settings go with. The two are saved one after the other, so one can be missing. */
    val keysPrint: String? = null,
) {
    val linksItself: Boolean get() = autoLink != false

    /** The server that's to do the work. */
    val homeDevice: Device? get() = devices.firstOrNull { d -> d.home && d.chats && (homes[d.id] ?: known.any { it.id == d.id }) }

    /** Providers this device can use itself. The others are in the account for the devices that can. */
    val near: List<Provider> get() = providers.filter { !it.local || me in it.on!! }

    /** One of [near], also by an id it had before. */
    fun provider(id: String): Provider? = near.run { firstOrNull { it.id == id } ?: firstOrNull { id in it.was } }

    /** The id that a provider goes by now. */
    fun idNow(id: String): String = if (providers.any { it.id == id }) id else providers.firstOrNull { id in it.was }?.id ?: id

    /** Whether the person hid [model]. What's picked already still works. */
    fun hides(providerId: String, model: String): Boolean = hiddenModels[idNow(providerId)]?.contains(model) == true
}
