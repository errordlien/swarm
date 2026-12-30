package app.swarm.core

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Where a network folder is. */
internal data class RemotePlace(val host: String, val port: Int?, val path: List<String>)

/**
 * Tidies a network folder's address: \\tower\photos, tower/photos and
 * smb://tower/photos are all the same share. Throws a [ChatException] if it
 * can't be one.
 */
fun networkAddress(kind: FolderKind, typed: String): String {
    val text = typed.trim()
    val scheme = when (kind) {
        FolderKind.SMB -> "smb"
        FolderKind.SFTP -> "sftp"
        FolderKind.WEBDAV -> {
            val url = if ("://" in text) text else "https://$text"
            if (!url.startsWith("https://") && !url.startsWith("http://")) throw ChatException("A WebDAV address starts with https://.")
            return url
        }
        else -> throw ChatException("That isn't a network folder.")
    }
    val rest = text.replace('\\', '/').removePrefix("$scheme://").trimStart('/')
    if ("://" in rest) throw ChatException("That address is for something else. It should look like $scheme://server/folder.")
    if ('@' in rest.substringBefore('/')) throw ChatException("Leave the name out of the address. It has its own box.")
    return "$scheme://$rest".also { place(it) }.trimEnd('/')
}

internal fun place(address: String): RemotePlace {
    val rest = address.substringAfter("://")
    val spot = Regex("(\\[[0-9a-fA-F:.%]+]|[^:/\\[\\]\\s]+)(?::(\\d{1,5}))?").matchEntire(rest.substringBefore('/')) ?: throw ChatException("That address isn't valid.")
    val port = spot.groupValues[2].ifEmpty { null }?.toInt()
    if (port != null && port !in 1..65535) throw ChatException("That address isn't valid.")
    return RemotePlace(spot.groupValues[1].trim('[', ']'), port, pathParts(rest.substringAfter('/', "")))
}

/** All of it, or an error once it's over [limit]. */
internal fun InputStream.upTo(limit: Long, path: List<String>): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return out.toByteArray()
        out.write(buffer, 0, count)
        if (out.size() > limit) throw tooBig(path.joinToString("/"), limit)
    }
}
