package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.APP
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.CONTACT
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.DANGEROUS
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.NOSTR
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.RELATIVE
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.SENSITIVE
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.UNKNOWN
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi.WEB
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import dev.ipf.whitenoise.android.ui.conversation.messages.publicJpegPreviewUrls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MDK labels every link, image and autolink destination but blocks nothing, so the renderer must enforce the label
 * alongside its own scheme allowlist. These cases pin the contract: a destination is tappable or fetchable only when
 * MDK's label and the app's parsed scheme name the same family.
 */
class MarkdownLinkClassificationTest {
    private val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)
    private val linkStyle = SpanStyle(textDecoration = TextDecoration.Underline)

    private fun build(inline: MarkdownInlineFfi): AnnotatedString {
        val inlines = listOf(inline)
        return markdownInlinesToAnnotatedString(inlines, codeStyle, linkStyle)
    }

    private fun AnnotatedString.links() = getLinkAnnotations(0, length)

    private fun link(
        dest: String,
        classification: MarkdownLinkDestinationKindFfi,
        label: String = "label",
    ) = MarkdownInlineFfi.Link(dest, null, listOf(MarkdownInlineFfi.Text(label)), classification)

    private fun image(
        dest: String,
        classification: MarkdownLinkDestinationKindFfi,
    ) = MarkdownInlineFfi.Image(dest, null, listOf(MarkdownInlineFfi.Text("alt")), classification)

    private fun autolink(
        url: String,
        classification: MarkdownLinkDestinationKindFfi,
        kind: MarkdownAutolinkKindFfi = MarkdownAutolinkKindFfi.URI,
    ) = MarkdownInlineFfi.Autolink(url, kind, classification)

    /** The Primal worm's note: a script URL wearing an embed host is inert whatever label it carries. */
    @Test fun scriptDestinationWearingAnEmbedHostIsNeverTappable() {
        val payload = "javascript:fetch(1)//HTTPs://player.twitch.tv/abc"
        for (classification in MarkdownLinkDestinationKindFfi.entries) {
            assertTrue("$classification link", build(link(payload, classification)).links().isEmpty())
            assertTrue("$classification image", build(image(payload, classification)).links().isEmpty())
            assertTrue("$classification autolink", build(autolink(payload, classification)).links().isEmpty())
        }
    }

    /** An allowlisted web destination stays inert unless MDK also labels it `Web`. */
    @Test fun webDestinationNeedsTheWebLabel() {
        val dest = "https://example.com/page"
        assertEquals(1, build(link(dest, WEB)).links().size)
        assertEquals(1, build(image(dest, WEB)).links().size)
        assertEquals(1, build(autolink(dest, WEB)).links().size)
        for (other in MarkdownLinkDestinationKindFfi.entries - WEB) {
            assertTrue("$other link", build(link(dest, other)).links().isEmpty())
            assertTrue("$other image", build(image(dest, other)).links().isEmpty())
            assertTrue("$other autolink", build(autolink(dest, other)).links().isEmpty())
        }
    }

    /** A sensitive label wins even over a destination the allowlist would open, and keeps its text visible. */
    @Test fun sensitiveDestinationStaysVisibleButInert() {
        val annotated = build(autolink("https://example.com/#nsec1qqqqqq", SENSITIVE))
        assertEquals("https://example.com/#nsec1qqqqqq", annotated.text)
        assertTrue(annotated.links().isEmpty())
    }

    /** mailto needs `Contact`; email autolinks MDK labels `Contact` keep opening through mailto. */
    @Test fun mailtoNeedsTheContactLabel() {
        assertEquals(1, build(link("mailto:a@example.com", CONTACT)).links().size)
        assertTrue(build(link("mailto:a@example.com", WEB)).links().isEmpty())
        val email = build(autolink("a@example.com", CONTACT, MarkdownAutolinkKindFfi.EMAIL)).links().single()
        assertEquals("mailto:a@example.com", (email.item as LinkAnnotation.Url).url)
        assertTrue(build(autolink("a@example.com", WEB, MarkdownAutolinkKindFfi.EMAIL)).links().isEmpty())
    }

    /** A bare `www.` autolink, which MDK labels `Web`, keeps opening over https. */
    @Test fun wwwAutolinkKeepsOpening() {
        val www = build(autolink("www.example.com", WEB, MarkdownAutolinkKindFfi.WWW)).links().single()
        assertEquals("https://www.example.com", (www.item as LinkAnnotation.Url).url)
    }

    /**
     * The app's own chat and profile links open in-app under `App`, or `Unknown` for a flavor scheme MDK does not
     * know. Every other label, including `Web`, leaves them inert.
     */
    @Test fun inAppLinksNeedAnAppOrUnknownLabel() {
        val chat = "marmot://chat/00112233aabbccdd"
        val devChat = "whitenoise-dev://chat/00112233aabbccdd"
        for (accepted in listOf(APP, UNKNOWN)) {
            val tag = (build(autolink(chat, accepted)).links().single().item as LinkAnnotation.Clickable).tag
            assertEquals(APP_LINK_TAG_PREFIX + "marmot://chat/00112233aabbccdd", tag)
            assertEquals(1, build(link(devChat, accepted)).links().size)
        }
        for (refused in listOf(WEB, CONTACT, NOSTR, RELATIVE, DANGEROUS, SENSITIVE)) {
            assertTrue("$refused autolink", build(autolink(chat, refused)).links().isEmpty())
            assertTrue("$refused link", build(link(chat, refused)).links().isEmpty())
        }
    }

    /** The label check is per family, so a destination with no allowlisted scheme is never admitted by its label. */
    @Test fun classificationAloneNeverAdmitsAnUnlistedScheme() {
        for (dest in listOf("tel:+15551234567", "nostr:npub1abc", "/relative", "ftp://example.com", "intent://x")) {
            for (classification in MarkdownLinkDestinationKindFfi.entries) {
                assertFalse("$dest $classification", markdownDestinationClassificationAllows(classification, dest))
            }
        }
    }

    /** Fetch and list consumers read a destination only when MDK labels it `Web`. */
    @Test fun webDestinationHelperReadsOnlyWebLabels() {
        val dest = "https://example.com/a.jpg"
        assertEquals(dest, link(dest, WEB).webDestinationOrNull())
        assertEquals(dest, image(dest, WEB).webDestinationOrNull())
        assertEquals(dest, autolink(dest, WEB).webDestinationOrNull())
        for (other in MarkdownLinkDestinationKindFfi.entries - WEB) {
            assertNull(link(dest, other).webDestinationOrNull())
            assertNull(image(dest, other).webDestinationOrNull())
            assertNull(autolink(dest, other).webDestinationOrNull())
        }
        assertNull(MarkdownInlineFfi.Text(dest).webDestinationOrNull())
    }

    /** An automatic JPEG preview never fetches a destination MDK did not label `Web`. */
    @Test fun jpegPreviewsFetchOnlyWebLabelledDestinations() {
        val url = "https://blossom.example/" + "a".repeat(64) + ".jpg"

        fun document(inline: MarkdownInlineFfi) =
            MarkdownDocumentFfi(
                truncated = false,
                blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(inline))),
                blankLinesBefore = ByteArray(0),
            )
        assertEquals(listOf(url), publicJpegPreviewUrls(document(image(url, WEB))))
        for (other in MarkdownLinkDestinationKindFfi.entries - WEB) {
            assertTrue("$other image", publicJpegPreviewUrls(document(image(url, other))).isEmpty())
            assertTrue("$other autolink", publicJpegPreviewUrls(document(autolink(url, other))).isEmpty())
        }
    }
}
