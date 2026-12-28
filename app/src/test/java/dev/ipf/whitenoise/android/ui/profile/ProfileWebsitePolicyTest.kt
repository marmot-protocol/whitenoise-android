package dev.ipf.whitenoise.android.ui.profile

import dev.ipf.whitenoise.android.core.MAX_MARKDOWN_DESTINATION_LENGTH
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Website policy and account-lifetime reads exercise the same functions used by the profile host. */
class ProfileWebsitePolicyTest {
    /** Only the scheme and authority are canonicalized; every destination suffix stays lossless. */
    @Test
    fun acceptsExplicitWebDestinationsWithoutRewritingPathQueryOrFragment() {
        val suffix = "/a%2fb/%25/%E2%9C%93?next=%2F&literal=%2520#part%23one"
        val cases =
            listOf(
                Triple(" HTTP://EXAMPLE.COM$suffix ", "http://example.com$suffix", "http://example.com"),
                Triple(
                    "https://bücher.example:8443$suffix",
                    "https://xn--bcher-kva.example:8443$suffix",
                    "https://xn--bcher-kva.example:8443",
                ),
                Triple(
                    "https://xn--bcher-kva.example/",
                    "https://xn--bcher-kva.example/",
                    "https://xn--bcher-kva.example",
                ),
                Triple("http://127.0.0.1:8080/a", "http://127.0.0.1:8080/a", "http://127.0.0.1:8080"),
                Triple("http://[::1]:8080/a", "http://[::1]:8080/a", "http://[::1]:8080"),
                Triple("https://localhost/a", "https://localhost/a", "https://localhost"),
                Triple("https://example.com:0", "https://example.com:0", "https://example.com:0"),
                Triple("https://example.com:443/a", "https://example.com:443/a", "https://example.com:443"),
                Triple(
                    "HTTPS://BÜCHER.EXAMPLE",
                    "https://xn--bcher-kva.example",
                    "https://xn--bcher-kva.example",
                ),
                Triple("https://example。com", "https://example.com", "https://example.com"),
                Triple("https://example.com/café?q=été#日本", "https://example.com/café?q=été#日本", "https://example.com"),
            )
        cases.forEach { (raw, destination, authority) ->
            val website = sanitizeProfileWebsite(raw)
            assertEquals(raw, ProfileWebsite(destination, authority), website)
            assertEquals(
                "Canonical destination must be stable: $raw",
                website,
                sanitizeProfileWebsite(website?.destination),
            )
        }
    }

    /** Missing values, guessed schemes and malformed or ambiguous authorities never produce an action. */
    @Test
    fun rejectsMissingUnsafeSchemesAndMalformedAuthorities() {
        val rejected =
            listOf(
                null,
                "",
                "   ",
                "example.com",
                "www.example.com",
                "//example.com",
                "/relative",
                "javascript:alert(1)",
                "data:text/html,test",
                "file:///tmp/test",
                "intent://example.com",
                "mailto:person@example.com",
                "nostr:npub1abc",
                "ftp://example.com",
                "https:example.com",
                "https:///path",
                "https://",
                "https://?q=host",
                "https://#host",
                "https://user@example.com",
                "https://@example.com",
                "https://example.com\\other.example",
                "https://xn--.example",
                "https://xn--bad-.example",
                "https://user:pass@example.com",
                "https://example.com\\@other.example",
                "https://example%2ecom",
                "https://example.com%40other.example",
                "https://[::1",
                "https://example.com:",
                "https://example.com:abc",
                "https://example.com:-1",
                "https://example.com:65536",
                "https://example.com/%",
                "https://example.com/%GG",
            )
        rejected.forEach { assertNull("Must reject $it", sanitizeProfileWebsite(it)) }
    }

    /** Controls, whitespace and invisible direction or formatting characters are rejected at every position. */
    @Test
    fun rejectsInvisibleCharactersWithoutSilentlyStrippingThem() {
        val characters =
            listOf(
                '\u0000',
                '\u001f',
                '\u007f',
                '\u0085',
                '\r',
                '\n',
                '\t',
                '\u00a0',
                '\u061c',
                '\u200b',
                '\u200c',
                '\u200d',
                '\u200e',
                '\u200f',
                '\u2028',
                '\u2029',
                '\u202a',
                '\u202e',
                '\u2066',
                '\u2069',
                '\u034f',
                '\u115f',
                '\u2800',
                '\ufe0f',
                '\ud800',
            )
        characters.forEach { character ->
            listOf(
                "${character}https://example.com",
                "https://exa${character}mple.com",
                "https://example.com/$character",
            ).forEach { assertNull("Must reject U+${character.code.toString(16)}", sanitizeProfileWebsite(it)) }
        }
        assertNull(sanitizeProfileWebsite("https://example.com/a b"))
    }

    /** Uses the shared 8192-character link limit, including expansion of an internationalized authority. */
    @Test
    fun acceptsTheSharedBoundaryAndRejectsOversizeWithoutTruncation() {
        assertEquals(8192, MAX_MARKDOWN_DESTINATION_LENGTH)
        val prefix = "https://example.com/"
        val boundary = prefix + "a".repeat(MAX_MARKDOWN_DESTINATION_LENGTH - prefix.length)
        assertEquals(boundary, sanitizeProfileWebsite(boundary)?.destination)
        assertNull(sanitizeProfileWebsite(boundary + "a"))
        val unicodePrefix = "https://bücher.example/"
        val expanding = unicodePrefix + "a".repeat(MAX_MARKDOWN_DESTINATION_LENGTH - unicodePrefix.length)
        assertNull(sanitizeProfileWebsite(expanding))
    }

    /** A current cached read uses the common policy, while failure and unsafe data remove the row. */
    @Test
    fun cachedReadReturnsOnlyCurrentUsableData() =
        runTest {
            val lifetime = StalenessGuard()
            val expected = sanitizeProfileWebsite("https://example.com/path")
            assertEquals(
                expected,
                readPinnedProfileWebsite(lifetime) { current ->
                    assertTrue(current())
                    "https://example.com/path"
                },
            )
            assertNull(readPinnedProfileWebsite(lifetime) { null })
            assertNull(readPinnedProfileWebsite(lifetime) { "javascript:alert(1)" })
            assertNull(readPinnedProfileWebsite(lifetime) { error("Cached read failed") })
        }

    /** The native-dispatch guard becomes false when an account or runtime invalidates a queued read. */
    @Test
    fun invalidatedEpochRejectsLateReadEvenWhenReaderReturnsAWebsite() =
        runTest {
            val lifetime = StalenessGuard()
            val entered = CompletableDeferred<() -> Boolean>()
            val release = CompletableDeferred<Unit>()
            val result =
                async {
                    readPinnedProfileWebsite(lifetime) { current ->
                        entered.complete(current)
                        release.await()
                        "https://old-account.example/"
                    }
                }
            val isCurrent = entered.await()
            assertTrue(isCurrent())
            lifetime.advance()
            assertFalse(isCurrent())
            release.complete(Unit)
            assertNull(result.await())
        }

    /** Cancellation remains cancellation instead of being mistaken for an absent website. */
    @Test
    fun cachedReadPropagatesCancellation() =
        runTest {
            val cancellation = CancellationException("Profile closed")
            var caught: CancellationException? = null
            try {
                readPinnedProfileWebsite(StalenessGuard()) { throw cancellation }
            } catch (failure: CancellationException) {
                caught = failure
            }
            assertSame(cancellation, caught)
        }
}
