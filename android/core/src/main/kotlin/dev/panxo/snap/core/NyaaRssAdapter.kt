package dev.panxo.snap.core

import java.io.StringReader
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

data class NyaaRelease(
    val title: String,
    val infoHash: String?,
    val seeders: Int?,
    val listingUrl: URI?,
    val torrentUrl: URI? = null,
    val publishedAt: Instant? = null,
)

/**
 * Read-only release discovery. Search results remain untrusted until resolved
 * to actual torrent files, mapped to MAL episodes, and approved by users.
 */
object NyaaRssAdapter {
    private const val MAX_RSS_CHARACTERS = 2_000_000
    private const val MAX_RESULTS = 200
    private val hashPattern = Regex("[0-9a-fA-F]{40}")

    fun searchUrl(query: String): URI {
        val trimmed = query.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 160) {
            "Search terms must contain 1-160 characters"
        }
        val encoded = URLEncoder.encode(trimmed, "UTF-8")
        return URI("https://nyaa.si/?page=rss&c=1_2&f=0&q=$encoded")
    }

    fun parse(xml: String): List<NyaaRelease> {
        require(xml.length <= MAX_RSS_CHARACTERS) { "RSS feed exceeds size limit" }
        // Android XML implementations support different feature names. Reject
        // all declarations before parsing; none are needed by a Nyaa RSS feed.
        require(!Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(xml)) {
            "DTD and entity declarations are not permitted"
        }

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { isXIncludeAware = false }
            isExpandEntityReferences = false
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }

        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw IllegalArgumentException("External entities disabled") }
        val document = builder.parse(InputSource(StringReader(xml)))
        // A challenge/maintenance XML page is not an empty RSS result.
        val root = document.documentElement
        require(root != null && root.nodeName == "rss" &&
            root.getElementsByTagName("channel").length > 0) {
            "Response is not an RSS channel"
        }
        val items = root.getElementsByTagName("item")
        val releases = ArrayList<NyaaRelease>(minOf(items.length, MAX_RESULTS))
        for (i in 0 until minOf(items.length, MAX_RESULTS)) {
            val element = items.item(i) as? Element ?: continue
            val title = element.firstTagText("title")?.take(300)?.trim().orEmpty()
            if (title.isBlank()) continue

            val hash = element.firstTagText("infoHash")
                ?.trim()
                ?.takeIf { hashPattern.matches(it) }
                ?.lowercase()
            val seeders = element.firstTagText("seeders")
                ?.toIntOrNull()
                ?.takeIf { it >= 0 }
            val listingUrl = element.firstTagText("link")
                ?.let { raw -> runCatching { URI(raw.trim()) }.getOrNull() }
                ?.takeIf { it.scheme == "https" && it.host == "nyaa.si" &&
                    it.userInfo == null && it.port == -1 &&
                    it.rawQuery == null && it.rawFragment == null &&
                    Regex("/(?:view|download)/[0-9]+(?:\\.torrent)?").matches(it.path) }

            val torrentUrl = listingUrl?.let {
                val id = Regex("/(?:view|download)/([0-9]+)(?:\\.torrent)?").matchEntire(it.path)
                    ?.groupValues?.get(1)
                id?.let { URI("https://nyaa.si/download/$it.torrent") }
            }

            val publishedAt = element.firstTagText("pubDate")?.trim()?.let {
                runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
            }
            releases.add(NyaaRelease(title, hash, seeders, listingUrl, torrentUrl, publishedAt))
        }
        return releases
    }

    private fun Element.firstTagText(localName: String): String? {
        val matches = getElementsByTagNameNS("*", localName)
        if (matches.length == 0) return null
        val node: Node = matches.item(0)
        return node.textContent
    }
}

