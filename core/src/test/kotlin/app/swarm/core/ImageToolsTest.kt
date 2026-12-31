package app.swarm.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ImageToolsTest {
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) + ByteArray(20)
    private val text = Base64.getEncoder().encodeToString(png)
    private val server = MockWebServer().apply { start() }
    private val provider = Provider(name = "Home", baseUrl = server.url("/v1").toString())
    private val files = ChatFiles(listOf(Attachment("1", "cat.png", "image/png", 28, AttachmentKind.IMAGE), Attachment("2", "a.txt", "text/plain", 1, AttachmentKind.TEXT))) { png }
    private val tool = imageTool(ChatClient(OkHttpClient()), provider, "key", "gpt-image", files)

    @After fun stop() = server.close()
    private fun make(vararg args: Pair<String, String>, images: List<String> = emptyList()) = runBlocking {
        runCatching { tool.run(JsonObject(args.associate { it.first to JsonPrimitive(it.second) } + ("images" to JsonArray(images.map(::JsonPrimitive))))) }.getOrElse { ToolResult(it.message!!, failed = true) }
    }

    @Test fun `makes a picture, in another shape if it has to`() {
        server.enqueue(MockResponse(code = 400, body = """{"error":{"message":"Invalid size"}}"""))
        server.enqueue(MockResponse(body = """{"data":[{"b64_json":"$text"}]}"""))
        val result = make("prompt" to "A cat: on/a hat", "shape" to "landscape")
        assertEquals("A cat on a hat.png", result.files.single().name)
        assertArrayEquals(png, result.files.single().bytes)
        val first = server.takeRequest()
        assertEquals("/v1/images/generations" to "Bearer key", first.url.encodedPath to first.headers["Authorization"])
        assertEquals("1536x1024", (parse(first.body!!.utf8()) as JsonObject).text("size"))
        assertFalse("size" in (parse(server.takeRequest().body!!.utf8()) as JsonObject))
    }

    @Test fun `changes pictures in the chat`() {
        server.enqueue(MockResponse(body = """{"data":[{"b64_json":"$text"}]}"""))
        assertFalse(make("prompt" to "Add a hat", "file_name" to "hat.jpeg", images = listOf("cat.png")).also { assertEquals("hat.png", it.files.single().name) }.failed)
        val sent = server.takeRequest()
        assertEquals("/v1/images/edits", sent.url.encodedPath)
        assertTrue(sent.body!!.utf8().contains("name=\"image\"; filename=\"cat.png\""))
        assertTrue(make("prompt" to "x", images = listOf("a.txt")).text.contains("cat.png"))
    }

    @Test fun `fetches a picture without the key, and not from just anywhere`() {
        server.enqueue(MockResponse(body = """{"data":[{"url":"${server.url("/made.png")}"}]}"""))
        server.enqueue(MockResponse.Builder().body(Buffer().write(png)).build())
        assertFalse(make("prompt" to "x").failed)
        server.takeRequest()
        assertEquals(null, server.takeRequest().headers["Authorization"])
        listOf("http://192.168.1.1/x.png", "https://10.0.0.1/x.png", "http://example.org/x.png", "file:///etc/passwd").forEach {
            server.enqueue(MockResponse(body = """{"data":[{"url":"$it"}]}"""))
            assertTrue(it, make("prompt" to "x").failed)
        }
    }

    @Test fun `says what went wrong, and stops after ten`() {
        server.enqueue(MockResponse(code = 404))
        assertTrue(make("prompt" to "x").text.contains("gpt-image"))
        server.enqueue(MockResponse(body = """{"data":[{"b64_json":"aGk="}]}"""))
        assertTrue(make("prompt" to "x").text.contains("isn't a picture"))
        repeat(8) { server.enqueue(MockResponse(code = 400, body = """{"error":{"message":"Not allowed"}}""")); assertTrue(make("prompt" to "x").text.contains("Not allowed")) }
        assertTrue(make("prompt" to "x").text.contains("10 pictures"))
        assertEquals(10, server.requestCount)
    }

    @Test fun `knows image models by name`() {
        listOf("gpt-image-2.6-sunburst", "black-forest-labs/flux-2", "stable-diffusion-xl", "google/gemini-3-pro-image", "x/z-image-turbo", "sdxl-turbo").forEach { assertTrue(it, makesPictures(it)) }
        listOf("gpt-5.5", "claude-opus-5-6", "llama3.3", "qwen3-vl").forEach { assertFalse(it, makesPictures(it)) }
    }

    private fun list(body: String, code: Int = 200): PictureModels { server.enqueue(MockResponse(code = code, body = body)); return runBlocking { ChatClient(OkHttpClient()).pictureModels(provider, "key") } }

    @Test fun `lists every model, with the ones that make pictures apart`() {
        val byName = list("""{"data":[{"id":"gpt-5.5"},{"id":"gpt-image-2.5"},{"id":"whisper-1"}]}""")
        assertEquals(listOf("gpt-image-2.5") to listOf("gpt-5.5", "whisper-1"), byName.known to byName.others)
        // What the list says counts for more than a name.
        val told = list("""[{"id":"artist","type":"image"},{"id":"painter","architecture":{"output_modalities":["image"]}},{"id":"image-reader","output_modalities":["text"]}]""")
        assertEquals(listOf("artist", "painter") to listOf("image-reader"), told.known to told.others)
        val unknown = list("""{"data":[{"id":"my-model"}]}""")
        assertEquals(emptyList<String>() to listOf("my-model"), unknown.known to unknown.others)
        assertTrue(runCatching { list("no", 500) }.exceptionOrNull() is ChatException)
    }

    @Test fun `picks the only image model, and no other by itself`() {
        fun settings(vararg models: String) = Settings(providers = listOf(provider), models = mapOf(provider.id to models.toList()))
        val only = ModelRef(provider.id, "flux")
        assertEquals(only, settings("flux", "llama").pictureModel())
        assertEquals(null, settings("flux", "sdxl").pictureModel())
        assertEquals(null, settings("llama").pictureModel())
        assertEquals(null, settings("flux").copy(noImages = true).pictureModel())
        val picked = ModelRef(provider.id, "my-model")
        assertEquals(picked, settings("flux", "my-model").copy(imageModel = picked).pictureModel())
        // One that was picked at a provider that's gone doesn't count.
        assertEquals(only, settings("flux").copy(imageModel = ModelRef("gone", "x")).pictureModel())
    }
}
