package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkConfirmationReasonFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkDisplayHostFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Native routing overrides the source value, including a URL that Android would otherwise allow. */
class MarkdownLinkVerdictTest {
    private val web = MarkdownLinkDestinationKindFfi.WEB
    private val source = "https://example.com/typed"
    private val canonical = "https://example.com/canonical"

    /** Builds real annotations with a listener, as on a conversation row. */
    private fun render(inline: MarkdownInlineFfi) =
        markdownInlinesToAnnotatedString(
            listOf(inline),
            SpanStyle(),
            SpanStyle(),
            LinkInteractionListener {},
        )

    /** Nested visible content must not restore an action on an inert label. */
    @Test
    fun inertStopsTapsAndPreviews() {
        val leaf = autolinkFixture(source, MarkdownAutolinkKindFfi.URI, web)
        val blocked = linkFixture(source, null, listOf(leaf), web, MarkdownLinkVerdictFfi.Inert)
        listOf(blocked, leaf.copy(verdict = MarkdownLinkVerdictFfi.Inert)).forEach { inline ->
            val text = render(inline)
            assertEquals(source, text.text)
            assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
            assertNull(inline.webDestinationOrNull())
        }
    }

    /** A tap, copy and a preview all use a single canonical URL. */
    @Test
    fun sourceIsNeverTheDestination() {
        val verdict = MarkdownLinkVerdictFfi.External(canonical, null, emptyList())
        val inline = autolinkFixture(source, MarkdownAutolinkKindFfi.URI, web, verdict)
        val text = render(inline)
        val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Url
        assertEquals(source, text.text)
        assertEquals(canonical, link.url)
        assertEquals(canonical, inline.webDestinationOrNull())
    }

    /** The exact tapped verdict carries every reason and both host spellings to the disclosure. */
    @Test
    fun flaggedTypedLinksRequireConfirmation() {
        val host = MarkdownLinkDisplayHostFfi("xn--bcher-kva.example", "bücher.example")
        val url = "https://xn--bcher-kva.example/"
        val reasons = MarkdownLinkConfirmationReasonFfi.entries.toList()
        val verdict = MarkdownLinkVerdictFfi.External(url, host, reasons)
        val auto = autolinkFixture(url, MarkdownAutolinkKindFfi.URI, web, verdict)
        val label = linkFixture(source, null, listOf(MarkdownInlineFfi.Text(url)), web, verdict)
        listOf(auto, label).forEach { inline ->
            val text = render(inline)
            val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Clickable
            assertEquals(CONFIRM_LINK_TAG_PREFIX + url, link.tag)
            assertEquals(verdict, link.externalVerdict())
            assertNull(inline.webDestinationOrNull())
        }
        assertEquals(reasons.size, reasons.map { it.disclosure() }.distinct().size)
    }

    /** A profile reference stays in-app, even when the sender provided a different source URL. */
    @Test
    fun nostrProfileUsesOnlyTheConfirmedInternalDestination() {
        val npub = "npub1" + "q".repeat(58)
        val verdict = MarkdownLinkVerdictFfi.InApp("nostr:$npub")
        val inline =
            autolinkFixture(source, MarkdownAutolinkKindFfi.URI, MarkdownLinkDestinationKindFfi.NOSTR, verdict)
        val text = render(inline)
        val link = text.getLinkAnnotations(0, text.length).single().item as LinkAnnotation.Clickable
        assertEquals(APP_LINK_TAG_PREFIX + "marmot://profile/$npub", link.tag)
        assertNull(inline.webDestinationOrNull())
    }

    /** An unsupported internal route cannot fall through to an external opener. */
    @Test
    fun inAppNeverFallsBackToSource() {
        val verdict = MarkdownLinkVerdictFfi.InApp("marmot://chat/not-an-id")
        val inline = autolinkFixture(source, MarkdownAutolinkKindFfi.URI, web, verdict)
        val text = render(inline)
        assertTrue(text.getLinkAnnotations(0, text.length).isEmpty())
        assertNull(inline.webDestinationOrNull())
    }
}
