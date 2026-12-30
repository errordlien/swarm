package app.swarm.desktop

import com.sun.jna.Platform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class DpapiSecretStoreTest {
    @Test fun `keys come back, and aren't readable in the file`() {
        assumeTrue(Platform.isWindows())
        val file = File.createTempFile("keys", ".bin").apply { delete() }
        DpapiSecretStore(file).write("sk-secret")
        assertEquals("sk-secret", DpapiSecretStore(file).read())
        assertFalse(file.readBytes().decodeToString().contains("sk-secret"))
        file.delete()
    }
}
