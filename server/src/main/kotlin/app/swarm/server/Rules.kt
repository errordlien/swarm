package app.swarm.server

import okhttp3.HttpUrl
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Where assistants may connect. People type addresses here, and a web page can
 * talk a model into trying one, so without this they'd reach whatever the
 * server can: the other containers, the router, a cloud's own metadata.
 */
class Rules(private val config: Config, private val own: () -> List<Pair<InetAddress, Int>> = ::ownNetworks) {
    fun refuse(address: InetAddress): String? = when {
        address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress || address.isReserved() -> NEVER
        inside(address, own()) -> NEVER
        !config.homeNetwork && address.isPrivate() ->
            "That address is on the home network, which assistants on this server aren't allowed to reach. Whoever runs the server can allow it in Honeycomb, on the Swarm page."
        else -> null
    }

    /** The homeserver, by its public address, is right beside this one. Going out and back in often doesn't work from inside a home. */
    fun shortcut(url: HttpUrl): HttpUrl? {
        val public = config.publicUrl
        if (url.host != public.host || url.port != public.port) return null
        val path = url.encodedPath
        val to = when {
            // Nobody has a reason to go through here to get to this page.
            path.startsWith("${Config.PATH}/") -> null
            path.startsWith("/_honeycomb/") -> config.honeycomb
            path == Config.PUSH_PATH -> config.push
            path.startsWith("/_matrix/client/") || path.startsWith("/_matrix/media/") || path.startsWith("/_synapse/client/") ->
                if (config.mas != null && MAS_PATH.matches(path)) config.mas else config.synapse
            else -> null
        } ?: return null
        return url.newBuilder().scheme(to.scheme).host(to.host).port(to.port).build()
    }

    companion object {
        private const val NEVER = "That address belongs to the server itself, so assistants can't reach it."
        private val MAS_PATH = Regex("/_matrix/client/[^/]+/(login|logout|refresh)(/.*)?")

        private fun ownNetworks(): List<Pair<InetAddress, Int>> = NetworkInterface.networkInterfaces().toList().flatMap { it.interfaceAddresses }.map { it.address to it.networkPrefixLength.toInt() }

        internal fun inside(address: InetAddress, networks: List<Pair<InetAddress, Int>>) = networks.any { (network, bits) ->
            val a = address.address
            val b = network.address
            a.size == b.size && (0 until bits).all { (a[it / 8].toInt() xor b[it / 8].toInt()) and (0x80 shr it % 8) == 0 }
        }

        private fun ByteArray.at(i: Int) = this[i].toInt() and 0xFF

        /** An address inside another one, as some networks write IPv4 in IPv6. */
        private fun hidden(b: ByteArray): InetAddress? = when {
            // 64:ff9b::/96 and 64:ff9b:1::/48
            b.at(0) == 0 && b.at(1) == 0x64 && b.at(2) == 0xFF && b.at(3) == 0x9B -> InetAddress.getByAddress(b.copyOfRange(12, 16))
            // 2002::/16
            b.at(0) == 0x20 && b.at(1) == 0x02 -> InetAddress.getByAddress(b.copyOfRange(2, 6))
            // ::a.b.c.d
            (0 until 12).all { b[it] == 0.toByte() } -> InetAddress.getByAddress(b.copyOfRange(12, 16))
            else -> null
        }

        internal fun InetAddress.isReserved(): Boolean {
            val b = address
            if (this !is Inet4Address) return hidden(b)?.let { it.isLoopbackAddress || it.isAnyLocalAddress || it.isLinkLocalAddress || it.isMulticastAddress || it.isReserved() } ?: false
            return b.at(0) == 0 || b.at(0) >= 240 || (b.at(0) == 192 && b.at(1) == 0 && b.at(2) == 0) || (b.at(0) == 198 && b.at(1) in 18..19)
        }

        internal fun InetAddress.isPrivate(): Boolean {
            val b = address
            if (this !is Inet4Address) return isSiteLocalAddress || (b.at(0) and 0xFE) == 0xFC || hidden(b)?.isPrivate() == true
            // 100.64/10 is what Tailscale and similar private networks use.
            return isSiteLocalAddress || (b.at(0) == 100 && b.at(1) in 64..127)
        }
    }
}
