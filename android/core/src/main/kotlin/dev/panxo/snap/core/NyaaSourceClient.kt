package dev.panxo.snap.core

import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import javax.net.ssl.SSLException

/** Outcomes from the official RSS origin. */
enum class NyaaFailureKind {
    INVALID_QUERY, DNS, TLS, TIMEOUT, HTTP_ERROR, REDIRECT, HTML_CHALLENGE,
    MALFORMED_RSS, OVERSIZE, NETWORK, CANCELLED
}

sealed class NyaaFetchResult {
    data class Success(val releases: List<NyaaRelease>, val httpStatus: Int = 200) : NyaaFetchResult()
    data class Empty(val httpStatus: Int = 200) : NyaaFetchResult()
    data class Failure(
        val kind: NyaaFailureKind,
        val httpStatus: Int? = null,
    ) : NyaaFetchResult()
}

/**
 * One bounded, unprivileged Nyaa RSS request. D08 schedules this off the UI thread and
 * compares its request-generation token before publishing results. A caller can cancel
 * while reading; caller is also responsible for discarding any completed stale response.
 */
class NyaaSourceClient(
    private val route: NyaaHttpRoute = NyaaHttpRoute(),
) {
    constructor(open: (URI) -> HttpURLConnection) : this(NyaaHttpRoute(openDirect = open))

    private val htmlOpening = Regex("""^<(?:!doctype\s+html|html|head)(?=[\s/>]|$)""", RegexOption.IGNORE_CASE)

    fun fetch(query: String, cancelled: () -> Boolean = { false }): NyaaFetchResult {
        return fetchRss(cancelled, { NyaaRssAdapter.searchUrl(query) }) { uri ->
            route.execute(uri, cancelled) { readResponse(it, cancelled) }
        }
    }

    /** The phone-side path to Jina Reader for public RSS searches. */
    fun fetchViaReader(query: String, cancelled: () -> Boolean = { false }): NyaaFetchResult =
        fetchViaReader(query, cancelled) { it.toURL().openConnection() as HttpURLConnection }

    fun fetchViaSnapshot(endpoint: URI, query: String, cancelled: () -> Boolean = { false }): NyaaFetchResult =
        fetchViaSnapshot(endpoint, query, cancelled) { it.toURL().openConnection() as HttpURLConnection }

    fun fetchViaSharedReader(endpoint: URI, query: String, cancelled: () -> Boolean = { false }): NyaaFetchResult =
        fetchViaSharedReader(endpoint, query, cancelled) { it.toURL().openConnection() as HttpURLConnection }

    internal fun fetchViaSharedReader(
        endpoint: URI,
        query: String,
        cancelled: () -> Boolean,
        open: (URI) -> HttpURLConnection,
    ): NyaaFetchResult = fetchViaOracle(endpoint, "/api/nyaa/relay", query, cancelled, 15_000, open)

    internal fun fetchViaSnapshot(
        endpoint: URI,
        query: String,
        cancelled: () -> Boolean,
        open: (URI) -> HttpURLConnection,
    ): NyaaFetchResult = fetchViaOracle(endpoint, "/api/nyaa/search", query, cancelled, 3_000, open)

    private fun fetchViaOracle(
        endpoint: URI,
        path: String,
        query: String,
        cancelled: () -> Boolean,
        readTimeoutMs: Int,
        open: (URI) -> HttpURLConnection,
    ): NyaaFetchResult {
        require(endpoint.scheme == "https" && endpoint.host != null && endpoint.userInfo == null &&
            endpoint.rawPath == path && endpoint.rawQuery == null && endpoint.rawFragment == null &&
            (endpoint.port == -1 || endpoint.port == 443))
        return fetchRss(cancelled, {
            val title = query.trim()
            require(title.length in 1..160)
            URI("$endpoint?q=${URLEncoder.encode(title, "UTF-8")}")
        }) { uri ->
            val connection = open(uri)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 3_000
                connection.readTimeout = readTimeoutMs
                readResponse(connection, cancelled)
            } finally {
                connection.disconnect()
            }
        }
    }

    internal fun fetchViaReader(
        query: String,
        cancelled: () -> Boolean,
        open: (URI) -> HttpURLConnection,
    ): NyaaFetchResult =
        fetchRss(cancelled, { NyaaRssAdapter.searchUrl(query) }) { uri ->
            val connection = open(URI("https://r.jina.ai/$uri"))
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("X-Respond-With", "html")
                readResponse(connection, cancelled)
            } finally {
                connection.disconnect()
            }
        }

    private fun fetchRss(
        cancelled: () -> Boolean,
        url: () -> URI,
        request: (URI) -> NyaaFetchResult,
    ): NyaaFetchResult {
        val uri = runCatching(url).getOrElse {
            return NyaaFetchResult.Failure(NyaaFailureKind.INVALID_QUERY)
        }
        if (cancelled()) return NyaaFetchResult.Failure(NyaaFailureKind.CANCELLED)
        return try {
            request(uri)
        } catch (_: UnknownHostException) {
            NyaaFetchResult.Failure(NyaaFailureKind.DNS)
        } catch (_: SSLException) {
            NyaaFetchResult.Failure(NyaaFailureKind.TLS)
        } catch (_: InterruptedIOException) {
            if (cancelled()) NyaaFetchResult.Failure(NyaaFailureKind.CANCELLED)
            else NyaaFetchResult.Failure(NyaaFailureKind.TIMEOUT)
        } catch (_: IOException) {
            NyaaFetchResult.Failure(NyaaFailureKind.NETWORK)
        } catch (_: Exception) {
            NyaaFetchResult.Failure(NyaaFailureKind.NETWORK)
        }
    }

    private fun readResponse(conn: HttpURLConnection, cancelled: () -> Boolean): NyaaFetchResult {
        conn.setRequestProperty("User-Agent", "SNAP/1.0")
        conn.setRequestProperty("Accept", "application/rss+xml, application/xml, text/xml")
        val status = conn.responseCode
        if (cancelled()) return NyaaFetchResult.Failure(NyaaFailureKind.CANCELLED)
        if (status in 300..399) return NyaaFetchResult.Failure(NyaaFailureKind.REDIRECT, status)
        if (status != 200) return NyaaFetchResult.Failure(NyaaFailureKind.HTTP_ERROR, status)
        if (conn.contentType.orEmpty().contains("text/html", ignoreCase = true)) {
            return NyaaFetchResult.Failure(NyaaFailureKind.HTML_CHALLENGE, status)
        }
        val bytes = conn.inputStream.use { bounded(it, cancelled) }
        if (cancelled()) return NyaaFetchResult.Failure(NyaaFailureKind.CANCELLED)
        if (bytes == null) return NyaaFetchResult.Failure(NyaaFailureKind.OVERSIZE)
        val xml = bytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (htmlOpening.containsMatchIn(xml)) {
            return NyaaFetchResult.Failure(NyaaFailureKind.HTML_CHALLENGE, status)
        }
        val releases = try {
            NyaaRssAdapter.parse(xml)
        } catch (_: Exception) {
            return NyaaFetchResult.Failure(NyaaFailureKind.MALFORMED_RSS, status)
        }
        return if (releases.isEmpty()) NyaaFetchResult.Empty(status)
        else NyaaFetchResult.Success(releases, status)
    }

    private fun bounded(input: InputStream, cancelled: () -> Boolean): ByteArray? {
        val limit = 2_000_000
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            if (cancelled()) throw InterruptedIOException("Cancelled")
            val n = input.read(buffer)
            if (n == -1) break
            if (out.size() + n > limit) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}


/** Actionable labels for D08's retry UI; no raw headers, IPs or URLs. */
fun NyaaFetchResult.userMessage(): String = when (this) {
    is NyaaFetchResult.Success -> "Source results loaded; file identity still unverified."
    is NyaaFetchResult.Empty -> "No releases returned. Try another title or retry."
    is NyaaFetchResult.Failure -> when (kind) {
        NyaaFailureKind.INVALID_QUERY -> "Enter an anime title to search."
        NyaaFailureKind.DNS -> "Cannot resolve the source provider. Check DNS or connection and retry."
        NyaaFailureKind.TLS -> "Secure connection to the source provider failed. Retry later."
        NyaaFailureKind.TIMEOUT -> "Nyaa did not respond before the search timed out."
        NyaaFailureKind.HTTP_ERROR -> when (httpStatus) {
            401, 403 -> "Source provider refused this request (HTTP " + httpStatus + "). Retry later."
            407 -> "The proxy requires authentication. Choose a proxy that accepts this device."
            429 -> "Source provider is rate-limiting requests (HTTP 429). Retry later."
            451 -> "This connection returned an access restriction for Nyaa (HTTP 451)."
            500, 502, 503, 504 -> "Source provider is temporarily unavailable (HTTP " + httpStatus + "). Retry later."
            else -> "Source provider returned HTTP " + (httpStatus?.toString() ?: "error") + ". Retry."
        }
        NyaaFailureKind.REDIRECT -> "Source provider redirected unexpectedly; request stopped safely."
        NyaaFailureKind.HTML_CHALLENGE -> "Source provider served an HTML challenge instead of RSS. Retry later."
        NyaaFailureKind.MALFORMED_RSS -> "Source provider returned unreadable RSS. Retry later."
        NyaaFailureKind.OVERSIZE -> "Source provider response exceeded SNAP's safe size limit."
        NyaaFailureKind.NETWORK -> "Source connection failed. Check your network and retry."
        NyaaFailureKind.CANCELLED -> "Search cancelled."
    }
}
