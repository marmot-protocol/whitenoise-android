package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownLinkVerdictFfi
import dev.ipf.whitenoise.android.core.webDestinationOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Relay addresses in messages (#4953). MDK's parser recognises bare, wrapped and labeled `ws://` and `wss://` links,
 * labels them `Web` and keeps them inert; these fixtures mirror that shipped result. The app highlights them as
 * copy-only links and never opens, previews or connects to them.
 */
class MarkdownRelayLinkTest {
    private val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace)
    private val linkStyle = SpanStyle(textDecoration = TextDecoration.Underline)

    /** Both schemes pass in canonical form; other schemes, MDK families and malformed addresses do not. */
    @Test fun onlyWellFormedWebSocketAddressesAreRelayLinks() {
        val web = MarkdownLinkDestinationKindFfi.WEB
        assertEquals("wss://relay.example.com", markdownRelayAddress(" wss://relay.example.com ", web))
        assertEquals(
            "ws://relay.example.com:7777/path?x=1",
            markdownRelayAddress("ws://Relay.Example.com:7777/path?x=1", web),
        )
        assertEquals("wss://xn--rlay-bpa.example", markdownRelayAddress("wss://rélay.example", web))
        assertNull(markdownRelayAddress("wss://relay.example.com", MarkdownLinkDestinationKindFfi.UNKNOWN))
        assertNull(markdownRelayAddress("https://relay.example.com", web))
        assertNull(markdownRelayAddress("wss://", web))
        assertNull(markdownRelayAddress("wss:relay.example.com", web))
        assertNull(markdownRelayAddress("wss://user@relay.example.com", web))
        assertNull(markdownRelayAddress("wss://relay.example.com:99999", web))
        assertNull(markdownRelayAddress("wss://relay.example.com/‮gro", web))
    }

    /** A bare relay address in prose is a highlighted copy-only link over exactly the text the sender typed. */
    @Test fun bareRelayAddressInProseIsACopyOnlyLink() {
        val url = "wss://relay.example.com"
        val text =
            build(
                MarkdownInlineFfi.Text("Add "),
                relayAutolink(url),
                MarkdownInlineFfi.Text(" to your list."),
            )
        assertEquals("Add $url to your list.", text.text)
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals(4, link.start)
        assertEquals(4 + url.length, link.end)
        assertEquals(RELAY_LINK_TAG_PREFIX + url, (link.item as LinkAnnotation.Clickable).tag)
        assertEquals(listOf(url), markdownLinkDestinations(text))
    }

    /** A wrapped `<ws://…>` address and a labeled link copy the full canonical destination, not the label. */
    @Test fun wrappedAndLabeledRelayLinksCopyTheirDestination() {
        val wrapped = build(relayAutolink("ws://relay.example.com"))
        assertEquals(listOf("ws://relay.example.com"), markdownLinkDestinations(wrapped))
        val labeled =
            build(
                MarkdownInlineFfi.Link(
                    dest = "wss://Relay.Example.com/inbox",
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("my relay")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                    verdict = MarkdownLinkVerdictFfi.Inert,
                ),
            )
        assertEquals("my relay", labeled.text)
        assertEquals(listOf("wss://relay.example.com/inbox"), markdownLinkDestinations(labeled))
    }

    /** A relay label copies only the relay, so an image inside the label adds no second copy or open target. */
    @Test fun relayLabelWithAnImageCopiesOnlyTheRelay() {
        val image =
            MarkdownInlineFfi.Image(
                dest = "https://example.com/icon.png",
                title = null,
                alt = listOf(MarkdownInlineFfi.Text("relay")),
                classification = MarkdownLinkDestinationKindFfi.WEB,
            )
        val labeled =
            build(
                MarkdownInlineFfi.Link(
                    dest = "wss://relay.example.com",
                    title = null,
                    children = listOf(image),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                    verdict = MarkdownLinkVerdictFfi.Inert,
                ),
            )
        assertEquals("relay", labeled.text)
        assertEquals(listOf("wss://relay.example.com"), markdownLinkDestinations(labeled))
    }

    /** An inert link that is not a relay address, or a relay address MDK does not label `Web`, stays plain text. */
    @Test fun otherInertLinksStayPlainText() {
        val inert =
            build(
                MarkdownInlineFfi.Autolink(
                    "smb://server/share",
                    MarkdownAutolinkKindFfi.URI,
                    MarkdownLinkDestinationKindFfi.UNKNOWN,
                    MarkdownLinkVerdictFfi.Inert,
                ),
                MarkdownInlineFfi.Autolink(
                    "wss://relay.example.com",
                    MarkdownAutolinkKindFfi.URI,
                    MarkdownLinkDestinationKindFfi.UNKNOWN,
                    MarkdownLinkVerdictFfi.Inert,
                ),
                MarkdownInlineFfi.Link(
                    dest = "wss://user@relay.example.com",
                    title = null,
                    children = listOf(MarkdownInlineFfi.Text("label")),
                    classification = MarkdownLinkDestinationKindFfi.WEB,
                    verdict = MarkdownLinkVerdictFfi.Inert,
                ),
            )
        assertTrue(inert.getLinkAnnotations(0, inert.length).isEmpty())
    }

    /** A relay address never yields a URL for previews or other fetches. */
    @Test fun relayAddressesNeverReachPreviews() {
        assertNull(relayAutolink("wss://relay.example.com").webDestinationOrNull())
    }

    /** Builds the annotated text the conversation renders for [inlines]. */
    private fun build(vararg inlines: MarkdownInlineFfi): AnnotatedString {
        val list = inlines.toList()
        return markdownInlinesToAnnotatedString(list, codeStyle, linkStyle)
    }
}

/** A relay address as MDK's shipped parser returns it: a URI autolink labeled `Web` with an inert verdict. */
internal fun relayAutolink(url: String) =
    MarkdownInlineFfi.Autolink(
        url,
        MarkdownAutolinkKindFfi.URI,
        MarkdownLinkDestinationKindFfi.WEB,
        MarkdownLinkVerdictFfi.Inert,
    )
