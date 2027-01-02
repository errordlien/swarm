package app.swarm.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.swarm.BuildConfig
import app.swarm.R
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
import app.swarm.ui.Fonts
import app.swarm.ui.PickedFile
import app.swarm.ui.PickedFolder
import app.swarm.ui.Platform
import app.swarm.ui.SwarmApp
import app.swarm.ui.SwarmTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity(), Platform {
    private var waiting: CompletableDeferred<List<Uri>>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { waiting?.complete(it) }

    private var waitingFolder: CompletableDeferred<Uri?>? = null
    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { waitingFolder?.complete(it) }

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> if (uri != null) keep(uri) else toSave.delete() }

    private val notices = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** What's being saved. Android may close Swarm while the person picks a place, so it waits in a file. */
    private val toSave get() = File(cacheDir, "to-save")

    override val version: String = BuildConfig.VERSION_NAME
    override val updates get() = (application as SwarmApplication).updates
    override val isDesktop = false
    override val waking by lazy { (application as SwarmApplication).pushes.on(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val swarm = (application as SwarmApplication).swarm
        // Not again when Android rebuilds the screen from an old intent.
        if (savedInstanceState == null) take(intent)
        if (Build.VERSION.SDK_INT >= 33) lifecycleScope.launch {
            // Only once there's something to be told about.
            swarm.state.first { s -> s.settings.notify && (s.home != null || s.working || (s.channels + s.projects).any { it.watching.isNotEmpty() }) }
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) notices.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { updates?.run() } }
        setContent {
            // The clock and battery have to stay readable when Swarm isn't as light or dark as the phone.
            SwarmTheme(swarm, fonts, { dark -> SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }.let { enableEdgeToEdge(it, it) } }) { SwarmApp(swarm, this) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    override fun onStart() {
        super.onStart()
        // Android may have frozen the link while Swarm was in the background.
        (application as SwarmApplication).run { front.value = true; swarm.run { looking(true); showing(true); networkChanged(); refreshDevices() } }
    }

    override fun onStop() {
        super.onStop()
        (application as SwarmApplication).run { front.value = false; swarm.looking(false); swarm.showing(false) }
    }

    /** A code from another device, scanned with the camera app, or a notification that was pressed. */
    private fun take(intent: Intent) {
        // Opening Swarm from recent apps brings the old one back.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (intent.action == Intent.ACTION_VIEW) intent.data?.takeIf { it.host == "link" }?.toString()?.let { (application as SwarmApplication).swarm.offered(it) }
        val chat = intent.getStringExtra(Notices.CHAT) ?: return
        val swarm = (application as SwarmApplication).swarm
        // Swarm may only just be starting.
        lifecycleScope.launch { swarm.state.first { it.loaded }; swarm.openNews(chat) }
    }

    override suspend fun pickFiles(each: suspend (PickedFile) -> Unit) {
        val result = CompletableDeferred<List<Uri>>().also { waiting = it }
        try {
            picker.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            throw ChatException("This device has no file picker.", e)
        }
        result.await().forEach { uri -> each(withContext(Dispatchers.IO) { shrink(uri) ?: read(uri) }) }
    }

    private fun nameOf(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "file"

    /**
     * Camera photos are far bigger than models look at, and often HEIC, which
     * most can't open. Makes a smaller JPEG the right way up, or null to use the file as it is.
     */
    private fun shrink(uri: Uri): PickedFile? {
        if (Build.VERSION.SDK_INT < 28 || contentResolver.getType(uri) !in PHOTO_TYPES) return null
        return runCatching {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
                val scale = MAX_SIDE.toFloat() / maxOf(info.size.width, info.size.height)
                if (scale < 1) decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)
            bitmap.recycle()
            PickedFile(nameOf(uri).substringBeforeLast('.') + ".jpg", "image/jpeg", out.toByteArray())
        }.getOrNull()
    }

    private fun read(uri: Uri): PickedFile {
        val name = nameOf(uri)
        val out = ByteArrayOutputStream()
        try {
            (contentResolver.openInputStream(uri) ?: throw ChatException("Couldn't open \"$name\".")).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    if (out.size() > SwarmController.MAX_FILE) throw ChatException("\"$name\" is over 20 MB.")
                }
            }
        } catch (e: ChatException) {
            throw e
        } catch (e: Exception) {
            // Cloud drives throw all sorts when a file can't be fetched.
            throw ChatException("Couldn't open \"$name\".", e)
        }
        return PickedFile(name, contentResolver.getType(uri), out.toByteArray())
    }

    /** Commands can't run in a folder here, so chats don't get one of their own. Projects can link some. */
    override suspend fun pickFolder(): String? = null

    override suspend fun pickProjectFolder(): PickedFolder? {
        val result = CompletableDeferred<Uri?>().also { waitingFolder = it }
        try {
            folderPicker.launch(null)
        } catch (e: ActivityNotFoundException) {
            throw ChatException("This device has no folder picker.", e)
        }
        val tree = result.await() ?: return null
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        // Some places only let apps read.
        if (runCatching { contentResolver.takePersistableUriPermission(tree, both) }.isFailure) {
            try {
                contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                throw ChatException("Android didn't let Swarm keep access to that folder. Pick another.", e)
            }
        }
        val top = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val name = withContext(Dispatchers.IO) { nameOf(top) }
        // Like "primary:Documents/Work". Other apps' ids mean nothing to anyone.
        val id = DocumentsContract.getTreeDocumentId(tree)
        val where = if (tree.authority == "com.android.externalstorage.documents") id.substringAfter(':').ifEmpty { name } else name
        return PickedFolder(tree.toString(), name, where)
    }

    override fun openUrl(url: String): Boolean = runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }.isSuccess

    override suspend fun saveFile(name: String, bytes: ByteArray) {
        try {
            withContext(Dispatchers.IO) { toSave.writeBytes(bytes) }
            saver.launch(name)
        } catch (e: ActivityNotFoundException) {
            throw ChatException("This device has nowhere to save files.", e)
        } catch (e: IOException) {
            throw ChatException("Couldn't save \"$name\". This device may be out of space.", e)
        }
    }

    private fun keep(uri: Uri) {
        val app = applicationContext
        val from = toSave
        // Not tied to this screen, which may be gone before it's written.
        CoroutineScope(Dispatchers.IO).launch {
            val saved = runCatching { app.contentResolver.openOutputStream(uri, "wt")!!.use { out -> from.inputStream().use { it.copyTo(out) } } }.isSuccess
            from.delete()
            if (!saved) {
                // It was made, empty, when the place was picked.
                runCatching { DocumentsContract.deleteDocument(app.contentResolver, uri) }
                withContext(Dispatchers.Main) { Toast.makeText(app, "Couldn't save the file there", Toast.LENGTH_LONG).show() }
            }
        }
    }

    override suspend fun openFile(name: String, mime: String, bytes: ByteArray) {
        try {
            val uri = withContext(Dispatchers.IO) {
                // One at a time, in a folder nothing else is in, which is all other apps can be shown.
                val folder = File(cacheDir, "opened").apply { deleteRecursively(); mkdirs() }
                val file = File(folder, name.replace('/', '_')).apply { writeBytes(bytes) }
                FileProvider.getUriForFile(this@MainActivity, "$packageName.files", file)
            }
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            throw ChatException("No app here opens \"$name\". You can still save it.", e)
        } catch (e: IOException) {
            throw ChatException("Couldn't open \"$name\". This device may be out of space.", e)
        }
    }

    override val showsPages = true

    // The page is boxed in by its own wrapper, and nothing of the app's is offered to it.
    @Composable
    override fun Page(html: String, modifier: Modifier) = Web(html, modifier, null)

    // Questions come as requests to a made-up address, which the page is given and what it holds is not.
    @Composable
    override fun LivePage(html: (String) -> String, answer: suspend (String) -> String, modifier: Modifier) {
        val at = remember { "https://swarm.invalid/" + Base64.encodeToString(ByteArray(24).also(SecureRandom()::nextBytes), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }
        val page = remember { html(at) }
        val now by rememberUpdatedState(answer)
        Web(page, modifier) { url -> if (url.toString().startsWith("$at?q=")) url.getQueryParameter("q")?.let { q -> Answering { now(q) } } else null }
    }

    /** An answer that's waited for only once it's read, which the web view does off to the side. */
    private class Answering(private val answer: suspend () -> String) : InputStream() {
        private val said by lazy { runBlocking { answer() }.encodeToByteArray().inputStream() }
        override fun read() = said.read()
        override fun read(b: ByteArray, off: Int, len: Int) = said.read(b, off, len)
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun Web(html: String, modifier: Modifier, answer: ((Uri) -> InputStream?)?) {
        var crashed by remember(html) { mutableStateOf(false) }
        if (crashed) {
            Column(modifier.padding(24.dp), Arrangement.spacedBy(12.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                Text("This page stopped working. It may need more memory than there is.")
                Button({ crashed = false }) { Text("Try again") }
            }
            return
        }
        // Each version gets a view of its own, so a broken one can't spoil the next.
        key(html) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        // Without one, alert() and confirm() do nothing.
                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                if (request.url.host != "swarm.invalid") return null
                                val said = answer?.invoke(request.url)
                                return WebResourceResponse("application/json", "utf-8", if (said == null) 404 else 200, if (said == null) "Not Found" else "OK", mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"), said ?: ByteArray(0).inputStream())
                            }
                            // Saying it's handled keeps Swarm itself from closing.
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                crashed = true
                                return true
                            }
                        }
                        loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
                    }
                },
                modifier = modifier,
                onRelease = { it.destroy() },
            )
        }
    }

    override suspend fun openPage(html: String) = Unit
    override suspend fun openLivePage(html: (String) -> String, answer: suspend (String) -> String) = Unit

    // Android refuses very long clips.
    override fun copy(text: String): Boolean = runCatching { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Swarm", text)) }.isSuccess

    override fun decodeImage(bytes: ByteArray, side: Int): ImageBitmap? {
        // Don't unpack a whole photo to show a small one.
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (minOf(size.outWidth, size.outHeight) / (inSampleSize * 2) >= side) inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }

    @Composable
    override fun OnBack(enabled: Boolean, action: () -> Unit) = BackHandler(enabled, action)

    private companion object {
        const val MAX_SIDE = 2048
        val PHOTO_TYPES = setOf("image/jpeg", "image/heic", "image/heif", "image/avif")
    }
}

private val fonts = Fonts(
    FontFamily(Font(R.font.geist_regular), Font(R.font.geist_italic, style = FontStyle.Italic), Font(R.font.geist_medium, FontWeight.Medium), Font(R.font.geist_semibold, FontWeight.SemiBold)),
    FontFamily(Font(R.font.geist_mono_regular)),
)
