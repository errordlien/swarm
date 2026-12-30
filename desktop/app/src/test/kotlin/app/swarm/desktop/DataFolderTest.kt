package app.swarm.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DataFolderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `moves everything out of the roaming folder once`() {
        val old = File(folder.root, "Roaming/Swarm")
        val new = File(folder.newFolder("Local"), "SwarmData")
        assertEquals("nothing to move", new, dataFolder(old, new))
        File(old, "chats").mkdirs()
        File(old, "chats/a.json").writeText("hi")
        assertEquals(new, dataFolder(old, new))
        assertEquals("hi", File(new, "chats/a.json").readText())
        assertFalse(old.exists())
        // An older Swarm made another since. What's in the new one stays.
        old.mkdirs()
        assertEquals(new, dataFolder(old, new))
        assertEquals("hi", File(new, "chats/a.json").readText())
    }

    @Test fun `stays put if it can't be moved`() {
        val old = folder.newFolder("Swarm")
        assertEquals(old, dataFolder(old, File(folder.root, "missing/SwarmData")))
    }
}
