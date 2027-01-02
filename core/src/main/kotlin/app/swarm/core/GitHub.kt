package app.swarm.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** A pull request on GitHub. */
internal data class PullRequest(val owner: String, val repo: String, val number: Int) {
    val repository: String get() = "$owner/$repo"
    /** As it's written in a link. */
    val spot: String get() = "$repository/pull/$number"

    companion object {
        private val LINK = Regex("^(?:https?://)?(?:www\\.)?github\\.com/([\\w-]{1,100})/([\\w.-]{1,100})/pull/(\\d{1,9})(?:[/?#].*)?$")
        private val SHORT = Regex("^([\\w-]{1,100})/([\\w.-]{1,100})#(\\d{1,9})$")

        fun of(typed: String): PullRequest? = (LINK.find(typed.trim()) ?: SHORT.find(typed.trim()))?.destructured?.let { (owner, repo, number) ->
            PullRequest(owner, repo, number.toInt()).takeIf { repo != "." && repo != ".." }
        }
    }
}

private val REPOSITORY = Regex("^(?:(?:https?://)?(?:www\\.)?github\\.com/)?([\\w-]{1,100})/([\\w.-]{1,100}?)(?:\\.git)?/?$")
/** Stricter than git is, as it goes in an address. */
private val BRANCH = Regex("^[\\w][\\w.-]*(?:/[\\w][\\w.-]*)*$")

/** "owner/repo" from that or a link to it, or null. */
internal fun repositoryIn(typed: String): String? = REPOSITORY.find(typed.trim())?.destructured?.let { (owner, repo) -> "$owner/$repo".takeIf { repo != "." && repo != ".." } }

/**
 * Reads pull requests, and with the token the person gave GitHub's tool
 * server, posts reviews on them and changes files a piece at a time. Without
 * one, public pull requests can still be read.
 */
internal class GitHub(http: OkHttpClient, private val base: HttpUrl = "https://api.github.com/".toHttpUrl()) {
    private val http = http.newBuilder().stayPut().build()

    private fun url(path: String, vararg query: Pair<String, String>) = base.newBuilder().addPathSegments(path).apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    private suspend fun send(url: HttpUrl, token: String?, accept: String = "application/vnd.github+json", body: JsonObject? = null, method: String = "POST"): String {
        val request = request(url.toString(), token).header("Accept", accept).header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", "Swarm")
        if (body != null) request.method(method, body.toString().toRequestBody("application/json".toMediaType()))
        return http.fetch(request.build(), "GitHub") { response ->
            val text = response.source(MAX_ANSWER).readUtf8()
            if (response.isSuccessful) return@fetch text
            val said = (parse(text) as? JsonObject)?.let { error -> listOfNotNull(error.text("message"), error.list("errors").takeIf { it.isNotEmpty() }?.toString()).joinToString(" ") }?.let { visible(it).take(400) }.orEmpty()
            val why = when {
                response.code == 401 -> "GitHub didn't accept the token. Check it under GitHub in Settings."
                response.header("X-RateLimit-Remaining") == "0" -> "GitHub is refusing more requests for now." + if (token == null) " Adding GitHub in Settings, with a token, raises the limit." else ""
                response.code == 404 -> "GitHub has nothing there" + if (token == null) ", or it's private. For private repositories, add GitHub in Settings with a token." else " that this token may see."
                else -> "GitHub said no (error ${response.code}). $said"
            }
            throw if (response.code == 404) NothingThere(why) else ChatException(why)
        }
    }

    private suspend fun json(url: HttpUrl, token: String?): JsonElement = parse(send(url, token)) ?: throw ChatException("GitHub's answer didn't make sense.")

    private val known = ConcurrentHashMap<Pair<String, String>, GitHubCare.Repository>()

    /** What [repository] is like for whoever's [token] this is, or null if that can't be seen. */
    suspend fun look(repository: String, token: String?): GitHubCare.Repository? = known[repository to token.orEmpty()] ?: try {
        (json(url("repos/$repository"), token) as? JsonObject)?.let { GitHubCare.Repository(it.text("default_branch"), it.obj("permissions")?.text("push") == "true", it.text("private") == "true") }?.also { known[repository to token.orEmpty()] = it }
    } catch (_: ChatException) { null }

    /** [said] tells whether the person themselves wrote something in this chat. */
    fun tools(token: String?, said: (String) -> Boolean): List<Tool> {
        val link = Triple("pull_request", "string", "Its address, like https://github.com/owner/repo/pull/12")
        fun of(args: JsonObject) = args.text("pull_request")?.let(PullRequest::of)
        // Each reply looks at things as they are, once.
        val parts = HashMap<PullRequest, List<String>>()
        val heads = HashMap<PullRequest, String>()
        suspend fun head(pull: PullRequest) = heads[pull] ?: ((json(url("repos/${pull.repository}/pulls/${pull.number}"), token) as? JsonObject)?.obj("head")?.text("sha") ?: throw ChatException("GitHub's answer didn't make sense.")).also { heads[pull] = it }

        val read = Tool(
            "read_pull_request", "Read a pull request",
            "Reads a pull request on GitHub: what it's for, its comments, and every change with the line numbers of the new version. Long ones come in parts. With file, it returns that whole file as the pull request leaves it, to see what's around a change.",
            schema(link, Triple("part?", "integer", "Which part, from 1"), Triple("file?", "string", "Path of a file to read whole"), Triple("start_line?", "integer", "With file: first line to read, from 1")),
            extra = true,
            // The person's own link is their go-ahead.
            known = { args -> of(args)?.let { said(it.spot) || said("${it.repository}#${it.number}") } == true },
            // It only ever asks GitHub, so nothing can get out this way.
            doubt = { _, _ -> null },
            covers = { args -> of(args)?.repository.orEmpty() },
        ) { args ->
            val pull = of(args) ?: return@Tool ToolResult("That isn't the address of a pull request on GitHub.", failed = true)
            val file = args.text("file")
            if (file != null) {
                if (file.split('/').any { it == ".." || it == "." }) return@Tool ToolResult("That isn't a path.", failed = true)
                val text = send(url("repos/${pull.repository}/contents/${file.trimStart('/')}", "ref" to head(pull)), token, "application/vnd.github.raw+json")
                if ('\u0000' in text) return@Tool ToolResult("\"$file\" isn't a text file.", failed = true)
                val lines = text.lines()
                val from = (args.text("start_line")?.toDoubleOrNull()?.toInt() ?: 1).coerceIn(1, lines.size)
                val out = StringBuilder()
                var at = from - 1
                while (at < lines.size && out.length < PART) { out.append("${at + 1}  ${lines[at].take(2000)}\n"); at++ }
                if (at < lines.size) out.append("[${lines.size} lines in all. Read on from line ${at + 1}.]")
                return@Tool ToolResult(out.toString())
            }
            val all = parts.getOrPut(pull) { describe(pull, token) { heads[pull] = it } }
            val part = (args.text("part")?.toDoubleOrNull()?.toInt() ?: 1).coerceIn(1, all.size)
            ToolResult(all[part - 1] + if (part < all.size) "\n[Part $part of ${all.size}. Read the others too.]" else "")
        }
        if (token.isNullOrBlank()) return listOf(read)

        return listOf(read) + fileTools(token, said) + Tool(
            "review_pull_request", "Post a review on GitHub",
            "Posts a review on a pull request, under the person's name, for everyone who can see it. Only when they've asked for it to be posted. Comments go on lines that the pull request changes or shows, by their number in the new version.",
            parse(REVIEW_SCHEMA) as JsonObject, extra = true, covers = { args -> of(args)?.spot.orEmpty() },
        ) { args ->
            val pull = of(args) ?: return@Tool ToolResult("That isn't the address of a pull request on GitHub.", failed = true)
            val event = when (args.text("verdict")) { "approve" -> "APPROVE"; "request_changes" -> "REQUEST_CHANGES"; else -> "COMMENT" }
            val comments = args.list("comments").filterIsInstance<JsonObject>().map { comment ->
                val line = comment.text("line")?.toDoubleOrNull()?.toInt()
                val path = comment.text("path")
                val text = comment.text("text")
                if (line == null || path.isNullOrBlank() || text.isNullOrBlank()) return@Tool ToolResult("Every comment needs a path, a line and its text.", failed = true)
                buildJsonObject { put("path", path); put("line", line); put("side", "RIGHT"); put("body", text) }
            }
            val summary = args.text("summary").orEmpty()
            if (summary.isBlank() && comments.isEmpty()) return@Tool ToolResult("There was nothing to post.", failed = true)
            val posted = parse(send(url("repos/${pull.repository}/pulls/${pull.number}/reviews"), token, body = buildJsonObject {
                put("commit_id", head(pull))
                put("event", event)
                put("body", summary)
                put("comments", JsonArray(comments))
            })) as? JsonObject
            ToolResult("Posted. It's at ${posted?.text("html_url") ?: "https://github.com/${pull.spot}"}")
        }
    }

    /**
     * Files in a repository. GitHub's own tool server hands out whole files
     * and takes back whole files, which a long one doesn't survive: models
     * get it shortened, and save it like that.
     */
    private fun fileTools(token: String, said: (String) -> Boolean): List<Tool> {
        val where = Triple("repository", "string", "Like owner/repo")
        fun of(args: JsonObject) = args.text("repository")?.let(::repositoryIn)
        fun repository(args: JsonObject) = of(args) ?: throw ChatException("That isn't a repository on GitHub. It should look like owner/repo.")
        fun branch(args: JsonObject) = args.text("branch")?.trim()?.ifEmpty { null }?.also { if (it.length > 200 || !BRANCH.matches(it) || ".." in it) throw ChatException("\"$it\" can't be a branch's name. Use letters, digits, - and /.") }
        // In an address \ counts as /, so it would be a way out of the repository that the person allowed.
        fun path(args: JsonObject) = args.text("path").orEmpty().trim().trim('/').also { if ('\\' in it || it.split('/').any { part -> part == ".." || part == "." }) throw ChatException("That isn't a path.") }
        fun place(repository: String, path: String, branch: String?) = url("repos/$repository/contents/$path", *listOfNotNull(branch?.let { "ref" to it }).toTypedArray())
        // It doesn't change within a reply.
        val mains = HashMap<String, String>()
        suspend fun main(repository: String) = mains[repository] ?: ((json(url("repos/$repository"), token) as? JsonObject)?.text("default_branch") ?: throw ChatException("GitHub's answer didn't make sense.")).also { mains[repository] = it }
        suspend fun tip(repository: String, branch: String) = (json(url("repos/$repository/git/ref/heads/$branch"), token) as? JsonObject)?.obj("object")?.text("sha") ?: throw ChatException("GitHub's answer didn't make sense.")
        fun bytes(file: JsonObject) = if (file.text("encoding") != "base64") null else runCatching { Base64.getMimeDecoder().decode(file.text("content").orEmpty()) }.getOrNull()

        val read = Tool(
            "read_github_file", "Read a file on GitHub",
            "Returns a text file from a repository on GitHub, or lists a folder. A long file comes in parts, each saying where to read on. Use this rather than other tools for files you mean to change.",
            schema(where, Triple("path", "string", "Path of the file or folder. Empty for the top folder."), Triple("branch?", "string", "The main branch unless set"), Triple("start_line?", "integer", "First line to read, from 1")),
            extra = true, known = { args -> of(args)?.let { said(it) } == true }, doubt = { _, _ -> null }, covers = { of(it)?.lowercase().orEmpty() },
        ) { args ->
            val repository = repository(args)
            val path = path(args)
            val place = place(repository, path, branch(args))
            val found = json(place, token)
            if (found is JsonArray) return@Tool ToolResult(found.filterIsInstance<JsonObject>().joinToString("\n") { it.text("name").orEmpty() + if (it.text("type") == "dir") "/" else "" }.ifEmpty { "The folder is empty." })
            val text = (found as? JsonObject)?.let(::bytes)?.decodeToString() ?: send(place, token, "application/vnd.github.raw+json")
            if ('\u0000' in text) return@Tool ToolResult("\"$path\" isn't a text file.", failed = true)
            // Without numbers in front, as the text is there to be copied.
            val lines = text.lines()
            val from = (args.text("start_line")?.toDoubleOrNull()?.toInt() ?: 1).coerceIn(1, lines.size)
            val out = StringBuilder()
            var at = from - 1
            while (at < lines.size && (out.isEmpty() || out.length + lines[at].length < PART)) { out.append(lines[at].let { if (it.length > PART) it.take(PART) + " [line cut short]" else it }).append('\n'); at++ }
            if (at < lines.size) out.append("[${lines.size} lines in all. Read on from line ${at + 1}.]")
            ToolResult(out.toString())
        }
        val edit = Tool(
            "edit_github_file", "Change a file on GitHub",
            "Changes one piece of a text file in a repository on GitHub, or adds a new file, and commits that to a branch. Starts the branch from the main one if it isn't there yet. Can't touch the main branch.",
            schema(
                where, Triple("branch", "string", "The branch for this change, like fix-login. The same one for everything in one pull request."), Triple("path", "string", "Path of the file"),
                Triple("old_text?", "string", "Text in it now, copied exactly, that appears only once"), Triple("new_text?", "string", "What goes in its place"),
                Triple("content?", "string", "Only for a new file, instead of old_text and new_text: all of it"), Triple("message", "string", "What this changes, in one line"),
            ),
            extra = true, doubt = { args, _ -> of(args)?.let { GitHubCare.write(it, args.text("branch"), listOf(args.text("path").orEmpty())) { place -> look(place, token) } } },
            publishes = { args -> of(args)?.let { GitHubCare.open(it) { place -> look(place, token) } } },
            covers = { args -> "${of(args)?.lowercase()} ${args.text("branch")?.trim()}" },
        ) { args ->
            val repository = repository(args)
            val branch = branch(args) ?: throw ChatException("Say which branch.")
            val path = path(args).ifEmpty { throw ChatException("Say which file.") }
            // Some models fill in what they don't use with nothing.
            val old = args.text("old_text")?.ifEmpty { null }
            val content = args.text("content")?.ifEmpty { null }
            if ((old == null) == (content == null)) throw ChatException("Give either old_text and new_text, or for a new file its content, and not both.")
            val new = args.text("new_text")
            if (old != null && new == null) throw ChatException("\"new_text\" is missing.")
            val main = main(repository)
            if (branch.equals(main, ignoreCase = true)) throw ChatException("\"$main\" is the main branch. Put the change on a branch of its own, for a pull request.")
            val there = try { tip(repository, branch); true } catch (_: NothingThere) { false }
            val now = try { json(place(repository, path, if (there) branch else main), token) } catch (_: NothingThere) { null }
            val file = now as? JsonObject
            if (now != null && file?.text("type") != "file") throw ChatException("\"$path\" isn't a file.")
            val after = if (old == null) {
                if (file != null) throw ChatException("There's already a file at \"$path\". Read it, then change the part that needs it with old_text and new_text.")
                content!!
            } else {
                if (file == null) throw ChatException("There's no file at \"$path\" on that branch.")
                val bytes = bytes(file) ?: throw ChatException("\"$path\" is over 1 MB, which is too big to change this way.")
                val before = bytes.decodeToString()
                if (!before.encodeToByteArray().contentEquals(bytes) || '\u0000' in before) throw ChatException("\"$path\" isn't UTF-8 text, so changing it could damage it.")
                replaced(before, old, new!!)
            }
            // Only now that there's something to put on it.
            if (!there) send(url("repos/$repository/git/refs"), token, body = buildJsonObject { put("ref", "refs/heads/$branch"); put("sha", tip(repository, main)) })
            send(url("repos/$repository/contents/$path"), token, body = buildJsonObject {
                put("message", args.text("message")?.trim()?.ifEmpty { null } ?: "Change $path")
                put("content", Base64.getEncoder().encodeToString(after.encodeToByteArray()))
                put("branch", branch)
                // GitHub refuses it if someone else changed the file since.
                file?.text("sha")?.let { put("sha", it) }
            }, method = "PUT")
            ToolResult((if (file == null) "Added $path" else "Changed $path") + " on the branch $branch" + if (there) "." else ", which is new.")
        }
        return listOf(read, edit)
    }

    private suspend fun describe(pull: PullRequest, token: String?, head: (String) -> Unit): List<String> {
        val at = "repos/${pull.repository}/pulls/${pull.number}"
        val about = json(url(at), token) as? JsonObject ?: throw ChatException("GitHub's answer didn't make sense.")
        about.obj("head")?.text("sha")?.let(head)
        val files = mutableListOf<JsonObject>()
        for (page in 1..MAX_PAGES) {
            val some = (json(url("$at/files", "per_page" to "$PER_PAGE", "page" to "$page"), token) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            files += some
            if (some.size < PER_PAGE) break
        }
        val remarks = (json(url("$at/comments", "per_page" to "50"), token) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val pieces = mutableListOf<String>()
        pieces += buildString {
            append("${about.text("title")} (${pull.spot})\n")
            append("By ${about.obj("user")?.text("login")}, ${if (about.text("merged") == "true") "merged" else about.text("state")}, from ${about.obj("head")?.text("label")} into ${about.obj("base")?.text("label")}\n\n")
            append(about.text("body").orEmpty().ifBlank { "[No description.]" }.take(6000))
            append("\n\nFiles changed: ${about.text("changed_files") ?: files.size}\n")
            files.forEach { append("- ${it.text("filename")} (${it.text("status")}, +${it.text("additions")} -${it.text("deletions")})\n") }
            if (files.size >= MAX_PAGES * PER_PAGE) append("[Only the first ${files.size} files are here.]\n")
            if (remarks.isNotEmpty()) append("\nComments on the code so far:\n")
            remarks.forEach { append("- ${it.obj("user")?.text("login")} on ${it.text("path")}${it.text("line")?.let { n -> ":$n" }.orEmpty()}: ${it.text("body").orEmpty().take(500)}\n") }
            append("\nThe changes, with line numbers of the new version:\n")
        }
        files.forEach { file ->
            val patch = file.text("patch")
            pieces += "\n=== ${file.text("filename")}\n" + if (patch == null) "[GitHub shows no changes for this file: it's binary, only renamed, or too big. Read it with file.]\n" else numbered(patch)
        }
        // As many whole files as fit in each part.
        val parts = mutableListOf(StringBuilder())
        pieces.flatMap { it.chunked(PART) }.forEach { piece ->
            if (parts.last().isNotEmpty() && parts.last().length + piece.length > PART) parts += StringBuilder()
            parts.last().append(piece)
        }
        return parts.map { it.toString() }
    }

    private class NothingThere(message: String) : ChatException(message)

    private fun JsonObject.obj(name: String) = get(name) as? JsonObject

    companion object {
        private const val MAX_ANSWER = 16L * 1024 * 1024
        /** GitHub leaves the changes out of longer lists. */
        private const val PER_PAGE = 60
        private const val MAX_PAGES = 5
        private const val PART = 26_000

        /** A patch with the new version's line numbers in front, so comments land on the right line. */
        fun numbered(patch: String): String = parsePatch("--- a/x\n+++ b/x\n$patch").flatMap { it.rows }.let { rows ->
            val out = StringBuilder()
            val added = mutableListOf<DiffRow>()
            fun settle() { added.forEach { out.append("${it.right} +${it.new}\n") }; added.clear() }
            rows.forEach { row ->
                if (row.skipped > 0) { settle(); out.append("...\n"); return@forEach }
                if (row.same) { settle(); out.append("${row.right}  ${row.new}\n"); return@forEach }
                row.old?.let { out.append("- $it\n") }
                if (row.new != null) added += row
            }
            settle()
            out.toString()
        }

        private const val REVIEW_SCHEMA = """{"type":"object","properties":{
"pull_request":{"type":"string","description":"Its address, like https://github.com/owner/repo/pull/12"},
"verdict":{"type":"string","enum":["comment","approve","request_changes"],"description":"comment unless the person said otherwise"},
"summary":{"type":"string","description":"The review as a whole, in Markdown"},
"comments":{"type":"array","items":{"type":"object","properties":{"path":{"type":"string"},"line":{"type":"integer"},"text":{"type":"string"}},"required":["path","line","text"]},"description":"Comments on lines. Optional."}},"required":["pull_request","verdict","summary"]}"""
    }
}

/** For a message the person wants answered with a code review. */
internal const val REVIEW = """The person asked for a code review. Review what they point to: a pull request, the changes in a folder (with git, "git status" and "git diff" show them), or the code in the chat. If it isn't clear what to review, ask.
Read all of the changes first, then enough of the code around them to know how they're used. Look for, in this order:
1. Bugs: wrong results, crashes, missed cases, races, broken callers, lost data.
2. Security: input that's trusted too much, injection, leaked secrets, missing checks on who may do what.
3. What the change says it does but doesn't, and tests that are missing for behaviour that matters.
4. Slowness that will be felt, and code that's hard to follow or repeats what exists.
Before you report something, try to prove yourself wrong: follow the code, and run it or its tests if you have a way to. Leave out what you can't back up, matters of taste, and anything a formatter would settle.
Answer with a verdict in one or two sentences, then the findings, worst first. Give each the file and line, what goes wrong and when, and a fix as a short ```diff block. If you find nothing, say so and say what you checked. Don't change files or post anything unless the person asks."""
