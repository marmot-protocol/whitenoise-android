package dev.ipf.whitenoise.android.core

internal object PersonalInviteLink {
    private const val LANDING_URL = "https://www.whitenoise.chat/invite"
    private const val INVITE_PREFIX = "$LANDING_URL#"
    private const val APP_LINK_PREFIX = "whitenoise://profile/"
    private const val APP_LINK_PARAMETER = "from=invite"
    private const val APP_LINK_MARKER = "?$APP_LINK_PARAMETER"

    // The browser receives the public key as a fragment, outside the HTTP request.
    fun url(npub: String): String? = npub.takeIf(::isCanonicalNpub)?.let { "$INVITE_PREFIX$it" }

    fun isInviteUrl(raw: String): Boolean {
        val url = normalized(raw)
        return url == LANDING_URL || url.startsWith(INVITE_PREFIX) || isBrowserFallback(url)
    }

    fun npub(raw: String): String? {
        val url = normalized(raw)
        val key =
            when {
                url.startsWith(INVITE_PREFIX) -> url.substring(INVITE_PREFIX.length)
                // Still opens the profile on older installs, which ignore the marker.
                url.startsWith(APP_LINK_PREFIX) && url.endsWith(APP_LINK_MARKER) ->
                    url.removePrefix(APP_LINK_PREFIX).removeSuffix(APP_LINK_MARKER)
                else -> return null
            }
        return key.takeIf(::isCanonicalNpub)
    }

    // Android App Links also deliver HTTP taps. Resolve them locally just like HTTPS and emit only HTTPS links.
    private fun normalized(raw: String): String {
        val url = raw.trim()
        return if (url.startsWith("http://")) "https://${url.removePrefix("http://")}" else url
    }

    private fun isBrowserFallback(url: String): Boolean {
        if (!url.startsWith(APP_LINK_PREFIX)) return false
        val query = url.substringBefore('#').substringAfter('?', "")
        return query.splitToSequence('&').any { it == APP_LINK_PARAMETER }
    }
}
