package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cases for the rules proposed for MDK's `clean_tracking_links` (mdk#2790); they move to MDK with the rules. */
class TrackingLinkCleanupTest {
    private fun clean(text: String): String = cleanTrackingLinks(text).text

    @Test
    fun removesGlobalTrackingKeysAndKeepsTheRest() {
        assertEquals(
            "https://example.com/a?id=7&b=%2F#top",
            clean("https://example.com/a?id=7&utm_source=news&fbclid=X1&b=%2F#top"),
        )
        assertEquals("https://example.com/", clean("https://example.com/?gclid=1"))
        assertEquals("http://example.com", clean("http://example.com?utm_medium=a&utm_campaign=b"))
        assertEquals("www.example.com/x?q=a", clean("www.example.com/x?msclkid=1&q=a"))
    }

    @Test
    fun hostKeysApplyOnlyToTheirHosts() {
        assertEquals("https://youtu.be/dQw4w9WgXcQ?t=42", clean("https://youtu.be/dQw4w9WgXcQ?si=abc&t=42"))
        assertEquals(
            "https://www.youtube.com/watch?v=abc",
            clean("https://www.youtube.com/watch?v=abc&si=xyz&feature=shared"),
        )
        assertEquals("https://x.com/user/status/1", clean("https://x.com/user/status/1?s=46&t=AbC"))
        assertEquals(
            "https://mobile.twitter.com/user/status/1",
            clean("https://mobile.twitter.com/user/status/1?s=20"),
        )
        assertEquals("https://www.instagram.com/p/x/", clean("https://www.instagram.com/p/x/?igsh=abc"))
        assertEquals("https://open.spotify.com/track/1", clean("https://open.spotify.com/track/1?si=abc"))
        // The same keys mean something else elsewhere.
        val cases =
            listOf(
                "https://example.com/?si=1&s=2&t=3",
                "www.example.com/go/https://youtu.be/abc?si=1",
                "https://example.com/go/https://youtu.be/abc?si=1",
                "https://notyoutube.com/?si=1",
                "https://youtube.com.evil.example/?si=1",
            )
        for (text in cases) {
            assertEquals(text, clean(text))
        }
    }

    @Test
    fun keysMatchCaseAndPercentEncodingInsensitively() {
        assertEquals(
            "https://example.com/?q=1",
            clean("https://example.com/?UTM_Source=a&utm%5Fmedium=b&FBCLID=c&q=1"),
        )
        assertEquals("HTTPS://YOUTU.BE/x", clean("HTTPS://YOUTU.BE/x?SI=1"))
        // `utm_` is a prefix rule, not a key of its own; near misses stay.
        for (text in listOf("https://example.com/?utm_=1", "https://example.com/?utmsource=1")) {
            assertEquals(text, clean(text))
        }
    }

    @Test
    fun preservesSurroundingTextPunctuationAndMarkdown() {
        assertEquals(
            "Look: https://example.com/. Nice!",
            clean("Look: https://example.com/?utm_source=a. Nice!"),
        )
        assertEquals(
            "[docs](https://example.com/p?x=1) and (https://youtu.be/v)",
            clean("[docs](https://example.com/p?utm_source=a&x=1) and (https://youtu.be/v?si=q)"),
        )
        assertEquals("<https://example.com/>", clean("<https://example.com/?fbclid=1>"))
        assertEquals(
            "é 👋 https://example.com/ä?q=ö 漢字",
            clean("é 👋 https://example.com/ä?utm_source=u&q=ö 漢字"),
        )
        assertEquals("((https://example.com/))).", clean("((https://example.com/?fbclid=1)))."))
        assertEquals(
            "https://en.wikipedia.org/wiki/A_(b)",
            clean("https://en.wikipedia.org/wiki/A_(b)?utm_source=x"),
        )
    }

    @Test
    fun keepsNonAsciiPunctuationAfterALink() {
        assertEquals(
            "「見て https://example.com/watch?v=1。」",
            clean("「見て https://example.com/watch?v=1&utm_source=share。」"),
        )
        assertEquals("“https://youtu.be/abc”", clean("“https://youtu.be/abc?si=xyz”"))
        assertEquals("（https://example.com/）", clean("（https://example.com/?fbclid=IwAR0）"))
        assertEquals("https://x.com/u/status/1… 🔥", clean("https://x.com/u/status/1?s=20… 🔥"))
    }

    @Test
    fun autolinksKeepParenthesesAndBrackets() {
        assertEquals("<https://example.com/>", clean("<https://example.com/?utm_source=a)b>"))
        assertEquals("<https://example.com/?q=[1]> ok", clean("<https://example.com/?q=[1]&utm_source=a)b> ok"))
        val signed = "<https://example.com/?utm_source=a)b&sig=abc>"
        assertEquals(signed, clean(signed))
    }

    @Test
    fun keepsMarkdownAfterALinkOutsideIt() {
        assertEquals(
            "[a](https://example.com/)[b](https://example.org/)",
            clean("[a](https://example.com/?utm_source=x)[b](https://example.org/)"),
        )
        assertEquals(
            "[https://youtu.be/v](https://youtu.be/v)",
            clean("[https://youtu.be/v?si=1](https://youtu.be/v?si=1)"),
        )
        assertEquals(
            "*https://example.com/* and _https://example.com/_",
            clean("*https://example.com/?fbclid=1* and _https://example.com/?gclid=2_"),
        )
    }

    @Test
    fun linkCharactersStayPartOfTheLink() {
        // A trailing `_` belongs to the value unless it closes emphasis.
        assertEquals("<https://example.com/file>", clean("<https://example.com/file?utm_source=x_>"))
        assertEquals("https://example.com/file ok", clean("https://example.com/file?utm_source=x_ ok"))
        assertEquals("<https://example.com/>", clean("<https://example.com/?fbclid=1.>"))
        // Punctuation after a kept parameter is left where it was.
        assertEquals("https://example.com/?q=1.", clean("https://example.com/?utm_source=a&q=1."))
    }

    @Test
    fun reportsEachChangedLinkInOrder() {
        val cleanup =
            cleanTrackingLinks(
                "a https://x.com/u/status/1?s=20 b https://example.com/?q=1 c www.example.com?gclid=2",
            )
        assertEquals(
            listOf(
                CleanedTrackingLink("https://x.com/u/status/1?s=20", "https://x.com/u/status/1"),
                CleanedTrackingLink("www.example.com?gclid=2", "www.example.com"),
            ),
            cleanup.links,
        )
        assertEquals("a https://x.com/u/status/1 b https://example.com/?q=1 c www.example.com", cleanup.text)
    }

    @Test
    fun leavesSignedFragmentOnlyAndNonLinksUnchanged() {
        val cases =
            listOf(
                "https://bucket.s3.amazonaws.com/f?utm_source=a&X-Amz-Signature=abc",
                "https://example.com/f?utm_source=a&sig=abc",
                "https://example.com/#?utm_source=a",
                "ftp://example.com/?utm_source=a",
                "mailto:a@example.com?utm_source=a",
                "xhttps://example.com/?utm_source=a",
                "nothing to see",
                "",
            )
        for (text in cases) {
            val cleanup = cleanTrackingLinks(text)
            assertEquals(text, cleanup.text)
            assertTrue(text, cleanup.links.isEmpty())
        }
    }

    @Test
    fun keepsEmptyAndDuplicateComponentsThatAreNotTracking() {
        assertEquals(
            "https://example.com/?a=1&&a=1&b",
            clean("https://example.com/?a=1&&utm_source=x&a=1&b"),
        )
        assertEquals("https://example.com/", clean("https://example.com/?utm_source=x&"))
        assertEquals("https://example.com/", clean("https://example.com/?utm_source"))
    }

    /** Text typed straight after a link, with no space, is never dropped with a removed last parameter. */
    @Test
    fun keepsTextWrittenStraightAfterALink() {
        val unchanged =
            listOf(
                "请看https://example.com/v?utm_source=x谢谢",
                "見てhttps://example.com/v?id=1&fbclid=abcありがとう",
                "https://example.com/v?utm_source=x감사합니다",
                // A fragment or a later `&` does not prove the text before it belongs to the link.
                "请看https://example.com/v?utm_source=x谢谢#话题#",
                "请看https://a.com/v?utm_source=x，还有https://b.com/i?id=1&color=red",
                // A non-ASCII value may be words that ran on, so it is not removed.
                "https://example.com/?utm_source=ü&q=1",
            )
        for (text in unchanged) {
            val cleanup = cleanTrackingLinks(text)
            assertEquals(text, cleanup.text)
            assertTrue(text, cleanup.links.isEmpty())
        }
        assertEquals("请看https://example.com/v 谢谢", clean("请看https://example.com/v?utm_source=x 谢谢"))
        assertEquals("見てhttps://example.com/v?id=1。", clean("見てhttps://example.com/v?id=1&fbclid=abc。"))
        // Only a removed last parameter can take text with it; earlier ones end at `&`.
        assertEquals("https://example.com/v?id=1谢谢", clean("https://example.com/v?utm_source=x&id=1谢谢"))
    }

    /** Links in inline code and fenced blocks are sent as typed; links outside them are still cleaned. */
    @Test
    fun leavesLinksInCodeUnchanged() {
        val code =
            listOf(
                "`https://example.com/?utm_source=test`",
                "```\ncurl 'https://example.com/?utm_source=test'\n```",
                "~~~\nhttps://youtu.be/v?si=1\n~~~",
            )
        for (text in code) {
            val cleanup = cleanTrackingLinks(text)
            assertEquals(text, cleanup.text)
            assertTrue(text, cleanup.links.isEmpty())
        }
        assertEquals(
            "`https://example.com/?utm_source=a` vs https://example.com/",
            clean("`https://example.com/?utm_source=a` vs https://example.com/?utm_source=a"),
        )
    }

    /** A link whose authority cannot be parsed is left alone; ports and IPv6 literals are fine. */
    @Test
    fun leavesMalformedAuthoritiesUnchanged() {
        val malformed =
            listOf(
                "https://[broken/?utm_source=x",
                "https://example.com:8o/?utm_source=x",
                "https://ex%61mple.com/?utm_source=x",
            )
        for (text in malformed) {
            assertEquals(text, clean(text))
        }
        assertEquals("https://[::1]:8080/a", clean("https://[::1]:8080/a?utm_source=x"))
        assertEquals("https://user@example.com:8443/", clean("https://user@example.com:8443/?fbclid=1"))
        assertEquals("https://भारत.example/", clean("https://भारत.example/?fbclid=1"))
    }

    @Test
    fun isIdempotent() {
        val cases =
            listOf(
                "see https://youtu.be/x?si=a&t=3 and [y](https://example.com/?utm_id=1&q=2#f)",
                "https://example.com/?fbclid_&utm_source=x",
                "https://example.com/?fbclid.&utm_source=x.",
                "https://example.com/?a=1&utm_source=b.",
                "<https://example.com/?utm_source=a)b>",
                "“https://youtu.be/abc?si=xyz”。",
            )
        for (text in cases) {
            val once = clean(text)
            assertEquals(text, once, clean(once))
            assertTrue(text, cleanTrackingLinks(once).links.isEmpty())
        }
    }
}
