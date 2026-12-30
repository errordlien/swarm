package app.swarm.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import app.swarm.core.ChatStore
import app.swarm.core.Conversation
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.ModelRef
import app.swarm.core.Provider
import app.swarm.core.Role
import app.swarm.core.SecretStore
import app.swarm.core.Settings
import app.swarm.core.SwarmController
import app.swarm.ui.SwarmApp
import app.swarm.ui.SwarmTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Draws the real screens off screen, so a crash or a blank window fails the build. Pictures go in build/screens. */
class ScreensTest {
    @get:Rule val folder = TemporaryFolder()

    private val noKeys = object : SecretStore {
        override fun read(): String? = null
        override fun write(text: String) = Unit
    }

    private fun draw(name: String, width: Int, height: Int, dark: Boolean, open: String?) {
        val scope = CoroutineScope(Dispatchers.Default)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, scope)
        runBlocking { swarm.state.first { it.loaded } }
        swarm.open(open)
        val scene = ImageComposeScene(width * 2, height * 2, Density(2f)) { SwarmTheme(dark) { SwarmApp(swarm, DesktopPlatform()) } }
        try {
            lateinit var image: Image
            // A few frames, for scrolling to the end and loading to finish.
            repeat(12) { frame ->
                image = scene.render(frame * 100_000_000L)
                Thread.sleep(20)
            }
            val png = image.encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("build/screens").apply { mkdirs() }.resolve("$name.png").writeBytes(png)
            assertTrue("$name looks blank", png.size > 15_000)
        } finally {
            scene.close()
            scope.cancel()
        }
    }

    @Test fun `draws the first run`() {
        draw("first-run-wide", 1180, 800, dark = true, open = null)
        draw("first-run-phone", 400, 800, dark = false, open = null)
    }

    @Test fun `draws a chat`() {
        val store = ChatStore(folder.root)
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val model = ModelRef(provider.id, "qwen3:14b")
        store.saveSettings(Settings(listOf(provider), model, models = mapOf(provider.id to listOf(model.model))))
        val reply = """
            Sort them by **wattage per dollar**, then check the warranty:

            1. Panels first
            2. Then the inverter
               - Hybrid, if a battery is coming

            | Panel | Watts | Price |
            |---|---|---|
            | A | 440 | ${'$'}129 |
            | B | 475 | ${'$'}155 |

            ```kotlin
            val best = panels.maxBy { it.watts / it.price }
            ```

            > Prices change weekly. See [the comparison](https://example.com).
        """.trimIndent()
        val chat = Conversation(
            title = "Comparing solar panels", createdAt = 1, updatedAt = 1, model = model, leafId = "b2",
            messages = listOf(
                Message("a", null, Role.USER, "How should I compare these solar panels?", createdAt = 1),
                Message("b1", "a", Role.ASSISTANT, "Old", model = model, createdAt = 2),
                Message("b2", "a", Role.ASSISTANT, reply, "Think about cost.", model = model, createdAt = 3, state = MessageState.STOPPED, notice = "Stopped."),
            ),
        )
        store.saveChat(chat)
        draw("chat-wide-dark", 1180, 900, dark = true, open = chat.id)
        draw("chat-wide-light", 1180, 900, dark = false, open = chat.id)
        draw("chat-phone", 400, 860, dark = true, open = chat.id)
        // A crash showed up here once in two runs, so look harder.
        val failures = (1..60).mapNotNull { n ->
            runCatching { draw("again", if (n % 2 == 0) 1180 else 400, 900, dark = true, open = chat.id) }.exceptionOrNull()
        }
        failures.firstOrNull()?.let { throw AssertionError("${failures.size} of 60 draws failed", it) }
    }
}
