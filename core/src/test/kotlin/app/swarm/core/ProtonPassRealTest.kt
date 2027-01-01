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
        println("Said: ${e.message}")
        assertTrue(e.message!!, "token" in e.message!!)
        val tool = dir.listFiles()!!.first { it.name == "pass-cli" || it.name == "pass-cli.exe" }
        fun help(vararg command: String) = ProcessBuilder(listOf(tool.path) + command + "--help").redirectErrorStream(true).start().inputStream.reader().readText()
        fun has(text: String, vararg parts: String) = parts.forEach { assertTrue("$it isn't in:\n$text", it in text) }
        println(help("login"))
        has(help("vault", "list"), "--output")
        has(help("item", "list"), "--share-id", "--filter-state", "--output", "--show-secrets")
        has(help("item", "view"), "--share-id", "--item-id", "--field", "--output")
        has(help("item", "totp"), "--share-id", "--item-id", "--output")
        // The names its answers use, as it has them built in.
        val inside = tool.readBytes().toString(Charsets.ISO_8859_1)
        assertEquals(emptyList<String>(), listOf("share_id", "totp_uri", "urls", "PROTON_PASS_PERSONAL_ACCESS_TOKEN", "PROTON_PASS_AGENT_REASON", "PROTON_PASS_ENCRYPTION_KEY", "PROTON_PASS_SESSION_DIR").filter { it !in inside })
        Regex("PROTON_PASS_[A-Z_]+").findAll(inside).map { it.value }.distinct().forEach { println(it) }
        listOf("item_username", "vault_id", "item_type", "content_format_version", "extra_fields", "PROTON_PASS_DISABLE_TELEMETRY").forEach { println("$it: ${it in inside}") }
        Regex("[ -~]{0,120}(totp_uri|share_id)[ -~]{0,200}").findAll(inside).take(25).forEach { println(it.value) }
        println(help("item", "list")); println(help("item", "view")); println(help("vault", "list")); println(help("share", "list"))
    }
}
