package dev.ipf.whitenoise.android.updates

import dev.ipf.whitenoise.android.core.HostSafety
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Strict HTTPS URL policy for Zapstore self-update downloads and redirects.
 *
 * Enforced both when parsing publisher-signed asset events and before every HTTP hop
 * (initial URL and each redirect target), because OkHttp bypasses [okhttp3.Dns.lookup]
 * for literal IP addresses.
 */
object AppSelfUpdateUrlPolicy {
    private const val HTTPS_SCHEME = "https"
    private const val HTTPS_PORT = 443
    private val AUTHORITY_DELIMITERS = charArrayOf('/', '\\', '?', '#')

    /** Parses [rawUrl] only when it satisfies the strict HTTPS, port-443, public-host policy. */
    fun parseTrustedDownloadUrl(rawUrl: String): HttpUrl? {
        if (rawUrl.isBlank() || rawUrl != rawUrl.trim() || hasAuthorityUserInfo(rawUrl)) {
            return null
        }
        return rawUrl.toHttpUrlOrNull()?.takeIf(::isTrustedDownloadUrl)
    }

    /** Returns true when [rawUrl] is a trusted self-update download URL. */
    fun isTrustedDownloadUrl(rawUrl: String): Boolean = parseTrustedDownloadUrl(rawUrl) != null

    /**
     * Resolves a redirect [location] against [currentUrl] and returns the target only if it
     * satisfies the same strict download URL policy.
     */
    fun resolveTrustedRedirectUrl(
        currentUrl: HttpUrl,
        location: String,
    ): HttpUrl? {
        val trimmed = location.trim()
        if (trimmed.isEmpty() || hasAuthorityUserInfo(trimmed)) {
            return null
        }
        return currentUrl.resolve(trimmed)?.takeIf(::isTrustedDownloadUrl)
    }

    /** Returns true when [url] uses HTTPS on port 443, has no userinfo, and targets a non-private host. */
    fun isTrustedDownloadUrl(url: HttpUrl): Boolean =
        isAllowedHttpsPort(url) &&
            hasNoUserInfo(url) &&
            isAllowedHost(url)

    private fun isAllowedHttpsPort(url: HttpUrl): Boolean =
        url.scheme == HTTPS_SCHEME &&
            url.isHttps &&
            url.port == HTTPS_PORT

    private fun hasNoUserInfo(url: HttpUrl): Boolean =
        listOf(
            url.username,
            url.password,
            url.encodedUsername,
            url.encodedPassword,
        ).all(String::isEmpty)

    private fun isAllowedHost(url: HttpUrl): Boolean =
        url.host.isNotBlank() &&
            !HostSafety.isPrivateOrLoopbackHost(url.host)

    /** Rejects empty or populated `user@` authority prefixes (e.g. `https://@host/`) before URL normalization. */
    private fun hasAuthorityUserInfo(urlOrLocation: String): Boolean {
        val authorityStart =
            when {
                urlOrLocation.startsWith("//") -> 2
                else -> {
                    val schemeEnd = urlOrLocation.indexOf("://")
                    if (schemeEnd >= 0) schemeEnd + SCHEME_SEPARATOR_LENGTH else return false
                }
            }
        val delimiterIndex = urlOrLocation.indexOfAny(AUTHORITY_DELIMITERS, startIndex = authorityStart)
        val authorityEnd = if (delimiterIndex < 0) urlOrLocation.length else delimiterIndex
        return '@' in urlOrLocation.substring(authorityStart, authorityEnd)
    }

    private const val SCHEME_SEPARATOR_LENGTH = 3
}
