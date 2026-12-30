package app.swarm.core

import okhttp3.HttpUrl
import okhttp3.Interceptor
import java.net.InetAddress

/**
 * Where Swarm's own connections may go. On someone's phone or PC that's
 * anywhere they can go themselves. On a server that several people use, an
 * address they type, or one a web page talks a model into reading, could reach
 * what's beside Swarm there, so the server sets [refuse].
 */
object Outbound {
    /** Says why an address is off limits, or null if it's fine. It's asked about the address really connected to, so a name can't hide one. */
    @Volatile var refuse: ((InetAddress) -> String?)? = null

    /**
     * Gives another address for one that has a shorter way there. These skip
     * [refuse], so it must only ever answer with the server's own fixed places.
     */
    @Volatile var shortcut: ((HttpUrl) -> HttpUrl?)? = null

    /** Marks what [shortcut] answered with, and only for that place. */
    private class Known(val host: String, val port: Int)

    internal val reroute = Interceptor { chain ->
        val request = chain.request()
        val to = shortcut?.invoke(request.url)
        if (to == null) {
            // [guard] has the last word, but by then something there has already answered, which says that it exists.
            val check = refuse
            val places = if (check == null) emptyList() else runCatching { InetAddress.getAllByName(request.url.host).asList() }.getOrDefault(emptyList())
            places.firstNotNullOfOrNull { check!!(it) }?.let { throw ChatException(it) }
            return@Interceptor chain.proceed(request)
        }
        chain.proceed(request.newBuilder().url(to).tag(Known::class.java, Known(to.host, to.port)).build())
    }

    internal val guard = Interceptor { chain ->
        val request = chain.request()
        val known = request.tag(Known::class.java)
        val check = refuse
        if (check != null && !(known != null && known.host == request.url.host && known.port == request.url.port)) {
            val route = chain.connection()?.route()
            // Through a proxy, only the proxy's address is known here. A server with rules has none.
            route?.socketAddress?.address?.let(check)?.let { throw ChatException(it) }
        }
        chain.proceed(request)
    }
}
