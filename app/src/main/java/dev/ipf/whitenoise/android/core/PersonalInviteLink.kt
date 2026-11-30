package dev.ipf.whitenoise.android.core

internal object PersonalInviteLink {
    private const val LANDING_URL = "https://www.whitenoise.chat/invite"
    private const val INVITE_PREFIX = "$LANDING_URL#"
    private const val APP_LINK_PREFIX = "whitenoise://profile/"
    private const val APP_LINK_MARKER = "?from=invite"

    // The browser receives the public key as a fragment, outside the HTTP request.
    fun url(npub: String): String? = npub.takeIf(::isCanonicalNpub)?.let { "$INVITE_PREFIX$it" }

    fun isInviteUrl(raw: String): Boolean {
        val url = raw.trim()
        return url == LANDING_URL || url.startsWith(INVITE_PREFIX) || isBrowserFallback(url)
    }

    fun npub(raw: String): String? {
        val url = raw.trim()
        val key =
            when {
                url.startsWith(INVITE_PREFIX) -> url.substring(INVITE_PREFIX.length)
                // Still opens the profile on older installs, which ignore the marker.
                isBrowserFallback(url) -> url.removePrefix(APP_LINK_PREFIX).removeSuffix(APP_LINK_MARKER)
                else -> return null
            }
        return key.takeIf(::isCanonicalNpub)
    }

    private fun isBrowserFallback(url: String): Boolean = url.startsWith(APP_LINK_PREFIX) && url.endsWith(APP_LINK_MARKER)
}
