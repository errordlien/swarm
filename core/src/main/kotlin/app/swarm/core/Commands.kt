package app.swarm.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/*
 * Which commands are routine. Only ones that read the same in PowerShell and
 * sh, and whose every option is on a list here: what isn't understood is a
 * question, as it always was.
 */

/** One program and what it's given. [piped] if it reads what the one before it printed. */
internal class Command(val words: List<String>, val piped: Boolean)

private val BARE = Regex("[A-Za-z0-9_./:=+^%@~-]")
/** PowerShell takes these for quotes too. */
private const val OTHER_QUOTES = "‘’‚‛“”„"

/** Takes [line] apart, or gives null if anything in it could mean more than it seems to. */
internal fun plainCommands(line: String): List<Command>? {
    val text = line.replace("\r\n", "\n").trim()
    if (text.isEmpty() || text.length > 20_000) return null
    val all = mutableListOf<Command>()
    var words = mutableListOf<String>()
    var piped = false
    var at = 0
    fun end(next: Boolean): Boolean {
        if (words.isEmpty()) return false
        all += Command(words, piped)
        words = mutableListOf()
        piped = next
        return true
    }
    while (at < text.length) {
        val c = text[at]
        when {
            c == ' ' || c == '\t' -> at++
            c == '\n' -> { if (words.isNotEmpty()) end(false) else if (piped) return null; at++ }
            c == ';' -> { if (!end(false)) return null; at++ }
            text.startsWith("&&", at) -> { if (!end(false)) return null; at += 2 }
            text.startsWith("||", at) -> return null
            c == '|' -> { if (!end(true)) return null; at++ }
            text.startsWith("2>&1", at) && (at + 4 == text.length || text[at + 4] in " \t\n;|") -> { if (words.isEmpty()) return null; at += 4 }
            else -> {
                val word = StringBuilder()
                // Both treat some of these specially at the start of a word.
                if (c in "@~%^=+") return null
                while (at < text.length && text[at] !in " \t\n;|") {
                    val d = text[at]
                    if (d == '\'' || d == '"') {
                        val close = text.indexOf(d, at + 1)
                        if (close < 0) return null
                        val said = text.substring(at + 1, close)
                        // PowerShell 5 drops the quotes inside an argument when it starts a program, so they'd split it.
                        if (said.any { it == '"' || it in OTHER_QUOTES || (it.isISOControl() && it != '\n' && it != '\t') } || said.endsWith("\\")) return null
                        if (d == '"' && said.any { it in "$`\\" }) return null
                        word.append(said)
                        at = close + 1
                        // More after it would be another word to one and not to the other.
                        if (at < text.length && text[at] !in " \t\n;|") return null
                    } else if (d == '\\' && word.toString() == "." && words.isEmpty() && isWindows) { word.append('/'); at++ }
                    else if (BARE.matches(d.toString())) { word.append(d); at++ } else return null
                }
                // PowerShell 5 leaves empty ones out.
                if (word.isEmpty()) return null
                words += word.toString()
            }
        }
    }
    if (words.isEmpty()) { if (piped) return null } else end(false)
    return all.ifEmpty { null }
}

/** Why [command], started in [folder], needs the person. */
internal suspend fun commandDoubt(folder: File, command: String): Doubt? = look(folder, command)?.let {
    // Where a push goes can change from one time to the next, though the command is the same.
    if (it.covers == null && it.instead == null && PUSH.containsMatchIn(command)) Doubt(it.why, once = true) else it
}

internal fun pushes(command: String) = PUSH.containsMatchIn(command)

private val PUSH = Regex("\\bgit\\b[\\s\\S]*\\bpush\\b", RegexOption.IGNORE_CASE)

private suspend fun look(folder: File, command: String): Doubt? {
    val commands = plainCommands(command) ?: return Doubt()
    val root = LocalFiles(folder)
    var at = folder
    val covers = linkedMapOf<String, String>()
    // What's checked here is how things are now, and that's over once one of the commands changes something.
    var changed = false
    suspend fun inside(path: String): File? {
        if (!isPlainPath(path) || ':' in path) return null
        val file = File(at, path)
        return file.takeIf { root.holds(it.relativeTo(folder).path) }
    }
    commands.forEachIndexed { i, one ->
        val name = one.words.first()
        val args = one.words.drop(1)
        if (one.piped) return@forEachIndexed if (isFilter(name, args)) Unit else return Doubt()
        if (name == "cd") {
            // Only at the start, so it's clear where the rest runs.
            if (i != 0 || args.size != 1) return Doubt()
            at = inside(args[0])?.takeIf { it.isDirectory } ?: return Doubt()
            return@forEachIndexed
        }
        if (name == "git") {
            var rest = args
            var place = at
            if (changed && rest.any { it == "-C" || it == "push" }) return Doubt(instead = APART)
            while (true) {
                if (rest.firstOrNull() == "--no-pager" || rest.firstOrNull() == "-P") rest = rest.drop(1)
                else if (rest.firstOrNull() == "-C" && rest.size > 1) { place = inside(rest[1])?.takeIf { it.isDirectory } ?: return Doubt(); rest = rest.drop(2) }
                else break
            }
            val git = Git(place)
            val doubt = git.doubt(rest)
            if (rest.firstOrNull() !in LOOKS) changed = true
            if (doubt == null) return@forEachIndexed
            if (doubt.covers == null) return doubt
            doubt.covers.forEach { covers[it] = doubt.always.orEmpty() }
            return@forEachIndexed
        }
        if (name == "pwd" && args.isEmpty()) return@forEachIndexed
        if (name in LISTERS || name in READERS) {
            val (options, paths) = args.partition { it.startsWith("-") }
            if (options.any { it !in (if (name in LISTERS) setOf("-l", "-a", "-la", "-al", "-1", "-h", "-lh", "-lah", "-Force", "-Name") else setOf("-n", "-Raw")) }) return Doubt()
            if (name in READERS && paths.isEmpty()) return Doubt()
            if (changed && paths.isNotEmpty()) return Doubt(instead = APART)
            if (paths.any { inside(it) == null }) return Doubt()
            return@forEachIndexed
        }
        if (name == "gh" && looksOnGitHub(args)) return@forEachIndexed
        val kind = builder(name, args) ?: return Doubt()
        covers["${at.path}\nbuild $kind"] = kind
        changed = true
    }
    if (covers.isEmpty()) return null
    val kinds = covers.values.distinct().joinToString(" and ")
    return Doubt(
        "This runs the project's own code on this computer, as you. If you always allow it, that includes code the model has just written.",
        covers = covers.keys.toList(), always = "Allow $kinds here in this chat",
    )
}

private const val APART = "Nothing was run. Swarm checks a push, and files a command reads, before it starts, and here something earlier in the same command could change that. Run the earlier part first, and then this in a command of its own."
/** Git commands after which the folder and the branch are what they were. */
private val LOOKS = setOf("status", "log", "show", "diff", "blame", "ls-files", "ls-tree", "rev-parse", "merge-base", "describe", "shortlog", "reflog", "rev-list", "grep", "remote", "config", "tag", "fetch")
private val LISTERS = setOf("ls", "dir", "Get-ChildItem", "gci")
private val READERS = setOf("cat", "type", "Get-Content", "gc")

private fun isFilter(name: String, args: List<String>): Boolean = when (name) {
    "head", "tail" -> args.isEmpty() || args.singleOrNull()?.let { Regex("-(n)?\\d{1,6}").matches(it) } == true || (args.size == 2 && args[0] == "-n" && Regex("\\d{1,6}").matches(args[1]))
    "wc" -> args == listOf("-l")
    "Select-Object", "select" -> args.size == 2 && args[0] in setOf("-First", "-Last") && Regex("\\d{1,6}").matches(args[1])
    "grep" -> args.dropLast(1).all { it in setOf("-i", "-n", "-v", "-E", "-F", "-c", "-in", "-iE", "-vE", "-nE") } && args.lastOrNull()?.startsWith("-") == false
    "Select-String" -> args.size == 1 && !args[0].startsWith("-")
    else -> false
}

/** A path, branch or commit that stays inside the folder, going by what it says. */
private fun isPlainPath(text: String): Boolean = text.isNotEmpty() && text[0] !in "/~-:\\" && '\\' !in text && "://" !in text && !Regex("^[A-Za-z]:").containsMatchIn(text) && text.split('/').none { it == ".." } && text.none { it.isISOControl() }

private val LOOK_GH = mapOf("pr" to setOf("view", "list", "status", "checks", "diff"), "issue" to setOf("view", "list", "status"), "run" to setOf("view", "list"), "repo" to setOf("view"), "release" to setOf("view", "list"))

private fun looksOnGitHub(args: List<String>): Boolean {
    if (args.size < 2 || args[1] !in LOOK_GH[args[0]].orEmpty()) return false
    val options = Options(flags("--comments --log --log-failed --name-only --patch --draft --closed --required --verbose -c"), flags("--json --jq -q --limit -L --state -s --author -A --label -l --search -S --branch -b --base -B --head -H --repo -R --job -j --workflow -w --status"))
    return options.positional(args.drop(2))?.all { Regex("[\\w./-]{1,200}").matches(it) } == true
}

/** What kind of build or test this is, if it's only that. */
private fun builder(name: String, args: List<String>): String? {
    // npm and Gradle start through a batch file on Windows, which reads some characters in its own way, quoted or not.
    val plain = args.all { Regex("[A-Za-z0-9_./:=*+-]+").matches(it) && isPlainPath(it.trimStart('-', ':').substringAfter('=').ifEmpty { "x" }.trimStart(':').ifEmpty { "x" }) && "://" !in it }
    if (!plain || args.any { PUBLISHES.containsMatchIn(it) }) return null
    val first = args.firstOrNull()
    val others = args.drop(1).filter { !it.startsWith("-") }
    return when (name) {
        "./gradlew", "./gradlew.bat", "gradle" -> "Gradle".takeIf { args.none { it == "-I" || it.startsWith("--init-script") || it.startsWith("--include-build") } }
        "./mvnw", "./mvnw.cmd", "mvn" -> "Maven"
        "npm", "pnpm", "yarn" -> "$name".takeIf { (first in setOf("test", "t", "ci") || (first == "install" && others.isEmpty()) || (first == "run" && others.isNotEmpty()) || (first == null && name == "yarn")) }
        "cargo" -> name.takeIf { first in setOf("build", "test", "check", "clippy", "fmt", "run", "bench") && args.none { it.startsWith("--config") } }
        "go" -> name.takeIf { first in setOf("build", "test", "vet", "fmt") && args.none { Regex("-?-(exec|toolexec|o)(=.*)?").matches(it) } }
        "dotnet" -> name.takeIf { first in setOf("build", "test", "restore", "format") }
        "pytest" -> "Python tests"
        "python", "python3", "py" -> "Python tests".takeIf { first == "-m" && args.getOrNull(1) in setOf("pytest", "unittest") }
        "make" -> name
        else -> null
    }
}

private val PUBLISHES = Regex("publish|deploy|release|upload|push|login|sign|clean-?all|destroy", RegexOption.IGNORE_CASE)

private fun flags(all: String) = all.split(' ').filter { it.isNotEmpty() }.toSet()

/** The options of one command that are known to be harmless. [valued] ones take what follows. */
private class Options(val plain: Set<String>, val valued: Set<String> = emptySet(), val numbers: Regex? = null) {
    /** What isn't an option, or null if one isn't known. */
    fun positional(args: List<String>): List<String>? {
        val rest = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val arg = args[i++]
            when {
                // What follows are paths.
                arg == "--" -> { rest += args.drop(i); if (args.drop(i).any { it.startsWith("-") }) return null; i = args.size }
                !arg.startsWith("-") -> rest += arg
                arg in plain || numbers?.matches(arg) == true -> Unit
                arg in valued -> if (i++ >= args.size) return null
                arg.startsWith("--") && arg.substringBefore('=') in valued && '=' in arg -> Unit
                else -> return null
            }
        }
        return rest
    }
}

/** What Git would do in [folder], which has to be the top of a repository. */
internal class Git(private val folder: File) {
    private suspend fun run(vararg args: String, seconds: Long = 10): String? = withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(listOf("git") + args).directory(folder).redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                environment()["GIT_TERMINAL_PROMPT"] = "0"
                environment()["GIT_OPTIONAL_LOCKS"] = "0"
            }.start()
        } catch (_: IOException) { return@withContext null }
        try {
            process.outputStream.close()
            val said = StringBuffer()
            val reader = thread(isDaemon = true) { runCatching { process.inputStream.reader().use { from -> val part = CharArray(8192); while (said.length < MOST) { val n = from.read(part); if (n < 0) break; said.append(part, 0, n) } } } }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (process.isAlive && System.nanoTime() < end) delay(10)
            if (process.isAlive) return@withContext null
            reader.join(2_000)
            said.toString().takeIf { process.exitValue() == 0 && !reader.isAlive && it.length < MOST }
        } finally {
            if (process.isAlive) { process.descendants().forEach { it.destroyForcibly() }; process.destroyForcibly() }
        }
    }

    /** Settings in the repository itself can have Git start other programs. Git's own file storage for big files is fine. */
    private suspend fun startsPrograms(): Boolean {
        // The scope of each, then its name and value. What's set for the whole computer is the person's own.
        val all = run("config", "--show-scope", "--includes", "--null", "--list") ?: return true
        return all.split('\u0000').chunked(2).filter { it.size == 2 && it[0] in setOf("local", "worktree") }.any { (_, entry) ->
            val name = entry.substringBefore('\n').lowercase()
            val value = entry.substringAfter('\n', "true").lowercase()
            val last = name.substringAfterLast('.')
            when {
                value.startsWith("!") || name.startsWith("alias.") -> true
                value in setOf("true", "false", "") || name.startsWith("filter.lfs.") || name.startsWith("branch.") -> false
                name.startsWith("remote.") -> last !in setOf("url", "pushurl", "fetch", "push", "tagopt", "gh-resolved", "partialclonefilter")
                else -> PROGRAMS.containsMatchIn(name)
            }
        }
    }

    private suspend fun hooks(): Set<String> {
        val path = run("rev-parse", "--git-path", "hooks")?.trim() ?: return setOf("?")
        val dir = File(path).let { if (it.isAbsolute) it else File(folder, path) }
        return withContext(Dispatchers.IO) { dir.list().orEmpty() }.filter { !it.endsWith(".sample") }.map { it.substringBefore('.') }.toSet()
    }

    suspend fun doubt(args: List<String>): Doubt? {
        // Git would look for a repository further up, or take this folder itself for one.
        if (!withContext(Dispatchers.IO) { File(folder, ".git").exists() }) return Doubt()
        val name = args.firstOrNull() ?: return Doubt()
        val rest = args.drop(1)
        if (name == "push") return push(rest)
        val words = (known(name, rest) ?: return Doubt())
        if (words.any { !isPlainPath(it) }) return Doubt()
        if (startsPrograms()) return Doubt("This repository has its own settings that make Git start other programs.")
        if (name == "add") words.firstOrNull(::holdsSecrets)?.let { return Doubt("${visible(it)}: files with names like this often hold passwords or keys.") }
        if ((name == "fetch" || name == "pull") && words.isNotEmpty() && !isRemote(words[0])) return Doubt()
        return hooked(name)
    }

    private suspend fun isRemote(name: String) = run("remote")?.lines()?.contains(name) == true

    private suspend fun hooked(name: String): Doubt? {
        val runs = when (name) {
            "commit" -> setOf("pre-commit", "prepare-commit-msg", "commit-msg", "post-commit")
            "switch", "checkout" -> setOf("post-checkout")
            "merge", "pull", "cherry-pick", "revert", "rebase" -> setOf("pre-merge-commit", "pre-commit", "prepare-commit-msg", "commit-msg", "post-commit", "post-merge", "pre-rebase", "post-rewrite", "post-checkout")
            "push" -> setOf("pre-push")
            else -> return null
        } + setOf("?", "reference-transaction", "post-index-change")
        if (hooks().none { it in runs }) return null
        return Doubt("This repository runs its own scripts on \"git $name\".", covers = listOf("${folder.path}\nhooks"), always = "this repository's scripts")
    }

    /** What's left of [rest] besides options, if this is one of the everyday uses of a command. */
    private fun known(name: String, rest: List<String>): List<String>? = when (name) {
        "status" -> Options(flags("-s --short -b --branch -sb --porcelain -uno -uall --ignored --long")).positional(rest)
        "log", "show", "diff" -> Options(
            flags("--oneline --stat --name-only --name-status --graph --all --decorate -p --patch --cached --staged --numstat --shortstat --no-color -w -b --word-diff --no-merges --merges --first-parent --reverse --summary --abbrev-commit --follow --merge-base --no-patch -s --branches --remotes --tags --check --no-ext-diff --no-textconv --ignore-all-space --minimal --quiet"),
            flags("-n --max-count --skip --since --until --after --before --author --grep --format --pretty --date -S -G -L --diff-filter --unified --decorate --color --stat"), Regex("-(U)?\\d{1,5}|-n\\d{1,5}"),
        ).positional(rest)
        "blame" -> Options(flags("-w -s -e"), flags("-L")).positional(rest)
        "ls-files" -> Options(flags("-m -o -d -s --others --modified --exclude-standard --stage --cached")).positional(rest)
        "ls-tree" -> Options(flags("-r --name-only -l")).positional(rest)
        "rev-parse" -> Options(flags("--abbrev-ref --short --show-toplevel --verify --symbolic-full-name --is-inside-work-tree")).positional(rest)
        "merge-base", "describe", "shortlog", "reflog", "rev-list" -> Options(flags("--tags --always --is-ancestor -s -n -sn --count --left-right --dirty --all"), numbers = Regex("-\\d{1,5}")).positional(rest)?.takeIf { name != "reflog" || it.firstOrNull() !in setOf("expire", "delete") }
        "grep" -> Options(flags("-n -i -l -w -E -F -c --count --cached -in -ni -rn")).positional(rest)
        "remote" -> Options(flags("-v --verbose")).positional(rest)?.takeIf { it.isEmpty() || (it.size == 2 && it[0] == "get-url") }
        "config" -> rest.takeIf { it.size == 2 && it[0] == "--get" && Regex("(user\\.(name|email)|init\\.defaultBranch|core\\.autocrlf|branch\\.[\\w./-]+\\.(remote|merge))").matches(it[1]) }?.drop(1)
        "tag" -> Options(flags("-l --list -n")).positional(rest)?.takeIf { it.isEmpty() || rest.any { arg -> arg == "-l" || arg == "--list" } }
        "branch" -> Options(flags("-a -r -v -vv -avv --all --remotes --list --show-current --merged --no-merged -d --delete")).positional(rest)
        "add" -> Options(flags("-A --all -u --update -N --intent-to-add -v")).positional(rest)
        "commit" -> Options(flags("-a --all --amend --no-edit -q --quiet -s --signoff --allow-empty -v"), flags("-m --message -am")).positional(rest)
        "switch" -> Options(flags("-c --create -t --track -")).positional(rest)
        // Without -b it can also throw away changes to a file.
        "checkout" -> Options(flags("-b -t --track")).positional(rest)?.takeIf { "-b" in rest }
        "fetch" -> Options(flags("--all --prune -p --tags --quiet -q --unshallow"), flags("--depth")).positional(rest)?.takeIf { all -> all.all(::isName) }
        "pull" -> Options(flags("--ff-only --rebase --no-rebase --no-edit -q --quiet --prune")).positional(rest)?.takeIf { all -> all.all(::isName) }
        "merge" -> Options(flags("--no-ff --ff-only --no-edit --abort --squash"), flags("-m")).positional(rest)
        "rebase" -> Options(flags("--abort --skip"), flags("--onto")).positional(rest)?.takeIf { "--onto" !in rest }
        "cherry-pick", "revert" -> Options(flags("--no-edit --abort --no-commit -n -x")).positional(rest)
        "stash" -> Options(flags("-p --patch --stat -u --include-untracked"), flags("-m --message")).positional(rest)?.takeIf { it.isEmpty() || it[0] in setOf("list", "show", "push", "pop", "apply") }
        "mv" -> Options(emptySet()).positional(rest)
        "rm" -> Options(flags("--cached -r")).positional(rest)
        "restore" -> Options(flags("--staged -S")).positional(rest)?.takeIf { "--staged" in rest || "-S" in rest }
        "reset" -> Options(flags("--soft --mixed -q --quiet")).positional(rest)
        else -> null
    }

    private fun isName(text: String) = Regex("[\\w][\\w./-]{0,200}").matches(text)

    /** Git itself is asked where it would go, as settings can send it elsewhere than the command says. */
    private suspend fun push(rest: List<String>): Doubt? {
        val words = Options(flags("-u --set-upstream -q --quiet -v --verbose --progress")).positional(rest)
            ?: return Doubt(if (rest.any { it.startsWith("-f") || it.startsWith("--force") }) "This can overwrite what others have pushed." else null, once = rest.any { it.startsWith("-f") || it.startsWith("--force") })
        if (words.any { word -> !word.removePrefix("+").split(':').all { it.isEmpty() || isName(it) } } || words.any { it.startsWith("+") || it.startsWith(":") || it.endsWith(":") }) return Doubt("This overwrites or deletes a branch.", once = true)
        if (startsPrograms()) return Doubt("This repository has its own settings that make Git start other programs.")
        val remotes = run("remote")?.lines()?.filter { it.isNotBlank() }.orEmpty()
        if (words.isNotEmpty() && words[0] !in remotes) return Doubt("This sends the code somewhere that isn't set up for this repository.")
        val tried = run("push", "--dry-run", "--porcelain", "--no-verify", *rest.filter { it !in setOf("-q", "--quiet", "-v", "--verbose", "--progress") }.toTypedArray(), seconds = 30)
            ?: return Doubt("Swarm couldn't check first which branch this goes to.")
        val moves = tried.lines().filter { it.count { c -> c == '\t' } >= 2 }.map { it.split('\t') }
        for ((flag, refs) in moves) {
            val to = refs.substringAfterLast(':')
            val branch = to.removePrefix("refs/heads/")
            if (flag == "=") continue
            if (branch == to) return Doubt("This publishes a tag, which can start a release.", once = true)
            val main = remotes.mapNotNull { run("symbolic-ref", "--short", "refs/remotes/$it/HEAD")?.trim()?.removePrefix("$it/") }
            if (isMainBranch(branch, null) || main.any { it.equals(branch, ignoreCase = true) }) return Doubt("This goes straight to \"${visible(branch)}\", with no pull request where it can be checked first.", once = true)
            if (flag != " " && flag != "*") return Doubt("This overwrites or deletes the branch \"${visible(branch)}\".", once = true)
            val files = run("log", "--format=", "--name-only", "--no-ext-diff", "-z", refs.substringBeforeLast(':'), "--not", "--remotes") ?: return Doubt("Swarm couldn't check what this sends.")
            files.split('\u0000', '\n').firstOrNull { it.isNotBlank() && holdsSecrets(it) }?.let { return Doubt("This sends ${visible(it)}. Files with names like this often hold passwords or keys.") }
        }
        return hooked("push")
    }

    private companion object {
        const val MOST = 4_000_000
        val PROGRAMS = Regex("fsmonitor|command|hookspath|proxy|textconv|external|process|\\.clean|smudge|pack$|pager|editor|askpass|program|helper|driver|^diff\\..*\\.|^difftool|^mergetool|insteadof|^protocol\\.")
    }
}

/** Why changing [spot] needs the person. Routine only in a Git repository on this computer, where changes show and can be undone. */
internal suspend fun changeDoubt(spot: Spot?): Doubt? {
    // Nobody else has that one. What leaves it is looked at then.
    if (spot?.mount?.files is Checkout) return null
    val files = spot?.mount?.files as? LocalFiles ?: return Doubt()
    val path = files.inRepository(spot.path) ?: return Doubt()
    return touchy(path)?.let { Doubt(it) }
}
