package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.core.DEFAULT_SAFE_HTTPS_USER_AGENT
import dev.ipf.whitenoise.android.media.GIPHY_USER_AGENT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for Issue #5398 outbound HTTP `User-Agent` uniformity and untrusted external URI
 * `Intent.CATEGORY_BROWSABLE` confinement across production Kotlin sources.
 */
class NetworkAndExternalIntentPrivacyCoverageTest {
    /**
     * `SafeHttpsGet` applies a uniform generic `User-Agent` so callers never emit Android's device-fingerprinting
     * `Dalvik/...` header, and no main Kotlin source declares an app-identifying `WhiteNoise` or `Dalvik` User-Agent.
     */
    @Test
    fun outboundHttpRequestsUseUniformGenericUserAgent() {
        assertEquals("Mozilla/5.0", DEFAULT_SAFE_HTTPS_USER_AGENT)
        assertEquals(DEFAULT_SAFE_HTTPS_USER_AGENT, GIPHY_USER_AGENT)

        val safeHttpsGet = mainSource("core/SafeHttpsGet.kt")
        val pinnedConnection = safeHttpsGet.functionBody("pinnedConnection")
        assertTrue(
            "SafeHttpsGet.pinnedConnection must delegate headers through applyPinnedRequestHeaders",
            "applyPinnedRequestHeaders(host, requestHeaders)" in pinnedConnection,
        )

        val safeHttpsHeaders = mainSource("core/SafeHttpsHeaders.kt")
        val applyHeaders = safeHttpsHeaders.functionBody("applyPinnedRequestHeaders")
        assertTrue(
            "applyPinnedRequestHeaders must supply DEFAULT_SAFE_HTTPS_USER_AGENT",
            "setRequestProperty(\"User-Agent\", DEFAULT_SAFE_HTTPS_USER_AGENT)" in applyHeaders,
        )

        val giphySearch = mainSource("media/GiphySearchClient.kt")
        assertTrue(
            "GiphySearchClient must derive GIPHY_USER_AGENT from DEFAULT_SAFE_HTTPS_USER_AGENT",
            "GIPHY_USER_AGENT = DEFAULT_SAFE_HTTPS_USER_AGENT" in giphySearch,
        )

        val offenders =
            mainKotlinFiles().mapNotNull { file ->
                val text = file.readText()
                val hit =
                    IDENTIFYING_USER_AGENT_LITERAL.find(text)
                        ?: IDENTIFYING_USER_AGENT_CONST.find(text)
                hit?.let { "${file.relativeTo(mainSourceFile()).invariantSeparatorsPath}: ${it.value}" }
            }
        assertTrue(
            "Main sources must not emit app-identifying or Dalvik User-Agent headers: $offenders",
            offenders.isEmpty(),
        )
    }

    /**
     * Every message-originated external URI `ACTION_VIEW` handoff (`https:`/`http:`/`mailto:` markdown links,
     * `nostr:` event references, and OpenStreetMap HTTPS fallbacks) adds `Intent.CATEGORY_BROWSABLE`.
     */
    @Test
    fun messageOriginatedExternalViewIntentsDeclareCategoryBrowsable() {
        val markdownOpen = mainSource("ui/MarkdownLinkPolicy.kt").functionBody("openMarkdownLink")
        assertTrue("CATEGORY_BROWSABLE" in markdownOpen)

        val nostrOpen = mainSource("ui/conversation/nostr/NostrEventExternalOpen.kt").functionBody("openNostrEvent")
        assertTrue("Intent.CATEGORY_BROWSABLE" in nostrOpen)

        val locationSource = mainSource("ui/conversation/share/LocationOpenIntent.kt")
        val locationFallback = locationSource.functionBody("buildLocationWebFallbackIntent")
        assertTrue("Intent.CATEGORY_BROWSABLE" in locationFallback)
        val locationGeo = locationSource.functionBody("buildLocationGeoIntent")
        assertFalse("geo: intent stays without CATEGORY_BROWSABLE", "CATEGORY_BROWSABLE" in locationGeo)
    }

    private companion object {
        val IDENTIFYING_USER_AGENT_LITERAL =
            Regex(
                """User-Agent"\s*(?:to|,)\s*"[^"]*(?:WhiteNoise|Dalvik)[^"]*"""",
                RegexOption.IGNORE_CASE,
            )
        val IDENTIFYING_USER_AGENT_CONST =
            Regex(
                """USER_AGENT\s*=\s*"[^"]*(?:WhiteNoise|Dalvik)[^"]*"""",
                RegexOption.IGNORE_CASE,
            )
    }
}
