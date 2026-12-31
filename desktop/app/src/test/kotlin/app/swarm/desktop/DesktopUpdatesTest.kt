package app.swarm.desktop

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopUpdatesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `says once how the last install went`() {
        assertNull(lastInstall(folder.root))
        File(folder.root, "result.txt").writeText("0.0.1-nightly.10 1603")
        val last = lastInstall(folder.root)!!
        assertEquals("0.0.1-nightly.10", last.version)
        assertFalse(last.worked)
        assertNull(lastInstall(folder.root))
        File(folder.root, "result.txt").writeText("0.0.1-nightly.10 3010")
        assertTrue(lastInstall(folder.root)!!.worked)
        File(folder.root, "result.txt").writeText("half")
        assertNull(lastInstall(folder.root))
    }

    @Test fun `only an installed release updates itself`() = assertNull(desktopUpdates(folder.root, CoroutineScope(Dispatchers.Default)))
}
