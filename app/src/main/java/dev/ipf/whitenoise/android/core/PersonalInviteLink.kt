package dev.ipf.whitenoise.android.core

internal object PersonalInviteLink {
    private const val LANDING_URL = "https://www.whitenoise.chat/invite"
    private const val INVITE_PREFIX = "$LANDING_URL#"

    // The browser receives the public key as a fragment, outside the HTTP request.
    fun url(npub: String): String? = npub.takeIf(::isCanonicalNpub)?.let { "$INVITE_PREFIX$it" }

    fun isInviteUrl(raw: String): Boolean = raw == LANDING_URL || raw.startsWith(INVITE_PREFIX)

    fun npub(raw: String): String? =
        raw
            .takeIf { it.startsWith(INVITE_PREFIX) }
            ?.substring(INVITE_PREFIX.length)
            ?.takeIf(::isCanonicalNpub)
}
