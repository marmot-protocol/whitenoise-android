package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownCodeBlockKindFfi
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSentence
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedUtterance
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechMappingKind
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceSpan
import dev.ipf.whitenoise.android.audio.tts.speech.SpokenOriginRun
import dev.ipf.whitenoise.android.audio.tts.speech.provenance
import dev.ipf.whitenoise.android.ui.SpeakableTextProjection
import dev.ipf.whitenoise.android.ui.SpeakableTextProjectionSpan
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.ttsPassage
import dev.ipf.whitenoise.android.ui.markdownDocumentToSpeakableProjection
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class TtsPassageHighlightIntervalsTest {
    /** Verifies diagram relation sentences highlight one contiguous per-leaf band including the arrow. */
    @Test
    fun diagramRelationSentenceBandCoversArrowBetweenConnectedNodes() {
        val diagram = "Client -> Relay -> Receiver"
        val document =
            markdownDocumentOf(
                MarkdownBlockFfi.CodeBlock(
                    kind = MarkdownCodeBlockKindFfi.FENCED,
                    info = "",
                    content = diagram,
                ),
            )
        val projection = markdownDocumentToSpeakableProjection(document)
        val prepared = preparedHighlightSpeech(projection)
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        val firstRange = diagram.indexOf("Client") until diagram.indexOf("Relay") + "Relay".length
        val secondRange = diagram.indexOf("Relay") until diagram.length

        assertEquals(listOf(firstRange), resolver.sentenceLayoutFor(0, "b0/code", diagram)?.renderedRanges)
        assertEquals(
            listOf(firstRange),
            resolver.resolverFor(ttsPassage(projection, 0), "m1")("b0/code", diagram)?.sentenceRanges,
        )
        assertEquals(listOf(secondRange), resolver.sentenceLayoutFor(1, "b0/code", diagram)?.renderedRanges)
        assertEquals(
            listOf(secondRange),
            resolver.resolverFor(ttsPassage(projection, 1), "m1")("b0/code", diagram)?.sentenceRanges,
        )
    }

    /** Verifies two sources in one leaf separated by non-whitespace merge via the per-leaf source hull. */
    @Test
    fun sameLeafSourcesSeparatedByNonWhitespaceKeepOneContiguousBand() {
        val rendered = "alpha:beta"
        val projection =
            SpeakableTextProjection(
                text = rendered,
                spans = listOf(SpeakableTextProjectionSpan(0, rendered.length, "b0", 0, rendered.length)),
                visibleLeaves = mapOf("b0" to rendered),
            )
        val provenance = SpeechContext(Locale.US).provenance(projection.projectionId)
        val sentence =
            PreparedSentence(
                sentenceId = "s0",
                ordinal = 0,
                utterance =
                    PreparedUtterance(
                        engineText = "alpha beta",
                        originRuns =
                            listOf(
                                SpokenOriginRun(
                                    spoken = TtsTextRange(0, 5),
                                    sources = listOf(SpeechSourceSpan("b0", 0, 5)),
                                    kind = SpeechMappingKind.Identity,
                                ),
                                SpokenOriginRun(
                                    spoken = TtsTextRange(6, 10),
                                    sources = listOf(SpeechSourceSpan("b0", 6, 10)),
                                    kind = SpeechMappingKind.Identity,
                                ),
                            ),
                        provenance = provenance,
                    ),
                role = SpeechRole.Prose,
            )
        val prepared =
            PreparedSpeechMessage(
                messageIdHex = "m1",
                sentences = listOf(sentence),
                provenance = provenance,
                displayPreview = rendered,
                sourceRuns = listOf(SpeechSourceRun("b0", rendered, SpeechRole.Prose)),
            )
        val resolver = TtsHighlightProjectionResolver(projection, prepared)

        assertEquals(listOf(0 until rendered.length), resolver.sentenceLayoutFor(0, "b0", rendered)?.renderedRanges)
        assertEquals(
            listOf(0 until rendered.length),
            resolver.resolverFor(ttsPassage(projection, 0), "m1")("b0", rendered)?.sentenceRanges,
        )
    }
}
