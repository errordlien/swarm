package app.swarm.core

import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** What every connection in Swarm starts from, except the link between devices, which does its own encryption. */
internal val baseHttp: OkHttpClient by lazy {
    try {
        OkHttpClient.Builder().postQuantum()
    } catch (e: Exception) {
        OkHttpClient.Builder()
    } catch (e: LinkageError) {
        // No native library for this device.
        OkHttpClient.Builder()
    }.addInterceptor(Outbound.reroute).addNetworkInterceptor(Outbound.guard).build()
}

/**
 * Offers post-quantum key exchange (X25519MLKEM768), so traffic recorded today
 * can't be decrypted by a later quantum computer. Neither Android 17 nor Java
 * 21 has it, but Conscrypt does. Servers without it get the same X25519 as
 * before. Certificates are still checked by the platform. Nectar does the same.
 *
 * [trusted] is for tests; null means the platform's certificate authorities.
 */
internal fun OkHttpClient.Builder.postQuantum(trusted: KeyStore? = null): OkHttpClient.Builder {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(trusted)
    val platform = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    // Android's is made for Conscrypt already.
    val trust = if (platform is X509ExtendedTrustManager && platform.javaClass.name.startsWith("sun.security.ssl.")) JavaTrustManager(platform) else platform
    val context = SSLContext.getInstance("TLS", Conscrypt.newProvider())
    context.init(null, arrayOf(trust), null)
    return sslSocketFactory(context.socketFactory, trust)
}

/**
 * Java's trust manager, for use by Conscrypt. TLS 1.3 no longer names a key
 * exchange with the certificate: Conscrypt then says "GENERIC" and Java says
 * "UNKNOWN", and Java refuses any word it doesn't know. This only translates
 * that word. [java] still does every check.
 */
private class JavaTrustManager(private val java: X509ExtendedTrustManager) : X509ExtendedTrustManager() {
    private fun translate(authType: String) = if (authType == "GENERIC") "UNKNOWN" else authType

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = java.checkServerTrusted(chain, translate(authType))
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = java.checkServerTrusted(chain, translate(authType), socket)
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = java.checkServerTrusted(chain, translate(authType), engine)
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = java.checkClientTrusted(chain, authType)
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket) = java.checkClientTrusted(chain, authType, socket)
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine) = java.checkClientTrusted(chain, authType, engine)
    override fun getAcceptedIssuers(): Array<X509Certificate> = java.acceptedIssuers
}
