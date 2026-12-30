package app.swarm.desktop

import app.swarm.core.SecretStore
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** API keys, encrypted by Windows so only this Windows account can read them. */
class DpapiSecretStore(private val file: File) : SecretStore {
    // Swarm only ships for Windows. Elsewhere (development), keys last until it closes.
    private var memory: String? = null

    override fun read(): String? {
        if (!Platform.isWindows()) return memory
        return if (file.isFile) Crypt32Util.cryptUnprotectData(file.readBytes()).decodeToString() else null
    }

    override fun write(text: String) {
        if (!Platform.isWindows()) {
            memory = text
            return
        }
        val temp = File(file.path + ".tmp")
        temp.writeBytes(Crypt32Util.cryptProtectData(text.encodeToByteArray()))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}
