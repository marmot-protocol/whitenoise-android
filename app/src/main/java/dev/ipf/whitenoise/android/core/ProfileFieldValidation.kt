package dev.ipf.whitenoise.android.core

/**
 * Client-side format checks for the editable profile fields, so the edit
 * screen can flag malformed input and refuse to publish it rather than
 * pushing junk (or an SSRF-prone avatar URL) to relays. Every field is
 * optional, so a blank value is always acceptable. See issue #69.
 */
object ProfileFieldValidation {
    /** True when [raw] is blank or a safe user-supplied HTTPS image URL. */
    fun isAcceptablePictureUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.isEmpty() || ProfileSanitizer.androidOwnedHttpsImageUrl(trimmed) != null
    }

    /** True when [raw] is blank, a NIP-05 identifier or a bare root domain. */
    fun isAcceptableNip05(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.isEmpty() || Nip05Address.parse(trimmed) != null
    }

    /** True when [raw] is blank or a well-formed `user@domain` Lightning (lud16) address. */
    fun isAcceptableLud16(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.isEmpty() || Lud16Address.parse(trimmed) != null
    }
}
