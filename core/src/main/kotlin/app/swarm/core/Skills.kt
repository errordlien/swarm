package app.swarm.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Instructions for one kind of job. Models see what each is called and when to
 * use it, and get the rest once a job calls for it or the person picks it.
 */
@Serializable
data class Skill(
    val id: String = newId(),
    val name: String,
    /** When to use it, for the model to go by. */
    val about: String,
    /** The instructions. */
    val text: String,
    val on: Boolean = true,
    val changedAt: Long = 0,
    /** Only kept so that linked devices delete it too. */
    val deleted: Boolean = false,
) {
    /** Comes with Swarm. What's saved of one is only whether it's on, so a newer Swarm can bring better instructions. */
    val builtIn: Boolean get() = builtInSkills.any { it.id == id }

    /** Two devices' copies as one, the same whichever way round. */
    fun join(other: Skill): Skill = maxOf(this, other, compareBy({ it.deleted }, { it.changedAt }, { it.text }, { it.about }, { it.name }, { it.on }))

    companion object {
        const val MAX_NAME = 60
        const val MAX_ABOUT = 500
        /** In letters, about 6,000 tokens. */
        const val MAX_TEXT = 20_000
        const val MOST = 50
    }
}

/** What comes with Swarm and what the person added, by name. */
internal fun List<Skill>.all(): List<Skill> {
    val saved = associateBy { it.id }
    return builtInSkills.map { it.copy(on = saved[it.id]?.on ?: true) } + filter { !it.deleted && !it.builtIn && it.text.isNotBlank() }.sortedBy { it.name.lowercase() }
}

internal const val USE_SKILL = "use_skill"

/** Skills that stay in front of the model at once. The newest matter most. */
private const val MOST_IN_USE = 3
/** Letters that say when to use each skill, for all of them together. */
private const val MAX_LISTED = 6_000
/** In tokens, the least of a skill that's worth having. */
private const val LEAST_SKILL = 200

private fun letters(name: String) = name.lowercase().filter { it.isLetterOrDigit() }

/** Small models seldom copy a name exactly. */
internal fun List<Skill>.named(name: String): Skill? = firstOrNull { it.name.equals(name.trim(), ignoreCase = true) } ?: letters(name).ifEmpty { null }?.let { wanted -> firstOrNull { letters(it.name) == wanted } }

/**
 * Takes a skill into use. Its instructions don't come back from here, as what
 * tools say is shortened when a chat gets long: see [inUse].
 */
internal fun skillTool(skills: List<Skill>): Tool = Tool(
    USE_SKILL, "Use a skill", "Gets the person's instructions for a kind of job. Use it before you start on a job that one of the skills is for.",
    schema(Triple("name", "string", "The skill's name, as listed")), asks = false, extra = true,
) { args ->
    val skill = skills.named(args.text("name").orEmpty()) ?: return@Tool ToolResult("There's no skill called that. There are: ${skills.joinToString { "\"${it.name}\"" }}.", failed = true)
    ToolResult("The instructions of \"${skill.name}\" are now among your own, at the start of this chat. Read them there and follow them from the first step.")
}

/** What the model is told about the skills it can take into use. */
internal fun List<Skill>.listed(): String {
    val most = (MAX_LISTED / size.coerceAtLeast(1)).coerceAtMost(Skill.MAX_ABOUT)
    return "The person has instructions for some kinds of job, called skills. When what they ask for is such a job, call $USE_SKILL with its name before anything else, then do as it says. Leave them alone otherwise. They are:\n" +
        joinToString("\n") { "- ${it.name}: ${it.about.replace(Regex("\\s+"), " ").let { a -> if (a.length > most) a.take(most) + "…" else a }}" }
}

/** Of these, the ones taken into use in a chat, by the person or the model, newest first. [steps] are of the reply being written. */
internal fun List<Skill>.inUse(history: List<Message>, steps: List<Step>): List<Skill> {
    fun used(steps: List<Step>) = steps.flatMap { it.calls }.filter { it.name == USE_SKILL && it.state == CallState.DONE }.mapNotNull { call -> (parse(call.arguments) as? JsonObject)?.text("name")?.let(::named) }
    return (history.flatMap { m -> listOfNotNull(m.skill?.let { id -> firstOrNull { it.id == id } }) + used(m.steps) } + used(steps)).asReversed().distinctBy { it.id }.take(MOST_IN_USE)
}

/** The instructions of skills in use, in at most [room] tokens. The newest goes first if they don't all fit. */
internal fun List<Skill>.instructions(room: Int): String? {
    var left = room
    return mapNotNull { skill ->
        val text = fitting(skill.text.trim(), left)
        if (text != skill.text.trim() && left < LEAST_SKILL) return@mapNotNull null
        left -= tokensIn(text)
        "You're using the skill \"${skill.name}\". Follow these instructions for the job it's about. If the person says otherwise, that wins.\n\n$text\n\n[End of the skill \"${skill.name}\".]"
    }.joinToString("\n\n").ifEmpty { null }
}

/**
 * Reads a skill from a file as Claude and others keep them, a SKILL.md: name
 * and description between two lines of dashes, then the instructions. Without
 * those, [fileName] and the text have to do.
 */
fun skillIn(fileName: String, bytes: ByteArray): Skill {
    if (bytes.size > 4 * Skill.MAX_TEXT || 0.toByte() in bytes) throw ChatException("\"$fileName\" isn't a skill. Pick a SKILL.md or another text file, up to ${Skill.MAX_TEXT / 1000},000 letters.")
    // So the person sees everything that the model will.
    val lines = visible(bytes.decodeToString().removePrefix("\uFEFF")).lines()
    val end = if (lines.first().trim() == "---") lines.drop(1).indexOfFirst { it.trim() == "---" } + 1 else 0
    val head = HashMap<String, String>()
    var at = ""
    if (end > 0) for (line in lines.subList(1, end)) {
        val key = line.substringBefore(':', "")
        if (!line.startsWith(" ") && !line.startsWith("\t") && key.isNotBlank()) {
            at = key.trim().lowercase()
            // ">" and "|" only say that the text is on the next lines.
            head[at] = line.substringAfter(':').trim().takeIf { it !in setOf(">", "|", ">-", "|-", ">+", "|+") }.orEmpty()
        } else if (at.isNotEmpty() && line.isNotBlank()) head[at] = (head[at].orEmpty() + " " + line.trim()).trim()
    }
    fun said(key: String) = head[key]?.let { if (it.length > 1 && it.first() == it.last() && it.first() in "\"'") it.substring(1, it.length - 1).replace("\\\"", "\"").replace("''", "'") else it }.orEmpty()
    val text = lines.drop(if (end > 0) end + 1 else 0).joinToString("\n").trim()
    if (text.isEmpty()) throw ChatException("There are no instructions in \"$fileName\".")
    if (text.length > Skill.MAX_TEXT) throw ChatException("The instructions in \"$fileName\" are longer than ${Skill.MAX_TEXT / 1000},000 letters. That's more than many models can keep in mind.")
    return Skill(name = said("name").ifEmpty { fileName.substringBeforeLast('.') }.trim().take(Skill.MAX_NAME), about = said("description").take(Skill.MAX_ABOUT), text = text)
}

/** Short and in order, as models at home have to manage with them too. */
val builtInSkills: List<Skill> = listOf(
    Skill(
        id = "code-change", name = "Make a code change",
        about = "For changing code that's in a repository, from a one-line fix to a new feature: on a branch, tested, and up to a pull request. Not for questions about code, reviews, or code that only goes in the chat.",
        text = """
Do the one change that was asked for, with these steps in this order. Don't skip one because the change looks small.

1. See how you can work.
- With a folder where you can run commands: use git and the project's own tools there.
- With a copy of the repository (you have push_changes): change it with your file tools and test with run_in_repository. It has no Git history, and push_changes makes the branch and the commit.
- With only GitHub: read with read_github_file and change with edit_github_file, which starts your branch. You can't run anything there, so the checks on the pull request are your only test.
- With neither: say so, and ask for a folder or for GitHub with a token in Settings. Then stop.

2. Get to know the project. Read its README, and CLAUDE.md, AGENTS.md or CONTRIBUTING.md if it has them, for how it's built, tested and written. Then search for what you were asked for, under other names too. If something already does it, use or extend that. If nothing needs changing, say so and stop.

3. Read before you change.
- Read every file you'll change from its first line to its last. If you're told there's more, read on from the line it names.
- "[... characters left out]" means you haven't seen that part. Read it.
- Read the code that calls what you'll change, and its tests.
Then say in a few lines which files you'll change and how. Ask only if the request could mean quite different things.

4. Work on a branch, never on the main one. In a folder, run git status first. If there are changes you didn't make, stop and ask. Otherwise git fetch, then start a branch with a short name from the newest main. If you're already on the branch for this job, stay on it. A copy needs none of this.

5. Change the files piece by piece, with old_text and new_text.
- Never send the whole of a file that exists already, with any tool. What you leave out is lost.
- Never write things like "the rest stays the same" in a file.
- Write like the code around it. Use only names and functions you've seen in the code. No clean-up beside the change, and no new libraries unless asked.
- Add or change a test for what's new.

6. Test it. In a folder, build the project and run the tests for what you changed, then whatever it runs on every pull request. Read what they print. When something fails, fix the code, not the test, unless the test is what's wrong. If the same thing fails three times, stop and show the person what it says and what you tried.

7. Look it over. Run git diff, in a copy use repository_changes, or on GitHub read the changed parts again on your branch. Take out anything that doesn't belong, and put back anything that got lost. Make sure there are no passwords or keys in it.

8. Open a pull request. In a folder, add the files you changed by name, commit and push your branch; in a copy, use push_changes. Use the tool that creates pull requests, or gh pr create. If you couldn't run the tests, open it as a draft, look at its checks, and fix what fails on the same branch. Say in it what changes, why, and how it was tested.

Don't merge it, push to the main branch or force a push, unless the person asks for that.
End with the link, what changed, and what you tested. Only say that tests pass if you saw them pass.
""".trim(),
    ),
)
