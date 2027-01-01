package dev.panxo.snap.core

import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException

/** One route per search or metadata operation. Later queries reuse a selected fallback. */
class NyaaHttpRoute(
    private val fallback: Proxy? = null,
    private val openDirect: (URI) -> HttpURLConnection =
        { it.toURL().openConnection() as HttpURLConnection },
    private val openProxy: (URI, Proxy) -> HttpURLConnection =
        { uri, proxy -> uri.toURL().openConnection(proxy) as HttpURLConnection },
    private val directConnectTimeoutMillis: Int = 10_000,
) {
    private var usingFallback = false

    fun <T> execute(
        uri: URI,
        cancelled: () -> Boolean = { false },
        request: (HttpURLConnection) -> T,
    ): T {
        require(uri.scheme == "https" && uri.host == "nyaa.si" &&
            uri.userInfo == null && uri.port == -1 && uri.rawFragment == null)
        if (cancelled()) throw InterruptedIOException("Cancelled")
        if (usingFallback && fallback != null) return withConnection(openProxy(uri, fallback), request)
        try {
            return withConnection(openDirect(uri), request, directConnectTimeoutMillis)
        } catch (error: IOException) {
            val lostConnection = error is UnknownHostException ||
                error is SocketTimeoutException || error is SocketException
            if (!lostConnection || fallback == null || cancelled()) throw error
            usingFallback = true
            return withConnection(openProxy(uri, fallback), request)
        }
    }

    private fun <T> withConnection(
        connection: HttpURLConnection,
        request: (HttpURLConnection) -> T,
        connectTimeoutMillis: Int = 10_000,
    ): T {
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = 10_000
            return request(connection)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        fun parseProxy(value: String): Proxy {
            val endpoint = value.trim()
            val uri = URI(if ("://" in endpoint) endpoint else "http://$endpoint")
            val host = uri.host
            require(uri.scheme == "http" && !host.isNullOrBlank() && uri.port in 1..65535 &&
                uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                uri.rawPath in listOf("", "/"))
            return Proxy(Proxy.Type.HTTP,
                InetSocketAddress.createUnresolved(host.removePrefix("[").removeSuffix("]"), uri.port))
        }
    }
}
