package app.swarm.android

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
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

    override val version: String = BuildConfig.VERSION_NAME
    override val isDesktop = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val swarm = (application as SwarmApplication).swarm
        setContent { SwarmTheme { SwarmApp(swarm, this) } }
    }

    override suspend fun pickFiles(): List<PickedFile> {
        val result = CompletableDeferred<List<Uri>>().also { waiting = it }
        try {
            picker.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            throw ChatException("This device has no file picker.", e)
        }
        val picked = result.await()
        return withContext(Dispatchers.IO) { picked.map(::read) }
    }

    private fun read(uri: Uri): PickedFile {
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: "file"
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

    override fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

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
    }
}
