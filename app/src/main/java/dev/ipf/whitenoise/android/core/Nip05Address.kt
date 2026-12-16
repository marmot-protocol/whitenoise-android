package dev.ipf.whitenoise.android.core

import java.util.Locale

/** Converts user-entered root addresses without widening what counts as a published NIP-05 claim. */
internal object Nip05Address {
    private val declared = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private val localDomains = listOf("local", "internal", "home.arpa")

    /** Keeps explicit addresses in their original case and expands a bare host for lookup or publication. */
    fun parse(raw: String): String? {
        val input = raw.trim()
        // A complete Nostr secret can fit in a single DNS label. Never expand it into a lookup.
        return when {
            OutgoingSecretDetector.detect(input) != null -> null
            '@' in input -> input.takeIf(::isDeclared)
            else -> {
                val host = input.removeSuffix(".").lowercase(Locale.ROOT)
                if (isPublicHost(host)) "_@$host" else null
            }
        }
    }

    /** Only an explicit address in received metadata is a claim that the app can verify. */
    fun isDeclared(value: String): Boolean = declared.matches(value)

    /** Hides just the root local part in visible text. The original identifier stays available to verification. */
    fun forDisplay(address: String): String {
        if (!address.startsWith("_@") || !isDeclared(address)) return address
        return address.removePrefix("_@")
    }

    /** Checks syntax without DNS. The resolver still checks addresses before fetching. */
    private fun isPublicHost(host: String): Boolean =
        Lud16Address.isHostnameOnlyDomain(host) &&
            host.substringAfterLast('.').all { it in 'a'..'z' } &&
            localDomains.none { host == it || host.endsWith(".$it") } &&
            !HostSafety.isPrivateOrLoopbackHost(host)
}
