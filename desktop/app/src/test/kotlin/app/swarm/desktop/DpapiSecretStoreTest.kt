package app.swarm.desktop

import app.swarm.core.AttachmentKind
import app.swarm.core.ChatStore
import app.swarm.core.Settings
import com.sun.jna.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DpapiSecretStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `keys come back, and aren't readable in the file`() {
        assumeTrue(Platform.isWindows())
        val file = File.createTempFile("keys", ".bin").apply { delete() }
        DpapiSecretStore(file).write("sk-secret")
        assertEquals("sk-secret", DpapiSecretStore(file).read())
        assertFalse(file.readBytes().decodeToString().contains("sk-secret"))
        file.delete()
    }

    @Test fun `saved chats and their key are encrypted on Windows`() {
        assumeTrue(Platform.isWindows())
        val file = ChatStore(folder.root).addFile("a.txt", "text/plain", "secret".encodeToByteArray(), AttachmentKind.TEXT)
        ChatStore(folder.root, chatKeys(folder.root)).run {
            saveSettings(Settings(instructions = "secret"))
            lockOld()
            assertFalse(exposed)
        }
        val written = folder.root.walk().filter { it.isFile }.toList()
        assertEquals(setOf("chats.key", "settings.json", file.id), written.map { it.name }.toSet())
        written.forEach { assertFalse(it.name, "secret" in it.readBytes().toString(Charsets.ISO_8859_1)) }
        ChatStore(folder.root, chatKeys(folder.root)).run {
            assertEquals("secret", loadSettings().instructions)
            assertEquals("secret", readFile(file.id)!!.decodeToString())
        }
    }
}
