package dev.ipf.whitenoise.android.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EmojiShortcodesTest {
    /** Notification artwork skips the same code literals and fenced blocks as in-app rendering. */
    @Test fun notificationPresentationUsesTheSameLiteralExclusions() {
        assertEquals(
            listOf(":wn:", ":marmot:"),
            EmojiShortcodes.presentationShortcodes(":wn: `:hidden:` :wn: :marmot:"),
        )
        assertEquals(emptyList<String>(), EmojiShortcodes.presentationShortcodes("```\n:wn:\n```"))
    }

    /** Padded Marmot canvases are cropped, the full-bleed mark is not, and only built-ins have a product name. */
    @Test fun builtinArtworkRegionsAndNames() {
        val marmot = checkNotNull(EmojiShortcodes.builtinArtworkRegion(R.drawable.builtin_emoji_marmot_classic))
        assertEquals(11, marmot.left)
        assertEquals(10, marmot.top)
        assertEquals(51, marmot.width)
        assertEquals(51, marmot.height)
        assertNull(EmojiShortcodes.builtinArtworkRegion(R.drawable.builtin_emoji_wn))
        val pixelMarmot = checkNotNull(EmojiShortcodes.builtinArtworkRegion(R.drawable.builtin_emoji_marmot))
        assertEquals(104, pixelMarmot.width)
        assertEquals(104, pixelMarmot.height)
        assertEquals(R.string.emoji_name_marmot, EmojiShortcodes.builtinName(":marmot:"))
        assertEquals(R.string.white_noise, EmojiShortcodes.builtinName(":wn:"))
        assertNull(EmojiShortcodes.builtinName(":party:"))
    }

    /** A fence closes only on a matching or longer marker, so later shortcodes render again. */
    @Test fun closingFenceBoundaries() {
        val fencedBodies =
            listOf(
                "```\n:wn:\n``` trailing text\n:marmot:\n```",
                "````\n:wn:\n```\n:marmot:\n````",
                "~~~~\n:wn:\n~~~\n:marmot:\n~~~~",
                "~~~\n:wn:\n~~~ trailing text\n:marmot:\n~~~~~ \t",
                "```\n:wn:\n~~~\n:marmot:\n`````\t",
            )
        for (body in fencedBodies) {
            val source = "$body\n:wn:"
            val rendered = EmojiShortcodes.annotate(AnnotatedString(source))
            assertEquals(source, rendered.text)
            assertEquals(
                body,
                listOf(source.length - 4),
                rendered.getStringAnnotations(0, rendered.length).map { it.start },
            )
        }
    }

    @Test fun everyShortcodeKeepsTextStylesLinksAndOffsets() {
        val source =
            buildAnnotatedString {
                withLink(LinkAnnotation.Url("https://example.com/:wn:")) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(":marmot::wn::wn: :WN: :unknown: 12:30 :a b:")
                    }
                }
            }
        val rendered = EmojiShortcodes.annotate(source)
        assertEquals(source.text, rendered.text)
        assertEquals(source.spanStyles, rendered.spanStyles)
        assertEquals(source.getLinkAnnotations(0, source.length), rendered.getLinkAnnotations(0, rendered.length))
        val shortcodeRanges = rendered.getStringAnnotations(0, rendered.length).map { it.start to it.end }
        // Undefined codes are marked too: they have no inline content, so they draw as text.
        assertEquals(listOf(0 to 8, 8 to 12, 12 to 16, 17 to 21, 22 to 31), shortcodeRanges)
        assertEquals(rendered, EmojiShortcodes.annotate(rendered))
    }

    @Test fun shortcodeAlphabetAndLength() {
        assertTrue(EmojiShortcodes.isShortcode(":party-parrot_2:"))
        assertTrue(EmojiShortcodes.isShortcode(":${"a".repeat(64)}:"))
        assertFalse(EmojiShortcodes.isShortcode(":${"a".repeat(65)}:"))
        assertFalse(EmojiShortcodes.isShortcode("::"))
        assertFalse(EmojiShortcodes.isShortcode(":a b:"))
        assertFalse(EmojiShortcodes.isShortcode(":café:"))
        assertFalse(EmojiShortcodes.isShortcode("party"))
    }

    /** Bundled shortcodes retain canonical artwork when a message supplies a conflicting definition. */
    @Test fun builtinArtworkWinsOverAReceivedDefinition() {
        val received = EmojiArt.Bundled(R.drawable.ic_image)
        assertEquals(
            EmojiArt.Bundled(R.drawable.builtin_emoji_wn),
            EmojiShortcodes.art(":wn:", CustomEmojiSet.Empty, emptyMap()),
        )
        assertEquals(
            EmojiArt.Bundled(R.drawable.builtin_emoji_wn),
            EmojiShortcodes.art(":wn:", CustomEmojiSet.Empty, mapOf(":wn:" to received)),
        )
        assertSame(received, EmojiShortcodes.art(":party:", CustomEmojiSet.Empty, mapOf(":party:" to received)))
        assertNull(EmojiShortcodes.art(":party:", CustomEmojiSet.Empty, mapOf(":wn:" to received)))
        assertNull(EmojiShortcodes.art(":WN:", CustomEmojiSet.Empty, emptyMap()))
    }

    @Test fun markdownCodeRemainsLiteralEvenWithoutCodeStyle() {
        val rendered =
            markdownInlinesToAnnotatedString(
                listOf(MarkdownInlineFfi.Text(":wn:"), MarkdownInlineFfi.Code(":marmot:")),
                SpanStyle(),
                SpanStyle(),
            )
        assertEquals(":wn::marmot:", rendered.text)
        assertEquals(listOf(0 to 4), rendered.getStringAnnotations(0, rendered.length).map { it.start to it.end })
    }

    @Test fun plaintextCodeSpansAndFencesStayLiteral() {
        val source = ":wn: `:wn:`\n```\n:marmot:\n```\n:wn:\n~~~\n:wn:\n~~~"
        val rendered = EmojiShortcodes.annotate(AnnotatedString(source))
        assertEquals(source, rendered.text)
        val shortcodeStarts = rendered.getStringAnnotations(0, rendered.length).map { it.start }
        assertEquals(listOf(0, source.indexOf(":wn:\n~~~")), shortcodeStarts)
        assertTrue(EmojiShortcodes.annotate(AnnotatedString("```\n:wn:")).getStringAnnotations(0, 8).isEmpty())
    }

    /** A fence keeps its shortcodes literal even when an earlier backtick could pair with one inside it. */
    @Test fun fencesTakePrecedenceOverInlineRuns() {
        val source = "`:wn:\n~~~\n`x\n:wn:\n~~~\n:wn:"
        val rendered = EmojiShortcodes.annotate(AnnotatedString(source))
        val starts = rendered.getStringAnnotations(0, source.length).map { it.start }
        assertEquals(listOf(1, source.length - 4), starts)
    }

    /** Annotating received text stays linear in its backtick runs and shortcodes. */
    @Test(timeout = 5_000)
    fun annotateDoesNotBacktrackOnBacktickRuns() {
        val text = ":wn: " + "`".repeat(16_000) + " :wn:".repeat(8_000) + " `x`".repeat(4_000)
        val rendered = EmojiShortcodes.annotate(AnnotatedString(text))
        assertEquals(8_001, rendered.getStringAnnotations(0, rendered.length).size)
    }

    /** Identity-only annotation scopes shortcodes, isolates unclosed colons/backticks, and stays idempotent. */
    @Test fun identityOnlyAnnotateScopesShortcodesIsolatesBoundariesAndStaysIdempotent() {
        val plain = AnnotatedString("@Alice")
        assertSame(plain, EmojiShortcodes.annotate(plain, identityOnly = true))

        val marmot = EmojiShortcodes.annotate(AnnotatedString("@:marmot:"), identityOnly = true)
        assertEquals(
            listOf(identityEmojiInlineId(":marmot:")),
            marmot.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, marmot.length).map { it.item },
        )
        assertTrue(marmot.hasStringAnnotations(EmojiShortcodes.LITERAL_TAG, 0, marmot.length))
        assertSame(marmot, EmojiShortcodes.annotate(marmot, identityOnly = true))

        val unclosed = EmojiShortcodes.annotate(AnnotatedString("@Alice:party"), identityOnly = true)
        val combined =
            EmojiShortcodes.annotate(
                androidx.compose.ui.text.buildAnnotatedString {
                    append(unclosed)
                    append(": hi :wn:")
                },
            )
        assertEquals(
            listOf(":wn:"),
            combined.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, combined.length).map { it.item },
        )

        val codeName = EmojiShortcodes.annotate(AnnotatedString("@`:marmot:`"), identityOnly = true)
        assertTrue(codeName.getStringAnnotations(EmojiShortcodes.inlineContentTag, 0, codeName.length).isEmpty())
        assertTrue(codeName.hasStringAnnotations(EmojiShortcodes.LITERAL_TAG, 0, codeName.length))
    }
}
