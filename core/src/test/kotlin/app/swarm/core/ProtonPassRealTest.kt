package app.swarm.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertThrows

/** With Proton's real tool, downloaded from them. Nobody signs in, so it shows only that the commands Swarm uses still exist. */
class ProtonPassRealTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `the commands are still there`() {
        assumeTrue("SWARM_PROTON_PASS isn't set", System.getenv("SWARM_PROTON_PASS") == "1")
        val dir = folder.newFolder()
        // Downloads it, and then Proton turns down a token that was never theirs.
        val e = assertThrows(ChatException::class.java) { runBlocking { ProtonPass(dir).check("pst_notarealtoken1234567890::bm90YXJlYWxrZXk") {} } }
        // Its own words, so it did read the token from where Swarm puts it.
        assertTrue(e.message!!, "personal access token" in e.message!!.lowercase())
        val tool = dir.listFiles()!!.first { it.name == "pass-cli" || it.name == "pass-cli.exe" }
        fun say(vararg command: String) = ProcessBuilder(listOf(tool.path) + command).redirectErrorStream(true).apply {
            environment() += mapOf("PROTON_PASS_SESSION_DIR" to folder.newFolder().path, "PROTON_PASS_KEY_PROVIDER" to "env", "PROTON_PASS_ENCRYPTION_KEY" to "0".repeat(64), "PROTON_PASS_NO_UPDATE_CHECK" to "1")
        }.start().inputStream.reader().readText()
        fun help(vararg command: String) = say(*command, "--help")
        fun has(text: String, vararg parts: String) = parts.forEach { assertTrue("$it isn't in:\n$text", it in text) }
        // How tokens look, which is how Swarm finds one in what's pasted.
        has(help("login"), "pst_<token>::<key>")
        has(help("vault", "list"), "--output")
        has(help("item", "list"), "--share-id", "--filter-state", "--output", "--show-secrets")
        has(help("item", "view"), "--share-id", "--item-id", "--field", "--output")
        has(help("item", "totp"), "--share-id", "--item-id", "--output")
        // What Proton tells AI agents, which people get along with a token. When this changes, see whether Swarm should do something differently.
        val told = say("agent", "instructions").also(::println)
        has(told, "pass-cli vault list", "pass-cli item list", "pass-cli item view", "--field", "--output json", "PROTON_PASS_AGENT_REASON", "PROTON_PASS_PERSONAL_ACCESS_TOKEN", "PROTON_PASS_SESSION_DIR")
        // The names its answers use, as it has them built in.
        val inside = tool.readBytes().toString(Charsets.ISO_8859_1)
        assertEquals(emptyList<String>(), listOf("share_id", "totp_uri", "urls", "PROTON_PASS_PERSONAL_ACCESS_TOKEN", "PROTON_PASS_AGENT_REASON", "PROTON_PASS_ENCRYPTION_KEY", "PROTON_PASS_SESSION_DIR").filter { it !in inside })
    }
}
