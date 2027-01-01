package dev.panxo.snap.core

import java.net.URI
import java.util.Locale

/** Allow only official MAL artwork origins and paths. */
object MalPosterPolicy {
    private val hosts = setOf(
        "api-cdn.myanimelist.net",
        "cdn.myanimelist.net",
        "myanimelist.net",
    )

    private val profileImage = Regex("/images/userimages/[0-9]{1,20}\\.(?:jpe?g|png|gif|webp)", RegexOption.IGNORE_CASE)
    private val imageVersion = Regex("t=[0-9]{1,20}")
    private val signedProfileImage = Regex(
        "/s/common/userimages/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}_[1-9][0-9]{0,3}w",
        RegexOption.IGNORE_CASE,
    )
    private val imageSignature = Regex("s=[a-fA-F0-9]{32}")

    fun accepts(value: String): Boolean = onMalOrigin(value) { uri ->
        uri.query == null && uri.path?.startsWith("/images/anime/") == true
    }

    fun acceptsCharacter(value: String): Boolean = onMalOrigin(value) { uri ->
        uri.query == null && uri.path?.matches(Regex("/images/characters/[0-9]+/[0-9]+\\.(?:jpg|jpeg|png|webp)")) == true
    }

    fun acceptsProfilePicture(value: String): Boolean = onMalOrigin(value) { uri ->
        val path = uri.rawPath.orEmpty()
        when {
            profileImage.matches(path) -> uri.rawQuery?.matches(imageVersion) != false
            signedProfileImage.matches(path) -> imageSignature.matches(uri.rawQuery.orEmpty())
            else -> false
        }
    }

    private fun onMalOrigin(value: String, allowedPath: (URI) -> Boolean): Boolean = runCatching {
        if (value.length !in 12..700) return false
        val uri = URI(value)
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.host?.lowercase(Locale.ROOT) in hosts &&
            uri.userInfo == null && uri.port == -1 &&
            uri.fragment == null && allowedPath(uri)
    }.getOrDefault(false)
}
