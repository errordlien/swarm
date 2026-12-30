package app.swarm.desktop

import app.swarm.core.EncryptedFile
import app.swarm.core.SecretStore
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Crypt32Util
import java.io.File

/** API keys, encrypted by Windows so only this Windows account can read them. */
class DpapiSecretStore(file: File) : EncryptedFile(file) {
    override fun encrypt(plain: ByteArray): ByteArray = Crypt32Util.cryptProtectData(plain)
    override fun decrypt(sealed: ByteArray): ByteArray = Crypt32Util.cryptUnprotectData(sealed)
}

/** Swarm only ships for Windows. Elsewhere (development), keys last until it closes. */
private class MemorySecretStore : SecretStore {
    private var text: String? = null
    override fun read(): String? = text
    override fun write(text: String) { this.text = text }
}

fun secretStore(file: File): SecretStore = if (Platform.isWindows()) DpapiSecretStore(file) else MemorySecretStore()
