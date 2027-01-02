package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import java.io.IOException

/**
 * Why a call needs the person, when most like it don't. What a model reads can
 * try to steer it, so this goes by what a call would do and never by what the
 * model says about it. Anything that isn't plainly routine is a question.
 */
class Doubt(
    /** For the person, if there's more to say than what the call shows. */
    val why: String? = null,
    /** A yes counts only for this one call. */
    val once: Boolean = false,
    /** What "always" stands for here, if not what [Tool.covers] says. All of it has to be allowed. */
    val covers: List<String>? = null,
    /** How the button for "always" puts that. */
    val always: String? = null,
    /** What the model should do so this can be looked at properly. It's told that, and the person isn't asked. */
    val instead: String? = null,
)

/** Files that hold secrets, whatever folder they're in. */
private val SECRET_FILE = Regex("""(id_(rsa|dsa|ecdsa|ed25519).*|.*\.(pem|key|pfx|p12|jks|keystore|kdbx|ppk|tfstate|tfvars)|credentials?(\.\w+)?|secrets?(\.\w+)?|service[-_]?account.*\.json|_netrc)""", RegexOption.IGNORE_CASE)
private val SECRET_DOT = Regex("""\.(env(\..*)?|envrc|npmrc|pypirc|netrc|git-credentials|htpasswd)""", RegexOption.IGNORE_CASE)
private val SAMPLE = Regex("""\.env\.(example|sample|template)""", RegexOption.IGNORE_CASE)
/** Names with a dot in front that only ever hold settings for how text looks, or a list of files. */
private val PLAIN_DOTS = setOf(".gitignore", ".editorconfig", ".dockerignore", ".prettierignore", ".eslintignore", ".env.example", ".env.sample", ".env.template")

internal fun holdsSecrets(path: String): Boolean = path.split('/', '\\').last().let { (SECRET_DOT.matches(it) && !SAMPLE.matches(it)) || SECRET_FILE.matches(it) }

/** Why changing the file at [path], inside a repository, is more than changing code. Null if it isn't. */
internal fun touchy(path: String): String? {
    val parts = path.split('/', '\\').filter { it.isNotEmpty() && it != "." }
    return when {
        // Windows has other ways to write a name, which would get past the rest of this.
        parts.any { it == ".." || ':' in it || it.endsWith(".") || it.endsWith(" ") || Regex("~\\d").containsMatchIn(it) || it.any { c -> c.isISOControl() } } -> "This is an unusual way to write a file's name."
        holdsSecrets(path) -> "Files with names like this often hold passwords or keys."
        parts.any { it.startsWith(".") && it.lowercase() !in PLAIN_DOTS } -> "Files and folders that start with a dot can make programs run by themselves, like Git's hooks and GitHub's workflows."
        else -> null
    }
}

/** Branches people build, publish or share from, by what they're usually called. */
private val MAIN_BRANCH = Regex("""main|master|trunk|mainline|production|prod|live|stable|gh-pages|releases?([/_-].*)?""", RegexOption.IGNORE_CASE)
internal fun isMainBranch(name: String, known: String?) = name.removePrefix("refs/").removePrefix("heads/").let { MAIN_BRANCH.matches(it) || it.equals(known, ignoreCase = true) }

/**
 * Whether a web page may be read without asking. Asking for a page tells the
 * site its address, so one that a model made up can carry something out of the
 * chat. One it was given can't, and neither can a few plain words.
 */
internal object Pages {
    /** Nobody but the site itself sees what's asked of these, and they don't fetch other sites on request. */
    private val KNOWN = setOf(
        "github.com", "api.github.com", "raw.githubusercontent.com", "gist.github.com", "docs.github.com", "gitlab.com", "docs.gitlab.com", "stackoverflow.com", "en.wikipedia.org",
        "developer.mozilla.org", "learn.microsoft.com", "docs.python.org", "pypi.org", "registry.npmjs.org", "www.npmjs.com", "nodejs.org", "www.typescriptlang.org", "react.dev",
        "kotlinlang.org", "docs.gradle.org", "developer.android.com", "docs.oracle.com", "central.sonatype.com", "repo1.maven.org", "repo.maven.apache.org", "crates.io", "doc.rust-lang.org",
        "go.dev", "docs.docker.com", "kubernetes.io", "developer.hashicorp.com", "registry.terraform.io", "docs.aws.amazon.com", "cloud.google.com", "developers.google.com", "developers.cloudflare.com",
        "www.postgresql.org", "sqlite.org", "git-scm.com", "spec.matrix.org", "modelcontextprotocol.io", "platform.openai.com", "docs.claude.com",
    )
    private val HOME_NAMES = setOf("local", "localhost", "lan", "home", "internal", "intranet", "corp", "arpa", "test", "invalid", "example", "onion")
    private const val MOST_MADE_UP = 8

    /** Whether this is an address on the person's own network. One that could carry something out isn't looked up to find that. */
    suspend fun atHome(url: HttpUrl): Boolean {
        if (!FoundPages.isPublic(url) || url.host.substringAfterLast('.') in HOME_NAMES) return true
        return !carries(url) && PublicOnly.hides(url.host)
    }

    /** [outside] says whether the chat has something in it that could be steering the model. */
    suspend fun doubt(url: HttpUrl, found: FoundPages, outside: Boolean): Doubt? {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return Doubt("This address has a sign-in written into it.")
        if (!FoundPages.isPublic(url) || url.host.substringAfterLast('.') in HOME_NAMES) return Doubt("This may be on your own network.")
        if (url.port != HttpUrl.defaultPort(url.scheme)) return Doubt("This isn't where websites usually are, but another service on that computer.")
        // Before looking the name up, as that already tells someone about it.
        if (url !in found && outside && url.host !in KNOWN) {
            if (carries(url)) return Doubt("The model wrote this address itself, and it has more in it than a few plain words. An address can carry something from this chat to whoever runs the site.")
            if (!found.madeUp(url, MOST_MADE_UP)) return Doubt("The model has made up many addresses on this site. Together they could carry something from this chat to whoever runs it.")
        }
        val home = withContext(Dispatchers.IO) { try { PublicOnly.lookup(url.host); false } catch (_: ChatException) { true } catch (_: IOException) { false } }
        return if (home) Doubt("This is on your own network.") else null
    }

    private val WORD = Regex("[A-Za-z]{1,20}|\\d{1,4}|(?=.{1,6}$)[A-Za-z]{1,5}\\d{1,4}[A-Za-z]{0,3}")
    private fun plain(text: String) = text.split('-', '_', '.', '+', '~').filter { it.isNotEmpty() }.let { words -> words.size <= 10 && words.all(WORD::matches) }

    /** Whether the address has room for more than saying which page is meant. */
    fun carries(url: HttpUrl): Boolean {
        val host = url.host.split('.')
        val path = url.encodedPathSegments.filter { it.isNotEmpty() }
        val query = (0 until url.querySize).map { url.queryParameterName(it) to url.queryParameterValue(it).orEmpty() }
        return url.host.length > 60 || host.size > 5 || host.any { it.startsWith("xn--") || !plain(it) } ||
            url.encodedPath.length > 120 || path.size > 8 || path.any { !plain(it.removePrefix("@")) } ||
            query.size > 2 || (url.encodedQuery?.length ?: 0) > 30 || query.any { (name, value) -> !WORD.matches(name) || (value.isNotEmpty() && !WORD.matches(value)) }
    }
}

/**
 * GitHub's own tool server. Its tools are known, so those for everyday work
 * can go ahead: looking, and changes on a branch of a repository the person
 * can push to. The rest are for everyone to see, or hard to take back.
 */
internal object GitHubCare {
    /** What a repository is like for whoever's token this is. */
    class Repository(val main: String?, val pushes: Boolean, /** Only for people who were let in. */ val closed: Boolean = false)

    private val WRITES = setOf("create_or_update_file", "push_files", "delete_file")
    private val NAME = Regex("[\\w.-]{1,100}")

    suspend fun doubt(tool: ServerTool, args: JsonObject, look: suspend (String) -> Repository?): Doubt? {
        if (tool.reads) return null
        val repository = listOf(args.text("owner").orEmpty(), args.text("repo").orEmpty()).takeIf { it.all { part -> NAME.matches(part) && part != "." && part != ".." } }?.joinToString("/") ?: return Doubt()
        if (tool.name in WRITES) return write(repository, args.text("branch"), listOfNotNull(args.text("path")) + args.list("files").map { ((it as? JsonObject)?.text("path")).orEmpty() }, look)
        return when (tool.name) {
            "create_branch", "update_pull_request_branch", "create_pull_request", "update_pull_request" -> when {
                // They'd get a message about it.
                args.list("reviewers").isNotEmpty() || args.text("reviewers") != null -> Doubt("This asks other people for a review.")
                look(repository)?.pushes != true -> Doubt("Swarm couldn't see that $repository is a repository you can push to.")
                else -> null
            }
            else -> Doubt()
        }
    }

    private val SENDS = WRITES + setOf("create_pull_request", "update_pull_request")

    /** The repository a call puts something in, if anyone may be able to read it there. */
    suspend fun publishes(tool: ServerTool, args: JsonObject, look: suspend (String) -> Repository?): String? =
        if (tool.name in SENDS) open("${args.text("owner")}/${args.text("repo")}", look) else null

    suspend fun open(repository: String, look: suspend (String) -> Repository?): String? = repository.lowercase().takeIf { look(repository)?.closed != true }

    /** Why committing to these [paths] on [branch] needs the person. */
    suspend fun write(repository: String, branch: String?, paths: List<String>, look: suspend (String) -> Repository?): Doubt? {
        val known = look(repository)
        if (branch.isNullOrBlank() || isMainBranch(branch, known?.main)) return Doubt("This goes straight to ${branch?.takeIf { it.isNotBlank() }?.let { "\"${visible(it)}\"" } ?: "the main branch"} of $repository, with no pull request where it can be checked first.", once = true)
        if (known == null) return Doubt("Swarm couldn't check which branch of $repository is the main one.")
        if (!known.pushes) return Doubt("$repository isn't a repository you can push to.")
        return if (paths.isEmpty()) Doubt() else paths.firstNotNullOfOrNull { path -> touchy(path)?.let { Doubt("${visible(path)}: $it") } }
    }
}
