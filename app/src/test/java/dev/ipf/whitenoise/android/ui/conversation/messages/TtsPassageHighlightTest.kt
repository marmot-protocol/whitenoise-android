package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.SpeakableTextProjectionSpan
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.renderedHighlight
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.ttsPassage
import dev.ipf.whitenoise.android.ui.legacyTextToSpeakableProjection
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.Executors

class TtsPassageHighlightTest {
    @Test
    fun renderedHitDistinguishesRepeatedSentencesByProjectionOffset() {
        val text = "Again. Again."
        val projection =
            SpeakableTextProjection(
                text = text,
                spans = listOf(SpeakableTextProjectionSpan(0, text.length, "plain", 0, text.length)),
            )
        val resolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
        assertEquals(0, resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("plain", text, 1)))
        assertEquals(1, resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("plain", text, 9)))
    }

    @Test
    fun renderedHitUsesNearestMappedNeighborInsideOmittedStretch() {
        val rendered = "Read https://example.com now. Next."
        val spoken = "Read now. Next."
        val projection =
            SpeakableTextProjection(
                text = spoken,
                spans =
                    listOf(
                        SpeakableTextProjectionSpan(0, 5, "plain", 0, 5),
                        SpeakableTextProjectionSpan(5, 9, "plain", 25, 29),
                        SpeakableTextProjectionSpan(9, 15, "plain", 29, 35),
                    ),
            )
        val resolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
        assertEquals(0, resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("plain", rendered, 12)))
        assertEquals(1, resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("plain", rendered, 32)))
    }

    @Test
    fun inverseMappingIgnoresEmptyOrUnequalProjectionSpans() {
        val projection =
            SpeakableTextProjection(
                text = "Hello.",
                spans =
                    listOf(
                        SpeakableTextProjectionSpan(0, 0, "plain", 0, 0),
                        SpeakableTextProjectionSpan(0, 6, "plain", 0, 5),
                    ),
            )
        val resolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
        assertNull(resolver.sentenceIndexAtRenderedOffset(RenderedTextHit("plain", "Hello", 2)))
    }

    @Test
    fun sentenceLayoutRequiresAndCombinesEveryRenderedLeafFragment() {
        val projection =
            SpeakableTextProjection(
                text = "Hello world.",
                spans =
                    listOf(
                        SpeakableTextProjectionSpan(0, 6, "b0", 0, 6),
                        SpeakableTextProjectionSpan(6, 12, "b1", 0, 6),
                    ),
            )
        val resolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
        val first = resolver.sentenceLayoutFor(sentenceIndex = 0, renderedLeafId = "b0", renderedText = "Hello ")
        val second = resolver.sentenceLayoutFor(sentenceIndex = 0, renderedLeafId = "b1", renderedText = "world.")
        assertEquals(listOf(0 until 6), first?.renderedRanges)
        assertEquals(listOf(0 until 6), second?.renderedRanges)
        assertEquals(2, first?.expectedCoverage?.size)
        assertEquals(2, second?.expectedCoverage?.size)
        assertEquals(first?.expectedCoverage, second?.expectedCoverage)
        assertEquals(first?.expectedCoverage, first?.coverage.orEmpty() + second?.coverage.orEmpty())
        assertEquals(2, resolver.cachedLeafCount)
    }

    @Test
    fun leafMappingCacheSurvivesConcurrentSentenceLayouts() {
        val projection = legacyTextToSpeakableProjection("Hello bright world.")
        val resolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
        val pool = Executors.newFixedThreadPool(4)
        try {
            val jobs =
                (0 until 400).map { i ->
                    pool.submit<Any?> { resolver.sentenceLayoutFor(0, "plain", projection.text.take(5 + i % 14)) }
                }
            jobs.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        assertEquals(14, resolver.cachedLeafCount)
    }

    @Test
    fun projectionResolverReusesRenderedLeafMappingAcrossWordUpdates() {
        val projection = legacyTextToSpeakableProjection("Hello bright world.")
        val projectionResolver = TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
        val firstPassage = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 0, 5))
        val secondPassage = firstPassage.copy(visibleWord = listOf(TtsVisibleTextSpan("plain", 6, 12)))
        val firstResolver = projectionResolver.resolverFor(firstPassage, "m1")
        val secondResolver = projectionResolver.resolverFor(secondPassage, "m1")
        assertEquals(0 until projection.text.length, firstResolver("plain", projection.text)?.sentence)
        assertEquals(0 until 5, firstResolver("plain", projection.text)?.word)
        assertEquals(1, projectionResolver.cachedLeafCount)
        assertEquals(0 until projection.text.length, secondResolver("plain", projection.text)?.sentence)
        assertEquals(6 until 12, secondResolver("plain", projection.text)?.word)
        assertEquals(1, projectionResolver.cachedLeafCount)
    }

    @Test
    fun wordHighlightMapsVisibleLeafCoordinatesIntoRenderedParagraphText() {
        val projection =
            markdownDocumentToSpeakableProjection(
                markdownDocumentOf(
                    MarkdownBlockFfi.Paragraph(
                        inlines =
                            listOf(
                                MarkdownInlineFfi.Text("Read "),
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("bold"))),
                                MarkdownInlineFfi.Text(" docs"),
                            ),
                    ),
                ),
            )
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("b0/n1/n0", 0, 4))
        assertEquals(5 until 9, passage.renderedHighlight(projection, "b0", "Read bold docs"))
    }

    @Test
    fun sentenceFallbackHighlightsTheQueuedSentenceWhenVisibleWordIsEmpty() {
        val projection = legacyTextToSpeakableProjection("First sentence. Second sentence.")
        val passage = ttsPassage(projection, 1)
        assertEquals(16 until 32, passage.renderedHighlight(projection, "plain", "First sentence. Second sentence."))
    }

    @Test
    fun sentenceFallbackCombinesInlineLeavesIntoRenderedParagraphRange() {
        val renderedText = "Read bold docs."
        val projection =
            markdownDocumentToSpeakableProjection(
                markdownDocumentOf(
                    MarkdownBlockFfi.Paragraph(
                        inlines =
                            listOf(
                                MarkdownInlineFfi.Text("Read "),
                                MarkdownInlineFfi.Strong(listOf(MarkdownInlineFfi.Text("bold"))),
                                MarkdownInlineFfi.Text(" docs."),
                            ),
                    ),
                ),
            )
        val passage = ttsPassage(projection)
        assertEquals(0 until renderedText.length, passage.renderedHighlight(projection, "b0", renderedText))
    }

    /** A stale or empty projection id, or another message's passage, never bypasses the passage scope. */
    @Test
    fun mismatchedProjectionOrMessageIdReturnsNoHighlight() {
        val projection = legacyTextToSpeakableProjection("Hello world.")
        val matching = ttsPassage(projection, 0, TtsVisibleTextSpan("plain", 0, 5))
        listOf(
            matching.copy(projectionId = "stale-projection"),
            matching.copy(projectionId = ""),
            matching.copy(messageIdHex = "other"),
        ).forEach { passage -> assertNull("$passage", passage.renderedHighlight(projection, "plain", "Hello world.")) }
    }

    @Test
    fun childWordHighlightKeepsTheSharedSentenceBackgroundOnSiblingLeaf() {
        val projection =
            markdownDocumentToSpeakableProjection(
                markdownDocumentOf(
                    MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text("Alpha"))),
                    MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text("Beta"))),
                ),
            )
        val passage = ttsPassage(projection, 0, TtsVisibleTextSpan("b1/n0", 0, 4))
        val highlight =
            TtsHighlightProjectionResolver(projection, preparedHighlightSpeech(projection))
                .resolverFor(passage, "m1")
                .invoke("b0", "Alpha")
        assertEquals(0 until 5, highlight?.sentence)
        assertNull(highlight?.word)
    }
}
