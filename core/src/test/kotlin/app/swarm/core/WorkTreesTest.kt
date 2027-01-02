package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkTreesTest {
    @get:Rule val temp = TemporaryFolder()
    private val repository by lazy { temp.newFolder("my shop") }
    private val home by lazy { File(temp.root, "trees") }
    private val one = treeOf("one"); private val two = treeOf("two")

    private fun git(at: File, vararg args: String): String = ProcessBuilder(listOf("git", "-C", at.path, "-c", "user.name=a", "-c", "user.email=a@b", "-c", "core.autocrlf=false") + args).redirectErrorStream(true).start().run { inputStream.readBytes().decodeToString().trim().also { check(waitFor() == 0) { it } } }
    private fun start() { git(repository, "init", "-q", "-b", "main"); File(repository, "a.txt").writeText("first"); git(repository, "add", "-A"); git(repository, "commit", "-qm", "first") }

    @Test fun `each thread has its own, and the folder stays as it was`() {
        start()
        val trees = WorkTrees(home)
        val first = trees.of(repository, one)
        File(first, "a.txt").writeText("changed")
        assertEquals("first", File(repository, "a.txt").readText())
        assertEquals("first", File(trees.of(repository, two), "a.txt").readText())
        assertEquals(treeBranch(one), git(first, "branch", "--show-current"))
        // The same one again, also after a restart and after its folder was deleted.
        assertEquals("changed", File(WorkTrees(home).of(repository, one), "a.txt").readText())
        git(first, "commit", "-qam", "mine"); first.deleteRecursively()
        assertEquals("changed", File(trees.of(repository, one), "a.txt").readText())
        // Without commits or Git there's nothing to have one of.
        val plain = temp.newFolder("plain")
        assertEquals(plain, trees.of(plain, one))
        git(plain, "init", "-q")
        assertEquals(plain, trees.of(plain, one))
    }

    @Test fun `old ones only go if nothing in them would be lost`() {
        start()
        val later = { System.currentTimeMillis() + 30L * 24 * 3_600_000 }
        val trees = WorkTrees(home)
        val merged = trees.of(repository, one); val open = trees.of(repository, two); val dirty = trees.of(repository, treeOf("three"))
        File(merged, "b.txt").writeText("b"); git(merged, "add", "-A"); git(merged, "commit", "-qm", "b"); git(repository, "merge", "-q", treeBranch(one))
        File(open, "c.txt").writeText("c"); git(open, "add", "-A"); git(open, "commit", "-qm", "c")
        File(dirty, "a.txt").writeText("not saved")
        WorkTrees(home).tidy()
        assertTrue(merged.exists())
        WorkTrees(home, later).tidy()
        assertEquals(listOf(false, true, true), listOf(merged, open, dirty).map { it.exists() })
        assertFalse(treeBranch(one) in git(repository, "branch"))
    }

    @Test fun `a linked folder is the thread's own tree of it`() = runBlocking {
        start()
        val link = ProjectFolder("f", "Shop", FolderKind.DEVICE)
        var state = SwarmState(settings = Settings(projects = listOf(Project("p", "P", folders = listOf(link))), held = mapOf("f" to HeldFolder(FolderKind.DEVICE, repository.path))))
        val folders = LinkedFolders(FolderPlaces({ LocalFiles(File(it)) }, paths = true), { state }, CoroutineScope(Dispatchers.Default), { null }, { throw AssertionError() }, WorkTrees(home)) { _, _, _ -> throw AssertionError() }
        val mine = folders.mounts(listOf(link), tree = one).single()
        mine.files.write("a.txt", "changed".encodeToByteArray(), mine.files.version("a.txt"))
        assertEquals("first", File(repository, "a.txt").readText())
        assertEquals("Shop", mine.name)
        assertEquals(mine.folder, folders.forCommands(mine.key)!!.folder)
        assertTrue(treeBranch(one) in aboutTrees(listOf(mine))!!)
        assertEquals("first", folders.mounts(listOf(link)).single().files.read("a.txt", 100).bytes.decodeToString())
        // Unless the person wants them all in the folder itself.
        assertEquals("f", folders.mounts(listOf(link.copy(shared = true)), tree = one).single().key)
        state = state.copy(settings = state.settings.copy(projects = emptyList()))
        assertNull(folders.forCommands(mine.key))
    }
}
