package app.swarm.core

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/*
 * Threads that work on the same Git repository on a PC at the same time would
 * change files under each other. So each gets a working tree of its own there,
 * on a branch of its own, as Git has those for. Folders that aren't
 * repositories are shared as they are.
 */

/** After a folder's id: a thread's own working tree of it. */
internal const val TREE = "@tree-"
private val TREE_ID = Regex("^(.+)$TREE([0-9a-f]{8})$")

/** What a thread's own working trees go by. */
internal fun treeOf(chatId: String) = digestOf("tree for $chatId").take(8)
internal fun treeBranch(tree: String) = "swarm/$tree"
/** A folder's id, and which tree of it is meant, if any. */
internal fun splitTree(id: String): Pair<String, String?> = TREE_ID.find(id)?.destructured?.let { (folder, tree) -> folder to tree } ?: (id to null)

private fun digestOf(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).joinToString("") { "%02x".format(it) }

/** What a thread is told about its own [trees] of folders. */
internal fun aboutTrees(trees: List<Mount>): String? = if (trees.isEmpty()) null else trees.joinToString("\n") { mount ->
    val branch = treeBranch(splitTree(mount.key).second!!)
    "If ${mount.name}/ is a Git repository, you have a working tree of your own of it, on the branch $branch, so what other threads change there doesn't mix with yours."
} + "\nIt starts from the last commit. What isn't in Git, like .env or node_modules, isn't in it. When the work is done, commit it with run_command, and end your answer with the branch's name and that it's brought in with git merge in the folder itself. Don't merge it yourself unless you're asked to."

/** The working trees on this device, in [home]. */
internal class WorkTrees(private val home: File = File(System.getProperty("user.home").orEmpty(), ".swarm/worktrees"), private val now: () -> Long = System::currentTimeMillis) {
    private val known = ConcurrentHashMap<Pair<String, String>, File>()

    /** The folder to use for [tree] of [folder]. It's made when it's first needed. */
    fun of(folder: File, tree: String): File = known.compute(folder.path to tree) { _, was -> was?.takeIf { it.isDirectory } ?: make(folder, tree) }!!

    private fun place(folder: File) = File(home, folder.name.replace(Regex("[^\\w.-]+"), "_").trim('.').ifEmpty { "folder" }.take(40) + "-" + digestOf(folder.path).take(8))

    private fun make(folder: File, tree: String): File {
        // Only the top of one. Further in, the rest of the repository would be missing from what the person linked.
        if (!File(folder, ".git").exists()) return folder
        val at = File(place(folder), tree)
        if (File(at, ".git").exists()) return at
        // Nothing was committed yet, or there's no Git here to do any of it with.
        if (git(folder, "rev-parse", "--verify", "-q", "HEAD^{commit}") == null) return folder
        // Putting files in place would start these, and nobody was asked about that.
        if (git(folder, "config", "--local", "--name-only", "--get-regexp", "^filter\\.").orEmpty().lines().any { it.isNotBlank() && !it.startsWith("filter.lfs.") })
            throw ChatException("This repository's own settings make Git start other programs, so a thread can't have a working copy of it. $TURN_OFF")
        git(folder, "worktree", "prune")
        at.parentFile.mkdirs()
        val branch = treeBranch(tree)
        val there = git(folder, "rev-parse", "--verify", "-q", "refs/heads/$branch") != null
        val made = if (there) git(folder, "worktree", "add", at.path, branch) else git(folder, "worktree", "add", "-b", branch, at.path, "HEAD")
        // Working in the folder itself after all would be just what this is there to prevent.
        if (made == null) throw ChatException("Git couldn't make a working copy for this thread in ${at.path}. $TURN_OFF")
        return at
    }

    /** Takes away those that nobody has touched for weeks, if all that was done in them is in the repository's own branch. */
    fun tidy() {
        home.listFiles().orEmpty().flatMap { it.listFiles().orEmpty().toList() }.filter { File(it, ".git").isFile && treeIsOld(it) }.forEach { at ->
            val main = git(at, "rev-parse", "--path-format=absolute", "--git-common-dir")?.trim()?.let(::File)?.parentFile ?: return@forEach
            val branch = git(at, "symbolic-ref", "--short", "HEAD")?.trim() ?: return@forEach
            if (branch != treeBranch(at.name) || git(at, "status", "--porcelain")?.isBlank() != true) return@forEach
            val top = git(main, "rev-parse", "HEAD")?.trim() ?: return@forEach
            if (git(at, "merge-base", "--is-ancestor", "HEAD", top) == null) return@forEach
            // Without force, so Git has the last word about what would be lost.
            if (git(main, "worktree", "remove", at.path) != null) git(main, "branch", "-d", branch)
        }
    }

    private fun treeIsOld(at: File) = now() - maxOf(at.lastModified(), File(at, ".git").lastModified(), git(at, "rev-parse", "--path-format=absolute", "--git-path", "index")?.trim()?.let { File(it).lastModified() } ?: 0) > KEEP_MS

    /** What Git says, or null if it didn't work. */
    private fun git(folder: File, vararg args: String): String? = try {
        // The repository's own hooks aren't asked for here.
        val process = ProcessBuilder(listOf("git", "-C", folder.path, "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false") + args).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.close()
        val killer = kotlin.concurrent.thread(isDaemon = true) { try { if (!process.waitFor(5, TimeUnit.MINUTES)) process.destroyForcibly() } catch (_: InterruptedException) { } }
        val out = process.inputStream.readBytes().decodeToString()
        (process.waitFor() == 0).also { killer.interrupt() }.let { if (it) out else null }
    } catch (_: IOException) { null }

    private companion object {
        const val KEEP_MS = 14 * 24 * 3_600_000L
        const val TURN_OFF = "To have threads work in the folder itself, turn off \"A working copy for each thread\" in the project's settings."
    }
}
