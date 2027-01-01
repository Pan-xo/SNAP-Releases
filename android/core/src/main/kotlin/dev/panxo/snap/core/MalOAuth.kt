package dev.panxo.snap.core

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

data class MalAuthorizationRequest(
    val url: URI,
    val codeVerifier: String,
    val state: String,
)

sealed class MalRedirectResult {
    data class Authorized(val authorizationCode: String) : MalRedirectResult()
    data class Denied(val reason: String) : MalRedirectResult()
}

/**
 * MyAnimeList's OAuth PKCE authorization builder.
 *
 * MAL supports the "plain" challenge method. Generate a fresh, unpredictable
 * verifier on every attempt. Never send it, the authorization code, or MAL
 * access/refresh tokens to the SNAP community service.
 */
class MalOAuth(
    private val clientId: String,
    private val redirectUri: String,
    private val random: SecureRandom = SecureRandom(),
) {
    fun begin(): MalAuthorizationRequest {
        require(clientId.isNotBlank()) { "MAL Client ID is required" }
        require(redirectUri.isNotBlank()) { "Registered redirect URI is required" }

        val verifier = randomUrlSafe(48)
        val state = randomUrlSafe(24)
        val params = listOf(
            "response_type" to "code",
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "code_challenge" to verifier,
            "code_challenge_method" to "plain",
            "state" to state,
        ).joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }

        return MalAuthorizationRequest(
            url = URI("https://myanimelist.net/v1/oauth2/authorize?$params"),
            codeVerifier = verifier,
            state = state,
        )
    }

    fun verifyRedirect(expectedState: String, callback: URI): MalRedirectResult {
        val expectedUri = URI(redirectUri)
        if (expectedState.isBlank()) return MalRedirectResult.Denied("Missing OAuth state")
        if (callback.userInfo != null || callback.port != expectedUri.port || callback.fragment != null || callback.scheme != expectedUri.scheme ||
            callback.host != expectedUri.host ||
            callback.path.orEmpty() != expectedUri.path.orEmpty()
        ) {
            return MalRedirectResult.Denied("Unexpected redirect URI")
        }

        val pairs = try {
            callback.rawQuery.orEmpty().split("&").filter { it.contains("=") }.map { part ->
                val split = part.indexOf('=')
                decode(part.substring(0, split)) to decode(part.substring(split + 1))
            }
        } catch (_: IllegalArgumentException) { return MalRedirectResult.Denied("Malformed callback") }
        if (pairs.map { it.first }.distinct().size != pairs.size) return MalRedirectResult.Denied("Duplicate OAuth parameters")
        val parameters = pairs.toMap()
        val returnedState = parameters["state"].orEmpty()
        if (!MessageDigest.isEqual(
                expectedState.toByteArray(StandardCharsets.UTF_8),
                returnedState.toByteArray(StandardCharsets.UTF_8),
            )
        ) {
            return MalRedirectResult.Denied("OAuth state mismatch")
        }
        val error = parameters["error"]
        if (error != null) return MalRedirectResult.Denied(error.take(100))
        val code = parameters["code"].orEmpty()
        if (code.isBlank()) return MalRedirectResult.Denied("Missing authorization code")
        return MalRedirectResult.Authorized(code)
    }

    private fun randomUrlSafe(bytes: Int): String {
        val data = ByteArray(bytes).also(random::nextBytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    }

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun decode(value: String) = URLDecoder.decode(value, "UTF-8")
}
