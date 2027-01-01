package dev.panxo.snap

import dev.panxo.snap.core.MalPosterPolicy
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Some linked accounts have public artwork but no picture field in users/@me. */
internal object MalProfileArtwork {
    private val avatar = Regex(
        """(?:<div\s+class=["']user-profile["']\s*>\s*<div\s+class=["']user-image(?:\s+[^"']*)?["']\s*>""" +
            """|<div\s+class=["']panel-block panel-profile(?:\s+[^"']*)?["']\s*>)\s*<img\b([^>]{1,2048})>""",
        RegexOption.IGNORE_CASE,
    )
    private val source = Regex("""\s(?:data-)?src=["']([^"']{1,700})["']""", RegexOption.IGNORE_CASE)

    fun extract(html: String): String? {
        val attributes = avatar.find(html)?.groupValues?.get(1) ?: return null
        return source.findAll(attributes).map { it.groupValues[1] }
            .firstOrNull(MalPosterPolicy::acceptsProfilePicture)
    }

    fun publicPicture(name: String): String? {
        require(validMalProfileName(name))
        val segment = URLEncoder.encode(name, "UTF-8")
        val connection = URL("https://myanimelist.net/profile/$segment").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            if (connection.responseCode != 200 || !connection.contentType.orEmpty().startsWith("text/html", true)) {
                throw IOException("MyAnimeList profile unavailable.")
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { input ->
                val prefix = CharArray(96 * 1024)
                var count = 0
                while (count < prefix.size) {
                    val read = input.read(prefix, count, prefix.size - count)
                    if (read < 0) break
                    count += read
                }
                val html = String(prefix, 0, count)
                if (!html.contains("panel-profile") && !html.contains("user-profile")) {
                    throw IOException("MyAnimeList profile card unavailable.")
                }
                extract(html)
            }
        } finally {
            connection.disconnect()
        }
    }
}
