package app.swarm.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** Files in encrypted chats. The messages are checked by tests/integration.py, against an app that isn't ours. */
class CryptTest {
    @Test
    fun filesComeBackAsTheyWere() {
        for (size in listOf(0, 1, 16, 100_000)) {
            val bytes = randomBytes(size)
            val (locked, about) = lockFile(bytes)
            assertEquals(size, locked.size)
            assertArrayEquals(bytes, unlockFile(locked, about))
        }
    }

    @Test
    fun changedOrOddFilesAreRefused() {
        val (locked, about) = lockFile("a letter".encodeToByteArray())
        fun refused(bytes: ByteArray, about: JsonObject) { assertThrows(IOException::class.java) { unlockFile(bytes, about) } }
        refused(locked.copyOf().also { it[0] = (it[0] + 1).toByte() }, about)
        for (name in listOf("key", "iv", "hashes", "v")) refused(locked, JsonObject(about - name))
        refused(locked, JsonObject(about + ("v" to JsonPrimitive("v1"))))
        refused(locked, JsonObject(about + ("iv" to JsonPrimitive("!"))))
        refused(locked, JsonObject(about + ("key" to buildJsonObject { put("alg", "A256CTR"); put("k", "AAAA") })))
    }
}
