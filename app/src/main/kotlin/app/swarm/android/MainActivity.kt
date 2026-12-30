package app.swarm.android

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import app.swarm.BuildConfig
import app.swarm.core.ChatException
import app.swarm.core.SwarmController
import app.swarm.ui.PickedFile
import app.swarm.ui.Platform
import app.swarm.ui.SwarmApp
import app.swarm.ui.SwarmTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class MainActivity : ComponentActivity(), Platform {
    private var waiting: CompletableDeferred<List<Uri>>? = null
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { waiting?.complete(it) }

    private var saving: CompletableDeferred<Uri?>? = null
    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { saving?.complete(it) }

    override val version: String = BuildConfig.VERSION_NAME
    override val isDesktop = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val swarm = (application as SwarmApplication).swarm
        // Not again when Android rebuilds the screen from an old intent.
        if (savedInstanceState == null) takeCode(intent)
        setContent { SwarmTheme { SwarmApp(swarm, this) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeCode(intent)
    }

    override fun onStart() {
        super.onStart()
        // Android may have frozen the link while Swarm was in the background.
        (application as SwarmApplication).swarm.run { networkChanged(); refreshDevices() }
    }

    /** A code from another device, scanned with the camera app. */
    private fun takeCode(intent: Intent) {
        // Opening Swarm from recent apps brings the old one back.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (intent.action == Intent.ACTION_VIEW) intent.dataString?.let { (application as SwarmApplication).swarm.offered(it) }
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

    /** Android keeps apps to their own files, so there's no working in a folder here. */
    override suspend fun pickFolder(): String? = null

    override fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    override suspend fun saveFile(name: String, bytes: ByteArray) {
        val result = CompletableDeferred<Uri?>().also { saving = it }
        try {
            saver.launch(name)
        } catch (e: ActivityNotFoundException) {
            throw ChatException("This device has nowhere to save files.", e)
        }
        val uri = result.await() ?: return
        withContext(Dispatchers.IO) {
            try {
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
            } catch (e: Exception) {
                throw ChatException("Couldn't save \"$name\" there.", e)
            }
        }
    }

    override val showsPages = true

    // The page is boxed in by its own wrapper, and nothing of the app's is offered to it.
    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    override fun Page(html: String, modifier: Modifier) = AndroidView(
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                    // A page that uses too much memory only takes itself down.
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail) = true.also { (view.parent as? ViewGroup)?.removeView(view); view.destroy() }
                }
            }
        },
        modifier = modifier,
        update = { view -> if (view.tag != html) { view.tag = html; view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) } },
        onRelease = { it.destroy() },
    )

    override suspend fun openPage(html: String) = Unit

    override fun copy(text: String) {
        // Android refuses very long clips.
        runCatching { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Swarm", text)) }
    }

    override fun decodeImage(bytes: ByteArray): ImageBitmap? {
        // Only ever shown as a thumbnail, so don't unpack a whole photo.
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (minOf(size.outWidth, size.outHeight) / (inSampleSize * 2) >= THUMBNAIL) inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }

    @Composable
    override fun OnBack(enabled: Boolean, action: () -> Unit) = BackHandler(enabled, action)

    private companion object {
        const val THUMBNAIL = 400
        const val MAX_SIDE = 2048
        val PHOTO_TYPES = setOf("image/jpeg", "image/heic", "image/heif", "image/avif")
    }
}
