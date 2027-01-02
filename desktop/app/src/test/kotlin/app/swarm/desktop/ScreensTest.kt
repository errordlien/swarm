package app.swarm.desktop

import app.swarm.core.AppCommand
import app.swarm.core.BuildSetup
import app.swarm.core.RunBy
import app.swarm.core.TermRun
import app.swarm.ui.BuildSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.swarm.core.Attachment
import app.swarm.core.AttachmentKind
import app.swarm.core.BrowserFrame
import app.swarm.core.BrowserPlace
import app.swarm.core.BrowserViewState
import app.swarm.core.CallState
import app.swarm.core.ChatStore
import app.swarm.core.CheckEmoji
import app.swarm.core.CheckResult
import app.swarm.core.Conversation
import app.swarm.core.Device
import app.swarm.core.DeviceCard
import app.swarm.core.DeviceCheck
import app.swarm.core.Draft
import app.swarm.core.EditKind
import app.swarm.core.EditState
import app.swarm.core.FieldKind
import app.swarm.core.FileEdit
import app.swarm.core.FolderKind
import app.swarm.core.FolderPlaces
import app.swarm.core.Form
import app.swarm.core.FormField
import app.swarm.core.FormOption
import app.swarm.core.Guide
import app.swarm.core.HeldFolder
import app.swarm.core.HiveCopy
import app.swarm.core.LocalFiles
import app.swarm.core.MAIN_CHANNEL
import app.swarm.core.Mail
import app.swarm.core.LineNote
import app.swarm.core.Message
import app.swarm.core.MessageState
import app.swarm.core.ModelRef
import app.swarm.core.Note
import app.swarm.core.Offer
import app.swarm.core.PcBrowser
import app.swarm.core.Permission
import app.swarm.core.Plan
import app.swarm.core.Project
import app.swarm.core.WorkPlace
import app.swarm.core.PanelAsk
import app.swarm.core.PanelAnswer
import app.swarm.core.FolderEntry
import app.swarm.core.ChangedFile
import app.swarm.core.PullState
import app.swarm.core.PullCheck
import app.swarm.core.Pull
import app.swarm.core.ProjectFolder
import app.swarm.core.Provider
import app.swarm.core.Repeat
import app.swarm.core.Role
import app.swarm.core.Screen
import app.swarm.core.SecretStore
import app.swarm.core.ServerTool
import app.swarm.core.Settings
import app.swarm.core.Skill
import app.swarm.core.StandingRule
import app.swarm.core.Step
import app.swarm.core.SwarmController
import app.swarm.core.SwarmState
import app.swarm.core.Todo
import app.swarm.core.ToolCall
import app.swarm.core.ToolRules
import app.swarm.core.ToolServer
import app.swarm.core.UpdateState
import app.swarm.core.Updater
import app.swarm.core.Watch
import app.swarm.core.WatchRun
import app.swarm.core.WatchedTab
import app.swarm.core.artifacts
import app.swarm.core.builtInSkills
import app.swarm.core.coordinatorId
import app.swarm.core.document
import app.swarm.ui.ActivityScreen
import app.swarm.ui.ArtifactPanel
import app.swarm.ui.BrowserPage
import app.swarm.ui.ChannelDialog
import app.swarm.ui.ChannelList
import app.swarm.ui.CloudFolderDialog
import app.swarm.ui.CodePanel
import app.swarm.ui.DOCS
import app.swarm.ui.DeviceCheckDialog
import app.swarm.ui.DocEditor
import app.swarm.ui.DocPopup
import app.swarm.ui.CodeDesk
import app.swarm.ui.CodePart
import app.swarm.ui.OpenFile
import app.swarm.ui.Edits
import app.swarm.ui.GuideEditor
import app.swarm.ui.HoneyButton
import app.swarm.ui.IconPicker
import app.swarm.ui.ImageModelDialog
import app.swarm.ui.ImportDialog
import app.swarm.ui.MemoriesPage
import app.swarm.ui.MemorySection
import app.swarm.ui.ModelPicker
import app.swarm.ui.NetworkFolderDialog
import app.swarm.ui.NewProject
import app.swarm.ui.NoteDialog
import app.swarm.ui.OpenArtifact
import app.swarm.ui.Platform
import app.swarm.ui.ProgramDialog
import app.swarm.ui.ProjectList
import app.swarm.ui.ProjectScreen
import app.swarm.ui.RepositoryDialog
import app.swarm.ui.SearchBox
import app.swarm.ui.ServerDialog
import app.swarm.ui.ServerPicker
import app.swarm.ui.SettingsPage
import app.swarm.ui.SettingsScreen
import app.swarm.ui.SkillEditor
import app.swarm.ui.SkillPicker
import app.swarm.ui.SwarmApp
import app.swarm.ui.SwarmMark
import app.swarm.ui.SwarmTheme
import app.swarm.ui.ToolPermissions
import app.swarm.ui.ToolView
import app.swarm.ui.Uploaded
import app.swarm.ui.UploadedText
import app.swarm.ui.Waking
import app.swarm.ui.WatchDialog
import app.swarm.ui.WatchList
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Draws the real screens off screen, so a crash or a blank window fails the build. Pictures go in build/screens. */
class ScreensTest {
    @get:Rule val folder = TemporaryFolder()

    private var swarm: SwarmController? = null
    private val noKeys = object : SecretStore {
        override fun read(): String? = null
        override fun write(text: String) = Unit
    }

    private fun draw(name: String, width: Int, height: Int, dark: Boolean, open: String?, settings: Boolean = false, page: SettingsPage? = null, signedIn: Boolean = true, before: (SwarmController) -> Unit = {}, on: DesktopPlatform = DesktopPlatform(), text: Float = 1f, content: (@Composable () -> Unit)? = null) {
        val scope = CoroutineScope(Dispatchers.Default)
        // With content of its own, a test may have a controller that saves there too.
        if (signedIn && content == null) ChatStore(folder.root).run { loadSettings().let { if (it.hive == null) saveSettings(it.copy(hive = HiveCopy("@ada:example.org", sealed = true))) } }
        val swarm = SwarmController(ChatStore(folder.root), noKeys, scope, pcBrowser = PcBrowser(File(folder.root, "browser"), File("msedge.exe")), browses = true)
        runBlocking { swarm.state.first { it.loaded } }
        swarm.open(open)
        before(swarm)
        // Everything on screen runs on one thread, as in the app. Left to itself the scene lets
        // updates arrive on background threads, and Compose sometimes catches it and throws.
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ui ->
            runBlocking(ui) {
                val scene = ImageComposeScene(width * 2, height * 2, Density(2f, text), ui) { 
                    SwarmTheme(dark, desktopFonts) {
                        if (content != null) Surface { content() } else if (settings) Surface { SettingsScreen(swarm.state.collectAsState().value, swarm, on, page, {}) {} } else SwarmApp(swarm, on)
                    }
                }
                try {
                    lateinit var image: Image
                    // A few frames, for scrolling to the end and loading to finish.
                    repeat(12) { frame ->
                        image = scene.render(frame * 100_000_000L)
                        delay(20)
                    }
                    val png = image.encodeToData(EncodedImageFormat.PNG)!!.bytes
                    File("build/screens").apply { mkdirs() }.resolve("$name.png").writeBytes(png)
                    assertTrue("$name looks blank", png.size > 15_000)
                } finally {
                    scene.close()
                    scope.cancel()
                }
            }
        }
    }

    @Test fun `draws signing in first`() {
        draw("sign-in-wide", 1180, 800, dark = false, open = null, signedIn = false)
        draw("sign-in-phone", 412, 860, dark = true, open = null, signedIn = false)
        val state = SwarmState(loaded = true, settings = Settings(hive = HiveCopy("@ada:example.org")), trust = app.swarm.core.DeviceTrustStatus(available = true))
        var asked: SwarmController? = null
        draw("verify-phone", 412, 860, dark = false, open = null, before = { asked = it }) { app.swarm.ui.Verify(state, asked!!) {} }
    }

    @Test fun `draws an update`() {
        val from = File(folder.root, "release").apply { mkdirs() }
        val key = File(folder.root, "swarm.p12")
        fun java(vararg words: String, env: Pair<String, String>? = null) {
            val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/${words[0]}").path, *words.drop(1).toTypedArray()).apply { env?.let { environment()[it.first] = it.second } }.redirectErrorStream(true).start()
            val said = process.inputStream.readBytes().decodeToString()
            assertTrue(said, process.waitFor() == 0)
        }
        java("keytool", "-genkeypair", "-keystore", key.path, "-storetype", "PKCS12", "-storepass", "swarm-release", "-alias", "swarm", "-keyalg", "RSA", "-dname", "CN=Test")
        val installer = File(from, "swarm.apk").apply { writeText("An installer") }
        java("java", File("../../.github/scripts/SignUpdate.java").path, installer.path, "0.0.1-nightly.1031", "1031", env = "SWARM_SIGNING_KEY" to Base64.getEncoder().encodeToString(key.readBytes()))
        val certificate = KeyStore.getInstance(key, "swarm-release".toCharArray()).getCertificate("swarm").encoded
        val signer = MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> ex.use { val bytes = File(from, ex.requestURI.path.substringAfterLast('/')).readBytes(); ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.write(bytes) } }
            start()
        }
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            fun updater(eager: Boolean) = Updater("0.0.1-nightly.1030", 1030, "swarm.apk", File(folder.root, "updates-$eager"), scope, eager, from = "http://127.0.0.1:${server.address.port}", signer = signer) { _, _ -> false }.also { runBlocking { it.look() } }
            val ready = DesktopPlatform(updater(eager = true))
            val available = DesktopPlatform(updater(eager = false))
            assertTrue(ready.updates!!.state.value is UpdateState.Ready && available.updates!!.state.value is UpdateState.Available)
            draw("update-banner-wide", 1180, 800, dark = true, open = null, on = ready)
            draw("update-banner-phone", 400, 800, dark = false, open = null, on = available)
            draw("update-ready", 1180, 900, dark = true, open = null, settings = true, page = SettingsPage.UPDATES, on = ready)
            draw("update-available-phone", 400, 860, dark = false, open = null, settings = true, page = SettingsPage.UPDATES, on = available)
        } finally {
            server.stop(0)
            scope.cancel()
        }
    }

    @Test fun `draws the AI's browser`() {
        fun call(name: String, args: String, state: CallState, result: String? = null, asking: Boolean = false, about: String? = null, why: String? = null, always: String? = null, once: Boolean = false) =
            ToolCall("c", name, mapOf("browser_open" to "Open in the browser", "browser_type" to "Type", "browser_hand_over" to "Over to you in the browser", "browser_click" to "Click").getValue(name), args, state = state, asking = asking, about = about, why = why, always = always, once = once, result = result, browser = BrowserPlace.HONEYCOMB)
        val opened = call("browser_open", """{"url":"https://www.translink.com.au/plan-your-journey"}""", CallState.DONE, "Page: Plan your journey")
        fun chat(id: String, last: ToolCall) = Conversation(
            id, "Plan a trip", 1, 1, messages = listOf(
                Message("$id-1", null, Role.USER, "Find me a train from Roma Street to the airport tomorrow at 9", createdAt = 1),
                Message("$id-2", "$id-1", Role.ASSISTANT, "", createdAt = 2, state = MessageState.STREAMING, steps = listOf(Step("I'll open the journey planner.", calls = listOf(opened)), Step(calls = listOf(last)))),
            ),
        )
        val typing = chat("typing", call("browser_type", """{"ref":"5","text":"Roma Street station"}""", CallState.WAITING, asking = true, about = "Into \"From\" on www.translink.com.au", always = "Allow on www.translink.com.au in this chat"))
        val over = chat("over", call("browser_hand_over", """{"reason":"Sign in to your go card account, then press I'm done."}""", CallState.WAITING, asking = true, why = "Sign in to your go card account, then press I'm done.", once = true))
        // A page the way the browser sends it, which is as a picture.
        val page = java.awt.image.BufferedImage(1200, 800, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                color = java.awt.Color.WHITE; fillRect(0, 0, 1200, 800); color = java.awt.Color(0x1F4E79); fillRect(0, 0, 1200, 90); color = java.awt.Color.WHITE; font = font.deriveFont(36f); drawString("Journey planner", 40, 58)
                color = java.awt.Color.DARK_GRAY; listOf("From", "To", "When").forEachIndexed { i, word -> drawString(word, 40, 170 + i * 120); drawRect(40, 185 + i * 120, 700, 50) }
                dispose()
            }
        }.let { image -> java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "jpg", it) }.toByteArray() }
        val seen = BrowserViewState(listOf(WatchedTab("a", "Plan your journey", "https://www.translink.com.au/plan-your-journey"), WatchedTab("b", "go card", "https://gocard.translink.com.au/")), "a", BrowserFrame(page, 1200.0, 800.0))
        fun window(name: String, width: Int, height: Int, dark: Boolean, reply: Message?, held: Boolean) = draw(name, width, height, dark, null) { BrowserPage(BrowserPlace.HONEYCOMB, seen, null, reply, held, SwarmState(), DesktopPlatform(), {}, {}, { _, _, _ -> }, {}) }
        window("browser-stepped-in-phone", 400, 860, false, typing.messages.last(), true)
        window("browser-hand-over-phone", 400, 860, true, over.messages.last(), false)
        window("browser-watching", 1180, 800, true, typing.messages.last(), false)
        fun asks(name: String, chat: Conversation, dark: Boolean) = draw(name, 400, 860, dark, null) { ToolView(chat.messages.last().steps.last().calls.single(), DesktopPlatform(), {}) { _, _ -> } }
        asks("browser-typing", typing, false)
        asks("browser-over-to-you", over, true)
        draw("browser-settings", 1180, 1500, dark = false, open = null, settings = true, page = SettingsPage.TOOLS)
    }

    @Test fun `draws the first run`() {
        draw("first-run-wide", 1180, 800, dark = true, open = null)
        draw("first-run-phone", 400, 800, dark = false, open = null)
    }

    @Test fun `draws a chat`() {
        val store = ChatStore(folder.root)
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val model = ModelRef(provider.id, "qwen3:14b")
        val pc = Device("0".repeat(64), "Home PC", "", listOf(Offer("x", "Ollama", listOf("qwen3:14b"))), listOf("/srv/app"))
        store.saveSettings(Settings(listOf(provider), model, devices = listOf(pc), sharedFolders = listOf("C:\\work"), models = mapOf(provider.id to listOf(model.model)), projects = listOf(Project(id = "home", name = "Home energy"))))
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
            title = "Comparing solar panels", createdAt = 1, updatedAt = 1, model = model, leafId = "b2", projectId = "home",
            messages = listOf(
                Message("a", null, Role.USER, "How should I compare these solar panels?", createdAt = 1),
                Message("b1", "a", Role.ASSISTANT, "Old", model = model, createdAt = 2),
                Message("b2", "a", Role.ASSISTANT, reply, "Think about cost.", model = model, createdAt = 3, state = MessageState.STOPPED, notice = "Stopped."),
            ),
        )
        store.saveChat(chat)
        val steps = listOf(
            Step("I'll look first.", calls = listOf(ToolCall("1", "read_file", "Read a file", """{"path":"notes.md"}""", CallState.DONE, result = "Milk"))),
            Step(calls = listOf(ToolCall("2", "run_command", "Run a command", """{"command":"ssh nas uptime"}""", CallState.WAITING, asking = true))),
        )
        val working = chat.copy(id = "work", folder = "C:\\Users\\me\\project", messages = listOf(chat.messages[0], chat.messages[2].copy(text = "", steps = steps)))
        store.saveChat(working)
        draw("chat-wide-dark", 1180, 900, dark = true, open = chat.id)
        draw("chat-wide-light", 1180, 900, dark = false, open = chat.id)
        store.saveChat(chat.copy(id = "far", folder = "/srv/app", model = ModelRef("x", "qwen3:14b", pc.id)))
        draw("far-phone", 400, 860, dark = true, open = "far")
        // Told to run on a device that's gone.
        store.saveChat(chat.copy(id = "tied", runsOn = "2".repeat(64), runsOnAt = 1))
        draw("tied-phone", 400, 860, dark = false, open = "tied")
        draw("tied-wide", 1180, 900, dark = true, open = "tied")
        SettingsPage.entries.forEach { draw("settings-${it.name.lowercase()}-wide", 1180, 900, dark = it.ordinal % 2 == 0, open = null, settings = true, page = it) }
        draw("settings-phone", 400, 860, dark = true, open = null, settings = true)
        draw("settings-tools-phone", 400, 860, dark = false, open = null, settings = true, page = SettingsPage.TOOLS)
        draw("tools-wide", 1180, 900, dark = true, open = "work")
        draw("tools-phone", 400, 860, dark = false, open = "work")
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        val state = runBlocking { swarm.state.first { it.loaded } }
        draw("pick-model-wide", 1000, 700, dark = true, open = null) { Box(Modifier.fillMaxSize()) { ModelPicker(state, swarm, model, {}, null, {}) {} } }
        val lumo = Provider("lumo", "Lumo", "https://lumo.example/v1")
        val pixel = Device("1".repeat(64), "Pixel 10 Pro XL", "", listOf(Offer("lumo", "Lumo", listOf("apertus-15", "lumo-lite", "lumo-max"))))
        val both = state.copy(settings = state.settings.copy(providers = listOf(lumo), models = mapOf("lumo" to pixel.offers[0].models), devices = listOf(pixel, pc)), reached = mapOf(pixel.id to false))
        draw("pick-shared-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { ModelPicker(both, swarm, ModelRef("lumo", "lumo-lite"), {}, null, {}) {} } }
        draw("pick-elsewhere-wide", 1000, 700, dark = false, open = null) { Box(Modifier.fillMaxSize()) { ModelPicker(both, swarm, ModelRef("lumo", "lumo-lite"), {}, pc.id, {}) {} } }
        draw("pick-model-phone", 400, 860, dark = false, open = null) { Box(Modifier.fillMaxSize()) { ModelPicker(state, swarm, model, {}) {} } }
        draw("add-tools-wide", 1000, 700, dark = false, open = null) { Box(Modifier.fillMaxSize()) { ServerPicker(state, swarm, DesktopPlatform()) {} } }
        draw("add-tools-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { ServerPicker(state, swarm, DesktopPlatform()) {} } }
        draw("add-server-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { ServerDialog(null, null, state, swarm, DesktopPlatform()) {} } }
        draw("chat-phone", 400, 860, dark = true, open = chat.id)
    }

    /** Phones are often set to much larger text than the usual, and nothing may be squeezed off the screen by it. */
    @Test fun `draws with large text`() {
        val store = ChatStore(folder.root)
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val model = ModelRef(provider.id, "qwen3-coder:30b-instruct-q4_K_M")
        store.saveSettings(Settings(listOf(provider), model, models = mapOf(provider.id to listOf(model.model)), projects = listOf(MAIN_CHANNEL, Project("channel-home", "Home energy and repairs", "Keep the house running.", icon = "home", color = "teal"))))
        store.saveChat(Conversation("c", "Why the garage door sensor drops off Zigbee", 1, 1, listOf(
            Message("a", null, Role.USER, "Why does the garage door sensor keep dropping off?", createdAt = 1),
            Message("b", "a", Role.ASSISTANT, "Its battery is probably low, or it's too far from a router.", model = model, createdAt = 2),
        ), "b", model))
        val scope = CoroutineScope(Dispatchers.Default)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, scope)
        val state = runBlocking { swarm.state.first { it.loaded } }
        draw("large-chat", 360, 760, dark = false, open = "c", text = 1.8f)
        draw("large-new-chat", 360, 760, dark = true, open = null, text = 1.8f)
        draw("large-settings", 360, 760, dark = false, open = null, settings = true, text = 1.8f)
        SettingsPage.entries.forEach { draw("large-settings-${it.name.lowercase()}", 360, 760, dark = false, open = null, settings = true, page = it, text = 1.8f) }
        draw("large-pick-model", 360, 760, dark = false, open = null, text = 1.8f) { Box(Modifier.fillMaxSize()) { ModelPicker(state, swarm, model, {}) {} } }
        draw("large-channels", 360, 760, dark = true, open = null, text = 1.8f) { ChannelList(state, swarm, {}) {} }
        draw("large-activity", 360, 760, dark = false, open = null, text = 1.8f) { ActivityScreen(state, swarm, DesktopPlatform(), {}) {} }
        scope.cancel()
    }

    @Test fun `draws parts that need something going on`() {
        draw("working", 400, 400, dark = true, open = null) {
            Column {
                SwarmMark(160.dp, busy = true)
                HoneyButton(Icons.Outlined.ArrowUpward, "Send") {}
                SearchBox("solar", {}, "Search chats", Icons.Outlined.Search)
            }
        }
    }

    @Test fun `draws a new chat`() {
        val store = ChatStore(folder.root)
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val model = ModelRef(provider.id, "qwen3-coder:30b-instruct-q4_K_M")
        val projects = listOf(Project(id = "home", name = "Home energy", icon = "home", color = "teal"), Project(id = "garden", name = "Garden", icon = "🌱", color = "green"))
        store.saveSettings(Settings(listOf(provider), model, models = mapOf(provider.id to listOf(model.model)), projects = projects))
        val day = 86_400_000L
        listOf("Backing up the NAS" to 0L, "Dinner for eight on Saturday" to 0L, "Rewriting the cover letter" to day, "Why the garage door sensor drops off Zigbee" to 4 * day, "Queensland stamp duty" to 12 * day, "Python for reading meter data" to 90 * day).forEachIndexed { i, (title, ago) ->
            val at = System.currentTimeMillis() - ago - i
            store.saveChat(Conversation("c$i", title, at, at, listOf(Message("a", null, Role.USER, title, createdAt = at)), "a", model))
        }
        draw("new-chat-wide-dark", 1180, 800, dark = true, open = null)
        draw("new-chat-wide-light", 1180, 800, dark = false, open = null)
        draw("new-chat-phone", 400, 860, dark = true, open = null)
        draw("new-chat-in-project", 1180, 800, dark = false, open = null, before = { it.openProject("home") })
        draw("new-chat-separate-phone", 400, 860, dark = false, open = null, before = { it.goSolo(true) })
        store.saveChat(Conversation("fixed", "Dinner for eight", 1, 1, listOf(
            Message("a", null, Role.USER, "Plan a dinner for eight", createdAt = 1),
            Message("b", "a", Role.ASSISTANT, "Start with a **beef brisket**, which", model = model, createdAt = 2, state = MessageState.STOPPED, notice = "Stopped."),
            Message("c-tweak", "b", Role.USER, "Two of them are vegetarian", createdAt = 3),
            Message("d", "c-tweak", Role.ASSISTANT, "Then make the **mushroom lasagne** the main, with the brisket beside it.", model = model, createdAt = 4),
        ), "d", model))
        draw("corrected-phone", 400, 860, dark = true, open = "fixed")
    }

    @Test fun `draws a project's folders`() {
        val pc = Device("0".repeat(64), "Home PC", "")
        val here = ProjectFolder("h", "Plans", FolderKind.DEVICE, "C:\\Users\\me\\Plans", on = mapOf("me" to "Laptop"))
        val project = Project("p", "Garden", "Keep it short.", folders = listOf(here, ProjectFolder("f", "Receipts", FolderKind.SMB, "smb://tower/receipts", readOnly = true, on = mapOf(pc.id to pc.name))))
        val settings = Settings(devices = listOf(pc), projects = listOf(project), held = mapOf("h" to HeldFolder(FolderKind.DEVICE, "x")))
        ChatStore(folder.root).saveSettings(settings)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default), places = FolderPlaces({ LocalFiles(File(it)) }, network = true))
        val state = SwarmState(loaded = true, settings = settings, reached = mapOf(pc.id to false))
        draw("project-files-phone", 400, 900, dark = true, open = null) { ProjectScreen(project, state, swarm, DesktopPlatform(), mutableMapOf(), 1, {}, {}) {} }
        draw("project-files-wide", 1000, 860, dark = false, open = null) { ProjectScreen(project, state, swarm, DesktopPlatform(), mutableMapOf(), 1, {}, {}) {} }
        draw("network-folder-phone", 400, 900, dark = false, open = null) { Box(Modifier.fillMaxSize()) { NetworkFolderDialog(FolderKind.SFTP, null, swarm, {}) {} } }
        draw("cloud-folder-phone", 400, 900, dark = false, open = null) { Box(Modifier.fillMaxSize()) { CloudFolderDialog(FolderKind.GOOGLE_DRIVE, null, swarm, DesktopPlatform(), {}) {} } }
    }

    @Test fun `draws channels and what runs in them`() {
        val store = ChatStore(folder.root)
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val model = ModelRef(provider.id, "qwen3:14b")
        val now = System.currentTimeMillis()
        val start = "2026-01-01T07:00"
        fun watch(id: String, title: String, plan: Plan, run: WatchRun?, paused: Boolean = false) = Watch(id, title, "Look at it.", plan, "Australia/Brisbane", "me", paused = paused, at = now, last = run)
        val brief = watch("w1", "Morning brief", Plan(start, Repeat.DAILY), WatchRun(now - 7_200_000, WatchRun.Outcome.DONE, endedAt = now))
        val price = watch("w2", "Headphones under \$450", Plan(start, Repeat.MINUTES, 60), WatchRun(now - 600_000, WatchRun.Outcome.NOTHING, endedAt = now))
        val bins = watch("w3", "Bin night", Plan(start, Repeat.WEEKLY, days = setOf(java.time.DayOfWeek.TUESDAY)), WatchRun(now - 90_000_000, WatchRun.Outcome.FAILED, "The model didn't answer.", endedAt = now), paused = true)
        val home = Project("channel-home", "Home", "Keep the house running: bills, bins, repairs and shopping.", icon = "home", color = "teal", watches = listOf(price, bins, brief))
        val quiet = Project("channel-0a0b0c0d", "Work", icon = "work", color = "blue")
        val thread = Conversation("thread-abcdefabcdef", "Compare three plumbers", now, now, listOf(Message("a", null, Role.USER, "Compare them.", createdAt = now), Message("b", "a", Role.ASSISTANT, "Done.", model = model, createdAt = now)), "b", model, projectId = home.id)
        store.saveSettings(Settings(listOf(provider), model, models = mapOf(provider.id to listOf(model.model)), projects = listOf(MAIN_CHANNEL, home, quiet, Project("garden", "Garden", icon = "🌱", color = "green")), watchSpent = 182_400, watchSpentOn = java.time.LocalDate.now().toString()))
        store.saveChat(thread)
        val report = "Morning brief\n**Needs you today**\n\n- The plumber wants a yes by 2 pm\n- Rates notice is due Friday, \$612.40\n\nNothing else came in overnight."
        store.saveChat(Conversation(
            home.coordinatorId, "Home", now, now, projectId = home.id, model = model, leafId = "d",
            messages = listOf(
                Message("a", null, Role.USER, "Tell me each morning what needs me.", createdAt = now - 90_000_000),
                Message("b", "a", Role.ASSISTANT, "I'll do that every day at 7 am.", model = model, createdAt = now - 89_000_000),
                Message("c-watch-team", "b", Role.USER, report, createdAt = now - 7_200_000),
                Message("d", "c-watch-team", Role.USER, "Tell the plumber yes", createdAt = now - 60_000),
            ),
        ))
        val asks = """{"name":"Car","purpose":"Selling the Mazda: ads, buyers and paperwork.","emoji":"🚗","notes":"Asking 9,000 dollars. Roadworthy is booked for Tuesday.","why":"This will take a few weeks, with buyers to keep track of."}"""
        store.saveChat(Conversation(
            MAIN_CHANNEL.coordinatorId, "Main", now, now, projectId = MAIN_CHANNEL.id, model = model, leafId = "d",
            messages = listOf(
                Message("a", null, Role.USER, "Does anything clash with the plumber on Tuesday?", createdAt = now - 90_000),
                Message("b", "a", Role.ASSISTANT, "Yes. In **Work**, the rollout meeting is Tuesday at 2 pm, and in **Home** the plumber comes between 1 and 3 pm.", steps = listOf(Step("", "", listOf(
                    ToolCall("1", "search_channels", "Search the channels", """{"words":"tuesday"}""", CallState.DONE, result = "## Home (channel-home)\n[4] x\n\n## Work (channel-0a0b0c0d)\n[2] y"),
                ))), model = model, createdAt = now - 80_000),
                Message("c", "b", Role.USER, "I also need to sell the car. The roadworthy is that day too.", createdAt = now - 70_000),
                Message("d", "c", Role.ASSISTANT, "Then Tuesday is full. I'd move the roadworthy to Wednesday.", steps = listOf(Step("", "", listOf(
                    ToolCall("1", "suggest_channel", "Suggest a channel", asks, CallState.DONE, result = "The card is on screen, for channel-0123abcd."),
                    ToolCall("2", "create_channel", "Create a channel", """{"name":"Work","purpose":"The rollout"}""", CallState.DONE, result = "Made Work, as channel-0a0b0c0d."),
                ))), model = model, createdAt = now - 60_000),
            ),
        ))
        draw("channel-main-wide", 1180, 1000, dark = false, open = MAIN_CHANNEL.coordinatorId)
        draw("channel-main-phone", 400, 1100, dark = true, open = MAIN_CHANNEL.coordinatorId)
        val open = home.coordinatorId
        draw("channel-wide", 1180, 860, dark = true, open = open)
        draw("channel-phone", 400, 860, dark = false, open = open)
        draw("channel-new-wide", 1180, 860, dark = false, open = null, before = { it.openChannel(quiet.id) })
        draw("channel-new-phone", 400, 860, dark = true, open = null, before = { it.openChannel(quiet.id) })
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default), runsWatches = true)
        val state = runBlocking { swarm.state.first { it.loaded } }
        draw("activity-wide", 900, 1000, dark = true, open = null) { ActivityScreen(state, swarm, DesktopPlatform(), null) {} }
        draw("activity-phone", 400, 1000, dark = false, open = null) { ActivityScreen(state, swarm, DesktopPlatform(), {}) {} }
        val phone = object : Platform by DesktopPlatform() {
            override val isDesktop = false
            override val waking = object : Waking {
                override val status = MutableStateFlow("Your server wakes this phone through Google, which only learns that there's something.")
                override val canGoogle = true
                override fun useGoogle() = Unit
                override fun pickOther() = Unit
                override suspend fun attempt(): String? = null
            }
        }
        val linked = state.copy(homeId = "h", settings = state.settings.copy(resting = true, homes = mapOf("h" to true), devices = listOf(Device("h", "My server", "", chats = true, home = true, tells = true))))
        draw("activity-woken-phone", 400, 1000, dark = true, open = null) { ActivityScreen(linked, swarm, phone, {}) {} }
        draw("channels-phone", 400, 860, dark = true, open = null) { ChannelList(state, swarm, {}) {} }
        draw("channel-edit-phone", 400, 860, dark = false, open = null) { Box(Modifier.fillMaxSize()) { ChannelDialog(home, state, swarm, {}) {} } }
        draw("watch-edit-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { WatchDialog(home, bins, false, state, swarm, DesktopPlatform()) {} } }
        draw("watch-edit-wide", 1000, 860, dark = false, open = null) { Box(Modifier.fillMaxSize()) { WatchDialog(home, price, true, state, swarm, DesktopPlatform()) {} } }
        draw("watch-list-wide", 1000, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { WatchList(home, state, swarm, DesktopPlatform()) {} } }
    }

    @Test fun `draws projects`() {
        val garden = Project(id = "garden", name = "Garden", icon = "🌱", color = "green", group = "Personal", goal = "Vegetables all year, with little work", repos = "someone/garden-pump")
        val projects = listOf(
            garden, Project(id = "ideas", name = "Ideas", icon = "idea"), Project(id = "energy", name = "Home energy", icon = "home", color = "teal", group = "Personal"),
            Project(id = "rollout", name = "Windows rollout", icon = "server", color = "blue", group = "Work"), Project(id = "hiring", name = "Hiring", icon = "people", color = "purple", group = "Work"),
            Project(id = "old", name = "Old", group = "Archive"),
        )
        ChatStore(folder.root).saveSettings(Settings(projects = projects, foldedGroups = setOf("archive")))
        draw("projects-dark", 1000, 760, dark = true, open = null)
        draw("projects-light", 1000, 760, dark = false, open = null)
        val scope = CoroutineScope(Dispatchers.Default)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, scope)
        runBlocking { swarm.state.first { it.loaded } }
        val state = swarm.state.value
        draw("project-new-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { NewProject(state, swarm, {}) {} } }
        draw("project-new-wide", 1000, 760, dark = false, open = null) { Box(Modifier.fillMaxSize()) { NewProject(state, swarm, {}) {} } }
        draw("project-list-wide", 1000, 760, dark = true, open = null) { ProjectList(state, swarm, null) {} }
        draw("project-list-phone", 400, 860, dark = false, open = null) { ProjectList(state, swarm, {}) {} }
        draw("project-settings-phone", 400, 1900, dark = true, open = null) { ProjectScreen(garden, state, swarm, DesktopPlatform(), mutableMapOf(), 2, {}, {}) {} }
        draw("project-settings-wide", 1000, 1200, dark = false, open = null) { ProjectScreen(garden, state, swarm, DesktopPlatform(), mutableMapOf(), 2, {}, {}) {} }
        draw("project-repos-phone", 400, 860, dark = false, open = null) { Box(Modifier.fillMaxSize()) { RepositoryDialog(garden, swarm) {} } }
        draw("project-icons", 400, 560, dark = false, open = null) { IconPicker(garden) {} }
        scope.cancel()
    }

    @Test fun `draws a coordinator and its threads`() {
        val store = ChatStore(folder.root)
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val model = ModelRef(provider.id, "qwen3:14b")
        val project = Project(id = "garden", name = "Garden", icon = "🌱", color = "green")
        val lead = project.coordinatorId
        fun started(n: Int, title: String) = ToolCall("$n", "start_thread", "Start a thread", """{"title":"$title","task":"Do it"}""", CallState.DONE, result = "Started as thread-00000000000$n.")
        fun reply(id: String, to: String, text: String, vararg steps: Step, state: MessageState = MessageState.DONE) = Message(id, to, Role.ASSISTANT, text, steps = steps.toList(), model = model, createdAt = 3, state = state, tokens = 5_400)
        store.saveSettings(Settings(listOf(provider), model, models = mapOf(provider.id to listOf(model.model)), projects = listOf(project), mail = listOf(Mail("x-team", "thread-000000000003", "Find a supplier.", 9)), threadsAtOnce = 0))
        store.saveChat(Conversation(lead, "Coordinator", 1, 9, listOf(
            Message("a", null, Role.USER, "Plan the new beds and find soil", createdAt = 1),
            reply("b", "a", "Three threads are on it. I'll tell you what they find.", Step(calls = listOf(started(1, "Measure the beds"), started(2, "Test the soil"), started(3, "Find a supplier")))),
            Message("c-team", "b", Role.USER, "Thread \"Measure the beds\" (thread-000000000001) finished\n\nThree beds, 3.2 by 1.1 metres each.", createdAt = 4),
            reply("d", "c-team", "The beds are measured: three, each **3.2 by 1.1 m**. You'll need about 3.2 cubic metres of soil."),
        ), "d", model, projectId = project.id))
        fun thread(n: Int, title: String, vararg messages: Message) = store.saveChat(Conversation("thread-00000000000$n", title, n.toLong(), 5, messages.toList(), messages.lastOrNull()?.id, model, projectId = project.id, remindAt = if (n == 3) System.currentTimeMillis() + 3 * 86_400_000L else 0))
        thread(1, "Measure the beds", Message("t1-team", null, Role.USER, "Work out the size of each bed from the photos, and report the measurements.", createdAt = 1), reply("t2", "t1-team", "Three beds, 3.2 by 1.1 metres each."))
        thread(2, "Test the soil", Message("s1-team", null, Role.USER, "Test it", createdAt = 1), reply("s2", "s1-team", "", state = MessageState.FAILED).copy(notice = "The provider didn't answer."))
        thread(3, "Find a supplier")
        draw("coordinator-wide", 1180, 900, dark = true, open = lead, before = { it.openProject(project.id); it.open(lead) })
        draw("coordinator-phone", 400, 860, dark = false, open = lead)
        // Another project and Main have threads of their own, each under it.
        store.saveSettings(store.loadSettings().let { it.copy(projects = it.projects + MAIN_CHANNEL + Project(id = "shed", name = "Shed", icon = "home", color = "teal")) })
        store.saveChat(Conversation("thread-00000000000a", "Price the timber", 1, 5, listOf(Message("p1", null, Role.USER, "Price it", createdAt = 1), reply("p2", "p1", "", state = MessageState.STOPPED)), "p2", model, projectId = "shed"))
        store.saveChat(Conversation("thread-00000000000b", "Compare three plumbers", 1, 5, listOf(Message("q1", null, Role.USER, "Compare", createdAt = 1), reply("q2", "q1", "", state = MessageState.STOPPED)), "q2", model, projectId = MAIN_CHANNEL.id))
        // One thread in each stage, with the archive opened.
        draw("thread-stages-wide", 1180, 900, dark = false, open = "thread-000000000002", before = { it.foldGroup(" archive garden", true) })
        draw("new-session-in-project", 1180, 800, dark = true, open = null, before = { it.openProject(project.id) })
        draw("thread-phone", 400, 860, dark = true, open = "thread-000000000001")
        for (dark in listOf(true, false)) for (wide in listOf(true, false)) draw("project-page-${if (wide) "wide" else "phone"}-${if (dark) "dark" else "light"}", if (wide) 1000 else 400, 900, dark, open = null) {
            val swarm = remember { SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default)) }
            val state = swarm.state.collectAsState().value
            state.project(project.id)?.let { ProjectScreen(it, state, swarm, DesktopPlatform(), mutableMapOf(), 0, {}, {}) {} }
        }
        draw("meet-coordinator", 400, 860, dark = true, open = null, before = { it.deleteProject(project.id); it.saveProject(Project(id = "new", name = "Shed")); it.openCoordinator("new") })
    }

    @Test fun `draws what the AI puts in front of the person`() {
        val provider = Provider("p", "Home PC", "http://localhost:11434/v1")
        val model = ModelRef("p", "qwen3:30b")
        val now = System.currentTimeMillis()
        val day = java.time.LocalDate.now()
        fun todo(id: String, text: String, state: Todo.State, due: String = "", notes: String = "") = Todo(id, text, notes, state, due, madeAt = now, at = now)
        val mail = ToolServer("mail", "Gmail", "https://example.com/mcp", tools = listOf(ServerTool("search_threads", "Search mail", reads = true), ServerTool("reply", "Reply to a mail")))
        val letter = Draft("0123456789ab", "mail", "reply", """{"to":"sam@example.com","body":"Hi Sam,\n\nFriday at 10 works. I'll bring the keys.\n\nThanks"}""", "Reply to Sam about Friday", "Sam asked on Tuesday and is waiting.", madeAt = now, at = now)
        val rule = StandingRule("ba9876543210", "Archive newsletters without asking", mapOf("mail/archive" to "Archive a mail"), most = 20, at = now)
        val shed = Project(
            "shed", "Garden shed", "Keep it under 3,000 dollars.", icon = "🛠️", color = "green",
            todos = listOf(todo("t1", "Order the slab", Todo.State.OPEN, "${day.minusDays(1)}", "Ask for delivery to the back"), todo("t2", "Ring the council about the setback", Todo.State.OPEN, "$day"), todo("t3", "Paint it", Todo.State.LATER), todo("t4", "Check the fence line first", Todo.State.SUGGESTED)),
            drafts = listOf(letter), rules = listOf(rule),
        )
        fun chat(id: String, title: String, reply: Message, seen: Long = 0) = Conversation(id, title, now, now, listOf(Message("a$id", null, Role.USER, "Go", createdAt = now - 9), reply.copy(id = "b$id", parentId = "a$id", createdAt = now - 5)), "b$id", model, projectId = shed.id, seenAt = seen)
        val asks = Step("", "", listOf(ToolCall("1", "ask_person", "A question for you", """{"question":"Which roof do you want?","choices":"Colorbond, like the house\nPolycarbonate, lets light in\nWhatever's cheapest"}""", CallState.DONE, result = "x")))
        val store = ChatStore(folder.root)
        store.saveSettings(Settings(listOf(provider), model, models = mapOf(provider.id to listOf(model.model)), servers = listOf(mail), projects = listOf(MAIN_CHANNEL, shed)))
        store.saveChat(chat("thread-aaaaaaaaaaaa", "Pick a roof", Message("", null, Role.ASSISTANT, "Which roof do you want?", steps = listOf(asks), model = model, createdAt = 0)))
        store.saveChat(chat("thread-bbbbbbbbbbbb", "Compare three kits", Message("", null, Role.ASSISTANT, "The Stratco one wins on price and warranty.", model = model, createdAt = 0)))
        val said = listOf(
            ToolCall("1", "suggest_threads", "Suggest threads", """{"threads":"Get three quotes for the slab | Ask concreters in Brisbane for a 3 by 4 metre slab\nCheck the council rules | Setbacks and height for a shed without approval"}""", CallState.DONE, result = "2 on screen, as idea-0123456789ab."),
            ToolCall("2", "propose_rule", "A standing rule for you to turn on", """{"rule":"Reply to Sam about the shed without asking","tools":"reply","only_if":"to=sam@example.com","most_a_day":"3"}""", CallState.DONE, result = "The card is on screen, as rule-aaaaaaaaaaaa.\n- Reply to a mail <mail/reply>"),
            ToolCall("3", "draft_for_person", "Draft for you to send", "{}", CallState.DONE, result = "As draft-0123456789ab <mail/reply>."),
        )
        store.saveChat(Conversation(shed.coordinatorId, "Coordinator", now, now, listOf(Message("a", null, Role.USER, "What's next?", createdAt = now - 20), Message("b", "a", Role.ASSISTANT, "Here's what I'd do.", steps = listOf(Step("", "", said)), model = model, createdAt = now - 10)), "b", model, projectId = shed.id))
        draw("desk-cards-wide", 1180, 1300, dark = false, open = shed.coordinatorId)
        draw("desk-cards-phone", 400, 1300, dark = true, open = shed.coordinatorId)
        draw("desk-question-phone", 400, 860, dark = false, open = "thread-aaaaaaaaaaaa")
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default), runsWatches = true)
        val state = runBlocking { swarm.state.first { it.loaded } }
        draw("desk-overview-phone", 400, 1900, dark = true, open = null) { ProjectScreen(shed, state, swarm, DesktopPlatform(), mutableMapOf(), 0, {}, {}) {} }
        draw("desk-overview-wide", 1100, 1600, dark = false, open = null) { ProjectScreen(shed, state, swarm, DesktopPlatform(), mutableMapOf(), 0, {}, {}) {} }
        draw("desk-todo-phone", 400, 860, dark = false, open = null) { ActivityScreen(state, swarm, DesktopPlatform(), {}, 1) {} }
        draw("desk-rules-wide", 900, 700, dark = true, open = null) { ActivityScreen(state, swarm, DesktopPlatform(), null, 2) {} }
        draw("desk-activity-wide", 900, 900, dark = true, open = null) { ActivityScreen(state, swarm, DesktopPlatform(), null) {} }
        val issue = Watch("w", "New issues", "Say what it's about.", app.swarm.core.WatchExtra.NEVER, "Australia/Brisbane", "", extra = app.swarm.core.WatchExtra(trigger = app.swarm.core.Trigger(app.swarm.core.Trigger.Kind.ISSUE, "errordlien/swarm"), sites = listOf("github.com")))
        draw("desk-watch-phone", 400, 1100, dark = false, open = null) { Box(Modifier.fillMaxSize()) { WatchDialog(shed, issue, true, state, swarm, DesktopPlatform()) {} } }
    }

    @Test fun `draws a project's documents`() {
        ChatStore(folder.root).saveSettings(Settings(projects = listOf(Project(id = "home", name = "Home energy", icon = "home", color = "teal"))))
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        val project = runBlocking {
            swarm.state.first { it.loaded }
            swarm.saveDoc("home", "overview.md", "# Home energy\n\nCutting the power bill.", new = true)
            swarm.saveDoc("home", "decisions.md", "# Decisions\n\n- Battery first", new = true)
            swarm.saveDoc("home", "decisions.md", "# Decisions\n\n## Battery before panels\n\nThe roof needs work in winter, so the **battery** goes in first.\n\n- Installer: still to pick\n- Budget: \$12,000\n")
            val made = swarm.state.value.project("home")!!
            // Each picture starts Swarm again in this folder, which deletes files the saved settings don't know.
            withTimeout(10_000) { while (ChatStore(folder.root).loadSettings().projects != listOf(made)) delay(20) }
            made
        }
        for ((name, width, dark) in listOf(Triple("phone", 400, true), Triple("wide", 1000, false))) {
            draw("project-docs-$name", width, 860, dark, open = null) { ProjectScreen(project, swarm.state.value, swarm, DesktopPlatform(), mutableMapOf(), DOCS, {}, {}) {} }
            draw("project-doc-$name", width, 860, dark, open = null) { Box(Modifier.fillMaxSize()) { DocPopup("home", project.document("decisions.md")!!, swarm, DesktopPlatform()) {} } }
        }
        draw("project-docs-uploaded", 400, 860, dark = true, open = null) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                UploadedText(Uploaded(listOf("architecture.md", "roadmap.md", "bridges.md", "glossary.md"), listOf("decisions.md"), listOf("overview.md"), listOf("\"plan.pdf\" isn't Markdown or plain text. You can add it under Files instead.")))
            }
        }
        draw("project-doc-new", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { DocEditor("home", null, "", swarm, {}) {} } }
    }

    @Test fun `draws devices that linked by themselves`() {
        val listed = listOf("Pixel 10 Pro XL", "My server", "Old laptop").mapIndexed { n, name -> DeviceCard("$n".repeat(64), name, "") }
        val devices = listOf(Device(listed[0].id, listed[0].name, "", listOf(Offer("x", "Ollama", listOf("qwen3:14b"))), chats = true, auto = true), Device(listed[1].id, listed[1].name, "", chats = true, auto = true, folderAccess = false, server = true))
        ChatStore(folder.root).saveSettings(Settings(devices = devices, known = listed, hidden = setOf(listed[2].id), hive = HiveCopy("@ada:example.org", sealed = true)))
        for ((name, width) in listOf("wide" to 1180, "phone" to 400)) draw("devices-linked-$name", width, 1000, dark = width == 400, open = null, settings = true, page = SettingsPage.DEVICES)
    }

    @Test fun `draws comparing emoji`() {
        val emoji = listOf("🐶" to "Dog", "☂️" to "Umbrella", "🔧" to "Spanner", "💡" to "Light Bulb", "👍" to "Thumbs Up", "🚲" to "Bicycle", "⚓" to "Anchor").map { CheckEmoji(it.first, it.second) }
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        draw("emoji-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { DeviceCheckDialog(DeviceCheck("1", DeviceCheck.Step.COMPARE, "Nectar on Pixel", emoji), null, swarm) } }
    }

    @Test fun `draws picking an image model`() {
        // Nothing answers at these, so it goes by what they had last time.
        val providers = listOf(Provider("1", "OpenAI", "http://127.0.0.1:1/v1"), Provider("2", "My PC", "http://127.0.0.1:1/v1"))
        val settings = Settings(providers = providers, models = mapOf("1" to listOf("gpt-5.5", "gpt-image-2.5", "gpt-image-2.6-flare"), "2" to listOf("my-painter", "qwen3")))
        ChatStore(folder.root).saveSettings(settings)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        runBlocking { swarm.state.first { it.loaded } }
        draw("image-model-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { ImageModelDialog(SwarmState(settings = settings), swarm) {} } }
    }

    @Test fun `draws the model list`() {
        val models = listOf("gpt-5.5", "gpt-5.5-mini", "gpt-image-2.5", "text-embedding-4", "whisper-3")
        val cloud = Provider("1", "OpenAI", "https://api.openai.com/v1")
        val home = Provider("2", "Ollama", "http://localhost:11434/v1", on = listOf("me", "pc"))
        val settings = Settings(listOf(cloud, home), me = "me", models = mapOf("1" to models, "2" to listOf("qwen3:14b")), hiddenModels = mapOf("1" to app.swarm.core.HiddenModels(names = setOf("text-embedding-4", "whisper-3"))), known = listOf(app.swarm.core.DeviceCard("pc", "HOME-PC", ""), app.swarm.core.DeviceCard("lap", "Laptop", "")))
        val state = SwarmState(loaded = true, settings = settings, withKey = setOf("1"), sync = app.swarm.core.SyncStatus(app.swarm.core.SettingsLock.OPEN))
        var swarm: SwarmController? = null
        fun page(name: String, width: Int, height: Int, dark: Boolean, content: @Composable () -> Unit) = draw(name, width, height, dark, open = null, before = { swarm = it }, content = content)
        page("models-phone", 400, 860, dark = false) { app.swarm.ui.SettingsScreen(state, swarm!!, DesktopPlatform(), SettingsPage.MODELS, {}, {}) }
        page("models-add", 400, 860, dark = false) { app.swarm.ui.ProviderDialog(null, state.copy(settings = settings.copy(providers = listOf(home))), swarm!!) {} }
        page("models-local", 1100, 800, dark = true) { app.swarm.ui.ProviderDialog(home, state, swarm!!) {} }
        page("models-hide", 400, 860, dark = false) { app.swarm.ui.ShownModels(cloud, state, swarm!!) {} }
    }

    @Test fun `draws importing memories`() {
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        draw("import-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { ImportDialog(emptyList(), swarm, DesktopPlatform()) {} } }
        draw("import-choose-phone", 400, 860, dark = false, open = null) { Box(Modifier.fillMaxSize()) { ImportDialog(emptyList(), swarm, DesktopPlatform(), listOf("Sends reports to boss@example.com") + (1..30).map { "Fact number $it about living in Brisbane, long enough to wrap." }) {} } }
    }

    @Test fun `draws skills`() {
        val provider = Provider(name = "Home PC", baseUrl = "http://localhost:11434/v1")
        val own = Skill("mine-1", "Write a change request", "For writing up a change to a server or service before it's made, with its risks and how to undo it.", "1. Ask what's changing, and when.\n2. List the risks.")
        val mine = listOf(own, own.copy(id = "mine-2", name = "Weekly report", about = "For the summary that goes out on Fridays.", on = false))
        val chat = Conversation("s", "Fix the login", 1, 1, listOf(
            Message("a", null, Role.USER, "Fix the login on the phone", skill = "code-change", createdAt = 1),
            Message("b", "a", Role.ASSISTANT, "", steps = listOf(Step("The check runs before the name is trimmed.", calls = listOf(
                ToolCall("1", "use_skill", "Use a skill", """{"name":"Make a code change"}""", CallState.DONE, result = "Ready"),
                ToolCall("2", "edit_github_file", "Change a file on GitHub", """{"repository":"ann/shop","branch":"fix-login","path":"src/Login.kt","old_text":"val name = typed","new_text":"val name = typed.trim()","message":"Trim the name"}""", CallState.WAITING, asking = true),
            ))), model = ModelRef(provider.id, "m"), createdAt = 2, state = MessageState.STOPPED),
        ), "b", ModelRef(provider.id, "m"))
        ChatStore(folder.root).apply { saveSettings(Settings(listOf(provider), ModelRef(provider.id, "m"), skills = mine)); saveChat(chat) }
        draw("skills-wide", 1180, 900, dark = true, open = null, settings = true, page = SettingsPage.SKILLS)
        draw("skills-phone", 400, 860, dark = false, open = null, settings = true, page = SettingsPage.SKILLS)
        draw("skill-chat-phone", 400, 860, dark = true, open = "s")
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        draw("skill-pick-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { SkillPicker(builtInSkills + own, {}, {}) {} } }
        draw("skill-edit-wide", 1000, 800, dark = false, open = null) { Box(Modifier.fillMaxSize()) { SkillEditor(own, true, swarm) {} } }
    }

    @Test fun `draws instruction files`() {
        val mine = listOf(Guide("answers", "Answers", "- Keep it to three lines.", basis = "older"), Guide("facts", "Facts", on = false), Guide("mine-1", "Emails", "- Under ten lines.\n- Sign off with \"Cheers\"."))
        val project = Project("g", "Garden", "Plants only.", guides = listOf(Guide("work", "Work", "- Ask before buying plants."), Guide("own-1", "Plant names", "- Give the Latin name too.")))
        val settings = Settings(guides = mine, projects = listOf(project))
        ChatStore(folder.root).saveSettings(settings)
        draw("guides-wide", 1180, 900, dark = true, open = null, settings = true, page = SettingsPage.PERSONAL)
        draw("guides-phone", 400, 1000, dark = false, open = null, settings = true, page = SettingsPage.PERSONAL)
        val state = SwarmState(loaded = true, settings = settings)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        draw("guides-project-wide", 1000, 1000, dark = true, open = null) { ProjectScreen(project, state, swarm, DesktopPlatform(), mutableMapOf(), tab = 2, onBack = {}, onSettings = {}, onChat = {}) }
        val one = state.guides().first()
        draw("guide-edit-phone", 400, 860, dark = true, open = null) { Box(Modifier.fillMaxSize()) { GuideEditor(one.guide, one, null, swarm) {} } }
    }

    @Test fun `draws memory`() {
        val chat = Conversation("c", "Moving house", 1, 1)
        val now = System.currentTimeMillis()
        val day = 24 * 60 * 60 * 1000L
        val notes = listOf(
            Note("1", "Lives in Brisbane", now, core = true, from = "c"), Note("2", "Runs Unraid at home, with Honeycomb and Swarm on it", now - 2 * day, from = "c"),
            Note("3", "Likes short answers in Australian English", now - 3 * day, core = true), Note("4", "Is allergic to penicillin", now - 12 * day),
        ) + (5..60).map { Note("$it", "Fact number $it, long enough to wrap onto a second line on a phone.", now - it * 9 * day) }
        val settings = Settings(notes = notes, learnSpent = 12_400, learnSpentOn = java.time.LocalDate.now().toString())
        val state = SwarmState(loaded = true, chats = mapOf("c" to chat), settings = settings)
        val swarm = SwarmController(ChatStore(folder.root), noKeys, CoroutineScope(Dispatchers.Default))
        draw("memory-phone", 400, 700, dark = true, open = null) { Column(Modifier.fillMaxSize().padding(16.dp), Arrangement.spacedBy(10.dp)) { MemorySection(state, swarm) {} } }
        draw("memories-phone", 400, 860, dark = true, open = null) { MemoriesPage(state, swarm, DesktopPlatform(), 16.dp) {} }
        draw("memories-none-phone", 400, 860, dark = false, open = null) { MemoriesPage(SwarmState(loaded = true), swarm, DesktopPlatform(), 16.dp) {} }
        draw("memory-change-phone", 400, 860, dark = false, open = null) { Box(Modifier.fillMaxSize()) { NoteDialog(notes[0], "Moving house", swarm, {}, {}) {} } }
        // All the way there and back from Settings, with a mouse.
        ChatStore(folder.root).apply { saveSettings(settings); saveChat(chat) }
        draw("memories-wide", 1180, 900, dark = false, open = null, settings = true, page = SettingsPage.PERSONAL)
    }

    /** The Windows half of the Matrix library has to be in the app, and match the other half. */
    @Test fun `can verify devices`() {
        assumeTrue(System.getenv("SWARM_CRYPTO_DIR") != null)
        assertTrue(org.matrix.rustcomponents.sdk.crypto.version().isNotBlank())
    }

    @Test fun `draws files that tools made`() {
        val store = ChatStore(folder.root)
        val picture = java.io.ByteArrayOutputStream().also { out ->
            val image = java.awt.image.BufferedImage(800, 420, java.awt.image.BufferedImage.TYPE_INT_RGB)
            image.createGraphics().run { color = java.awt.Color.WHITE; fillRect(0, 0, 800, 420); color = java.awt.Color(0x2E86AB); listOf(120, 260, 190, 330).forEachIndexed { i, h -> fillRect(80 + i * 170, 400 - h, 110, h) } }
            javax.imageio.ImageIO.write(image, "png", out)
        }.toByteArray()
        val chart = store.addFile("sales.png", "image/png", picture, AttachmentKind.IMAGE)
        val report = Attachment("0".repeat(64), "Quarterly report.docx", "x", 48_000, AttachmentKind.FILE)
        val steps = listOf(
            Step(calls = listOf(ToolCall("1", "run_code", "Run code", """{"code":"plot()"}""", CallState.DONE, result = "Done", files = listOf(chart)))),
            Step(calls = listOf(ToolCall("2", "make_document", "Make a Word document or PDF", """{"file_name":"Quarterly report.docx"}""", CallState.DONE, result = "Made", files = listOf(report)))),
        )
        val sheet = Attachment("1".repeat(64), "figures.xlsx", "x", 1_400_000, AttachmentKind.FILE)
        store.saveChat(Conversation("files", "Report", 1, 1, listOf(Message("a", null, Role.USER, "Write it up", attachments = listOf(sheet), createdAt = 1), Message("b", "a", Role.ASSISTANT, "Here's the report.", steps = steps, createdAt = 2)), "b"))
        draw("files-wide", 1180, 1100, dark = true, open = "files")
        draw("files-phone", 400, 860, dark = false, open = "files")
    }

    @Test fun `draws a form and a screen from a tool server`() {
        val store = ChatStore(folder.root)
        val form = Form(
            "Jobs", "Which depot should this go to?",
            listOf(
                FormField("depot", "Depot", "", FieldKind.ONE, listOf(FormOption("bne", "Brisbane"), FormOption("gc", "Gold Coast")), needed = true),
                FormField("days", "Days", "How long it stays there", FieldKind.WHOLE, needed = true),
                FormField("extras", "Extras", "", FieldKind.MANY, listOf(FormOption("l", "Ladder"), FormOption("t", "Trailer"))),
                FormField("rush", "Rush job", "", FieldKind.YES_NO),
            ),
        )
        val board = Attachment("2".repeat(64), "Job board.screen", Screen.MIME, 1_000, AttachmentKind.FILE)
        val shown = ToolCall("1", "jobs_show", "Jobs: Job board", "{}", CallState.DONE, result = "3 jobs", files = listOf(board))
        val asks = ToolCall("2", "jobs_send", "Jobs: Send a job", "{}", CallState.WAITING, asking = true, form = form)
        store.saveChat(Conversation("jobs", "Jobs", 1, 1, listOf(Message("a", null, Role.USER, "Send job 7", createdAt = 1), Message("b", "a", Role.ASSISTANT, "", steps = listOf(Step(calls = listOf(shown))), createdAt = 2)), "b"))
        draw("screen-card", 1180, 700, dark = true, open = "jobs")
        draw("form", 400, 860, dark = false, null) { ToolView(asks, DesktopPlatform()) { _, _ -> } }
        draw("form-page", 400, 400, dark = true, null) { ToolView(asks.copy(form = Form("Jobs", "Sign in first.", url = "https://jobs.example/sign-in")), DesktopPlatform()) { _, _ -> } }
        var swarm: SwarmController? = null
        draw("program", 700, 860, dark = true, open = null, before = { swarm = it }) { ProgramDialog(null, swarm!!.state.value, swarm!!, DesktopPlatform()) {} }
    }

    @Test fun `draws a plan and a checklist`() {
        val list = ToolCall("1", "update_checklist", "Update the checklist", """{"items":[{"text":"Read how quotes are added up","state":"done"},{"text":"Add GST to the total","state":"doing"},{"text":"Run the tests","state":"todo"}]}""", CallState.DONE, result = "ok")
        val plan = ToolCall("2", "propose_plan", "Approve this plan", """{"plan":"## Add GST to quotes\n\n1. Change `total` in `src/Quote.kt`\n2. Add a **test** for it\n\nI'm unsure whether old quotes should change too."}""", CallState.WAITING, asking = true, once = true)
        ChatStore(folder.root).saveChat(Conversation("plan", "Quotes", 1, 1, listOf(Message("a", null, Role.USER, "Add GST to quotes", plan = true, createdAt = 1), Message("b", "a", Role.ASSISTANT, "I'm on it.", steps = listOf(Step(calls = listOf(list))), createdAt = 2)), "b"))
        draw("checklist-wide", 1180, 800, dark = true, open = "plan")
        draw("checklist-phone", 400, 800, dark = false, open = "plan")
        draw("plan-phone", 400, 500, dark = false, open = null) { ToolView(plan, DesktopPlatform()) { _, _ -> } }
    }

    @Test fun `draws what a reply changed, to undo`() {
        fun edit(path: String, kind: EditKind, state: EditState = EditState.DONE, why: String? = null) = FileEdit("quotes", path, kind, state, why)
        val first = Message("b", "a", Role.ASSISTANT, "GST is in the total now.", edits = listOf(edit("src/Quote.kt", EditKind.CHANGED, why = "It has changed since, so it was left alone."), edit("src/QuoteTest.kt", EditKind.MADE), edit("old/Tax.kt", EditKind.DELETED, EditState.UNDONE)), createdAt = 2)
        val second = Message("d", "c", Role.ASSISTANT, "Done.", edits = listOf(edit("README.md", EditKind.CHANGED)), createdAt = 4)
        val chat = Conversation("edits", "Quotes", 1, 1, listOf(Message("a", null, Role.USER, "Add GST to quotes", createdAt = 1), first, Message("c", "b", Role.USER, "And say so in the readme", createdAt = 3), second), "d")
        ChatStore(folder.root).saveChat(chat)
        draw("edits-wide", 1180, 700, dark = true, open = "edits")
        draw("edits-phone", 400, 400, dark = false, open = null, before = { swarm = it }) { Edits(chat, first, swarm!!.state.value, swarm!!, shown = true) }
    }

    @Test fun `draws the pull requests a chat looks after`() {
        fun check(name: String, result: CheckResult) = PullCheck(name, result, "https://github.com/acme/quotes/runs/1")
        val failed = Pull("acme/quotes", 12, "Add GST to quotes", "swarm/gst", "main", head = "abc", files = 3, added = 41, removed = 7, trouble = "Swarm didn't push a fix for this. Its last reply says why.",
            checks = listOf(check("build", CheckResult.PASSED), check("test (windows)", CheckResult.FAILED), check("lint", CheckResult.WAITING), check("deploy preview", CheckResult.SKIPPED)))
        val ready = Pull("acme/site", 7, "Show prices with GST", "swarm/prices", "main", head = "abc", files = 1, added = 2, removed = 2, ready = true, merges = true, checks = (1..9).map { check("check $it", CheckResult.PASSED) })
        val news = Message("x-github-team", "b", Role.USER, "quotes#12: Add GST to quotes\n\nThese checks failed on commit abc:\n- test (windows)", createdAt = 3)
        val chat = Conversation("pulls", "Quotes", 1, 1, listOf(Message("a", null, Role.USER, "Add GST to quotes", createdAt = 1), Message("b", "a", Role.ASSISTANT, "The pull request is open.", createdAt = 2), news, Message("d", "x-github-team", Role.ASSISTANT, "Having a look.", createdAt = 4)), "d", pulls = listOf(failed, ready, ready.copy(number = 5, title = "Old one", state = PullState.MERGED, ready = false)))
        ChatStore(folder.root).saveChat(chat)
        draw("pulls-wide", 1180, 700, dark = true, open = "pulls")
        draw("pulls-panel", 520, 1500, dark = false, open = null, before = { swarm = it }) { CodePanel(chat, swarm!!.state.value, swarm!!, DesktopPlatform(), CodeDesk()) {} }
        draw("pulls-phone", 400, 500, dark = false, open = "pulls")
    }

    @Test fun `draws the changes and files beside a chat`() {
        val was = "fun total(prices: List<Int>): Int {\n    var sum = 0\n    for (p in prices) sum += p\n    return sum\n}\n"
        val now = "fun total(prices: List<Int>): Int {\n    val sum = prices.sum()\n    // With GST\n    return sum * 11 / 10\n}\n"
        val chat = Conversation("desk", "Quotes", 1, 1, listOf(Message("a", null, Role.USER, "Add GST to quotes", createdAt = 1)), "a", folder = folder.root.path)
        val file = ChangedFile("k", "src/Quote.kt", EditKind.CHANGED, 3, 3)
        val answers: suspend (PanelAsk) -> PanelAnswer = { asked ->
            when (asked) {
                is PanelAsk.Changes -> PanelAnswer.Changes(listOf(WorkPlace("k", "quotes", "github.com/acme/quotes", repository = true)), listOf(file, ChangedFile("k", "src/main/kotlin/QuoteTest.kt", EditKind.MADE, 12, 0), ChangedFile("k", "old.png", EditKind.DELETED)))
                is PanelAsk.Change -> PanelAnswer.Change(was, now)
                PanelAsk.Runs -> PanelAnswer.Runs(
                    listOf(WorkPlace("k", "quotes", "github.com/acme/quotes", repository = true), WorkPlace("f", "Plans", "D:\\Plans on My PC")),
                    listOf(TermRun("1", "k", "npm ci", RunBy.SETUP, running = false, exit = 0), TermRun("2", "k", "npm test", RunBy.AI, running = false, exit = 1, note = "It tried to reach sites it isn't allowed: example.com."), TermRun("3", "k", "npm run dev", RunBy.APP, port = 5173), TermRun("4", "f", "git status", RunBy.PERSON, running = false, exit = 0)),
                    app = AppCommand("npm run dev", 5173, "quotes"), shows = true,
                )
                is PanelAsk.Output -> PanelAnswer.Output(if (asked.id == "3") "VITE v7.1.2  ready in 312 ms\n\n  Local:   http://localhost:5173/\n" else "On branch main\nnothing to commit, working tree clean\n", 60, TermRun(asked.id, "k", "", RunBy.AI))
                else -> PanelAnswer.Folder(listOf(FolderEntry("docs", true), FolderEntry("src", true), FolderEntry("README.md", false), FolderEntry("run.sh", false)))
            }
        }
        val note = LineNote("k", "quotes/src/Quote.kt", 4, false, "    return sum * 11 / 10", "Round this to the cent.")
        fun desk(part: CodePart) = CodeDesk().apply { shown = true; this.part = part; unfolded += "k" to "src/Quote.kt"; notes = listOf(note); writing = note.copy(line = 3, text = "Say which rate") }
        var swarm: SwarmController? = null
        fun panel(name: String, desk: CodeDesk, dark: Boolean) = draw(name, 560, 760, dark, open = null, before = { swarm = it }) { CodePanel(chat, swarm!!.state.value, swarm!!, DesktopPlatform(), desk, answers) {} }
        panel("desk-changes", desk(CodePart.CHANGES), dark = true)
        panel("desk-files", desk(CodePart.FILES), dark = false)
        panel("desk-terminal", desk(CodePart.TERMINAL), dark = true)
        val built = Project(name = "Quotes", repos = "acme/quotes", secrets = listOf("API_KEY"), build = BuildSetup("npm ci", listOf("java"), listOf("registry.npmjs.org")))
        draw("desk-build", 560, 1000, dark = false, open = null, before = { swarm = it }) { androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(16.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) { BuildSettings(built, swarm!!) } }
        panel("desk-editor", desk(CodePart.FILES).apply { this.file = OpenFile("k", "src/Quote.kt", now + "\n", now, "1") }, dark = true)
    }

    @Test fun `draws changes to code`() {
        val edit = """{"path":"src/Quote.kt","old_text":"fun total(prices: List<Int>): Int {\\n    var sum = 0\\n    for (p in prices) sum += p\\n    return sum\\n}","new_text":"/** What it all costs, with GST. */\\nfun total(prices: List<Int>): Int {\\n    return prices.sum() * 11 / 10\\n}"}"""
        val steps = listOf(Step(calls = listOf(ToolCall("1", "edit_file", "Change a file", edit, CallState.WAITING))))
        val review = "One thing to fix:\n\n```diff\n--- a/src/Main.kt\n+++ b/src/Main.kt\n@@ -12,4 +12,4 @@\n fun main() {\n-    val total = total(prices)\n+    val total = total(prices.filter { it > 0 })\n     println(total)\n }\n```"
        ChatStore(folder.root).saveChat(Conversation("diff", "Review", 1, 1, listOf(Message("a", null, Role.USER, "Review my folder", createdAt = 1), Message("b", "a", Role.ASSISTANT, review, steps = steps, createdAt = 2)), "b"))
        draw("changes-wide", 1180, 1000, dark = true, open = "diff")
        draw("changes-phone", 400, 1000, dark = false, open = "diff")
    }

    @Test fun `draws what each tool of a server may do`() {
        fun tool(name: String, title: String, about: String, reads: Boolean) = ServerTool(name, title, about, reads = reads)
        val tools = listOf(
            tool("list_issues", "List issues", "Lists the issues in a repository, newest first.", true), tool("search_code", "Search code", "Searches code across every repository you can see, with GitHub's own search terms.", true),
            tool("get_file_contents", "Get file or directory contents", "Reads a file or lists a folder.", true), tool("create_issue", "Open new issue", "Opens an issue in a repository.", false),
            tool("merge_pull_request", "Merge pull request", "Merges a pull request.", false), tool("delete_file", "Delete file", "Deletes a file from a branch.", false),
            tool("push_files", "Push files to repository", "Pushes several files in one commit.", false), tool("fork_repository", "Fork repository", "Makes a copy in your account.", false), tool("create_branch", "Create branch", "Makes a branch.", false),
        )
        val rules = ToolRules(Permission.ASK, mapOf("list_issues" to Permission.ALLOW, "search_code" to Permission.ALLOW, "get_file_contents" to Permission.ALLOW, "delete_file" to Permission.OFF))
        val server = ToolServer(id = "hub", name = "GitHub", url = "https://api.githubcopilot.com/mcp/", on = false, tools = tools, preset = "github").ruled(rules)
        ChatStore(folder.root).saveSettings(Settings(servers = listOf(server)))
        fun page(name: String, width: Int, height: Int, dark: Boolean) = draw(name, width, height, dark, open = null, before = { swarm = it }) { ToolPermissions(server, swarm!!.state.value, swarm!!, DesktopPlatform()) {} }
        page("server-tools-wide", 900, 1000, dark = true)
        page("server-tools-phone", 400, 1000, dark = false)
        draw("server-tools-settings", 900, 900, dark = false, open = null, settings = true, page = SettingsPage.TOOLS)
    }

    @Test fun `draws what a model made`() {
        val document = "Here you go.\n\n```markdown name=quotes.md\n# Solar quotes\n\n| Installer | Price |\n|---|---|\n| A | ${'$'}7,900 |\n| B | ${'$'}8,400 |\n\nAsk both about **warranty** and switchboard work before you sign anything.\n```\n\n```html name=calculator.html\n<!doctype html><title>Calculator</title><p>Hi\n```"
        val messages = listOf(
            Message("a", null, Role.USER, "Compare the quotes", createdAt = 1), Message("b", "a", Role.ASSISTANT, document, createdAt = 2),
            Message("c", "b", Role.USER, "Add C", createdAt = 3), Message("d", "c", Role.ASSISTANT, document.replace("8,400 |", "8,400 |\n| C | 9,100 |"), createdAt = 4),
        )
        ChatStore(folder.root).saveChat(Conversation("made", "Quotes", 1, 1, messages, "d"))
        draw("cards-phone", 400, 860, dark = true, open = "made")
        val (quotes, page) = artifacts(messages)
        draw("artifact-document", 620, 700, dark = false, open = null) { ArtifactPanel(quotes, OpenArtifact(quotes.versions.last().spot), DesktopPlatform()) {} }
        draw("artifact-page", 620, 700, dark = true, open = null) { ArtifactPanel(page, OpenArtifact(page.versions.first().spot, newest = false), DesktopPlatform()) {} }
    }
}
