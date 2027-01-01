package dev.panxo.snap.core

import java.net.URI
import java.util.Locale

/** Fail-closed same-origin policy for bearer-authenticated MAL list pagination. */
object MalListPagePolicy {
    private val allowedKeys = setOf("limit", "offset", "fields")
    fun safeUrl(raw: String): String? = runCatching {
        if (raw.length !in 40..2048) return null
        val uri = URI(raw)
        if (!uri.scheme.equals("https", true) ||
            uri.host?.lowercase(Locale.ROOT) != "api.myanimelist.net" ||
            uri.port != -1 || uri.userInfo != null || uri.fragment != null ||
            uri.path != "/v2/users/@me/animelist") return null
        val params = uri.rawQuery?.split('&')?.map {
            val parts = it.split('=', limit = 2)
            if (parts.size != 2 || parts[0] !in allowedKeys) return null
            parts[0] to parts[1]
        } ?: return null
        if (params.isEmpty() || params.map { it.first }.distinct().size != params.size)
            return null
        if (params.any { (key, value) ->
                when (key) {
                    "limit" -> value != "100"
                    "offset" -> value.toLongOrNull()?.let { it < 0 || it > 10_000_000 } ?: true
                    "fields" -> value.replace("%2C", ",", ignoreCase = true) !in
                        setOf("list_status", "list_status,num_episodes", "num_episodes,list_status")
                    else -> true
                }
            }) return null
        uri.toASCIIString()
    }.getOrNull()
}
