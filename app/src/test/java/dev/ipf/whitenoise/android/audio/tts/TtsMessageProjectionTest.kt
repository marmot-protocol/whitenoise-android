package dev.ipf.whitenoise.android.audio.tts

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdEmph
import dev.ipf.whitenoise.android.ui.mdLink
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import dev.ipf.whitenoise.android.ui.mdStrong
import dev.ipf.whitenoise.android.ui.mdText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsMessageProjectionTest {
    /** Playback freezes display names independently of later profile changes, sources and sessions. */
    @Test
    fun activePresentationSurvivesProfileChangesButRejectsDifferentSourcesAndSessions() =
        runTest {
            val key = "npub1" + "q".repeat(58)
            val record = message("Hello nostr:$key", contentTokens = mdParagraphDoc(mdText("Hello "), mdMention(key)))
            var name = "Alice"

            /** Projects the live callbacks so repeated calls can exercise account-scoped presentation changes. */
            suspend fun entry() = namedEntry(record, name)

            val original = entry()
            val controller = TtsController(audioFocus = FakeSessionFocus(), maxChunkLength = 4_000)
            controller.attachEngine(FakeSessionEngine())
            assertTrue(controller.speak(listOf(original), Locale.US))
            val session = controller.state.value.sessionId
            name = "A different display name"
            val changed = entry()
            assertFalse(original.projectionId == changed.projectionId)
            assertEquals("Alice", original.mentionPresentation?.displayName(key))
            assertSame(
                original,
                controller.presentationEntryFor(session, record.messageIdHex, original.projectionId, record.plaintext),
            )
            assertNull(
                controller.presentationEntryFor(session, record.messageIdHex, changed.projectionId, record.plaintext),
            )
            assertNull(
                controller.presentationEntryFor(session, record.messageIdHex, original.projectionId, "Edited text"),
            )
            assertNull(controller.presentationEntryFor(session, record.messageIdHex, original.projectionId, null))
            controller.pause()
            assertSame(
                original,
                controller.presentationEntryFor(session, record.messageIdHex, original.projectionId, record.plaintext),
            )
            assertTrue(controller.speak(listOf(changed), Locale.US))
            assertNull(
                controller.presentationEntryFor(session, record.messageIdHex, original.projectionId, record.plaintext),
            )
            controller.stop()
            assertNull(
                controller.presentationEntryFor(
                    controller.state.value.sessionId,
                    record.messageIdHex,
                    changed.projectionId,
                    record.plaintext,
                ),
            )
        }

    @Test
    fun markdownProjectionKeepsStableVisibleLeafMappings() =
        runTest {
            val record =
                message(
                    plaintext = "Read **bold** [docs](https://hidden.example/private)",
                    contentTokens =
                        mdParagraphDoc(
                            mdText("Read "),
                            mdStrong("bold"),
                            mdText(" "),
                            mdLink("https://hidden.example/private", "docs"),
                        ),
                )

            val entry =
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = null,
                    senderDisplayName = "Alice",
                    parseMarkdown = { error("stored tokens should win") },
                )!!

            assertEquals("Read bold docs.", entry.text)
            assertEquals(
                listOf(
                    TtsSpokenTextSpan(TtsTextRange(0, 5), TtsVisibleTextSpan("b0/n0", 0, 5)),
                    TtsSpokenTextSpan(TtsTextRange(5, 9), TtsVisibleTextSpan("b0/n1/n0", 0, 4)),
                    TtsSpokenTextSpan(TtsTextRange(9, 10), TtsVisibleTextSpan("b0/n2", 0, 1)),
                    TtsSpokenTextSpan(TtsTextRange(10, 14), TtsVisibleTextSpan("b0/n3/n0", 0, 4)),
                ),
                entry.spokenTextSpans,
            )
            assertTrue(entry.projectionId.isNotEmpty())
            assertFalse(entry.text.contains("hidden.example"))
        }

    @Test
    fun legacyProjectionMapsTextAfterARemovedUrlToItsActualVisibleOccurrence() =
        runTest {
            val entry = projectLegacy("before https://example.com/after after")!!

            assertEquals("before after.", entry.text)
            assertEquals(
                listOf(
                    TtsSpokenTextSpan(TtsTextRange(0, 7), TtsVisibleTextSpan("plain", 0, 7)),
                    TtsSpokenTextSpan(TtsTextRange(7, 12), TtsVisibleTextSpan("plain", 33, 38)),
                ),
                entry.spokenTextSpans,
            )
        }

    @Test
    fun emojiFinalProjectionReachesEngineWithoutSyntheticSuffix() =
        runTest {
            val entry = projectLegacy("Great job 😀")!!
            val engine = FakeSessionEngine()
            val controller = TtsController(audioFocus = FakeSessionFocus(), maxChunkLength = 4_000)
            controller.attachEngine(engine)

            assertTrue(controller.speak(listOf(entry), Locale.US))
            val spokenText = engine.spoken.single().text
            assertEquals("Alice: Great job 😀", spokenText)
            assertFalse(spokenText.endsWith("."))
        }

    @Test
    fun legacyProjectionMapsSanitizedVisibleOffsetsAndLeavesSyntheticPunctuationUnmapped() =
        runTest {
            val entry = projectLegacy("Hello😀 world")!!

            assertEquals("Hello😀 world.", entry.text)
            assertEquals(
                listOf(TtsSpokenTextSpan(TtsTextRange(0, 13), TtsVisibleTextSpan("plain", 0, 13))),
                entry.spokenTextSpans,
            )
        }

    @Test
    fun originalAndEditedMessagesUseTheirActiveMarkdownDocument() =
        runTest {
            val originalDocument = mdParagraphDoc(mdText("Original "), mdStrong("value"))
            val editedDocument = mdParagraphDoc(mdText("Edited "), mdEmph("value"))
            val record = message(plaintext = "Original **value**", contentTokens = originalDocument)
            var parseCalls = 0

            assertEquals(
                "Original value.",
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = null,
                    senderDisplayName = "Alice",
                    parseMarkdown = {
                        parseCalls++
                        editedDocument
                    },
                )?.text,
            )
            assertEquals(0, parseCalls)

            assertEquals(
                "Edited value.",
                projectTtsSpeakableEntry(
                    message = record,
                    editedText = "Edited *value*",
                    senderDisplayName = "Alice",
                    parseMarkdown = { source ->
                        assertEquals("Edited *value*", source)
                        parseCalls++
                        editedDocument
                    },
                )?.text,
            )
            assertEquals(1, parseCalls)
        }

    @Test
    fun legacyFallbackOmitsUrlsAndNonMessageKindsRemainFiltered() =
        runTest {
            assertEquals("Details.", projectLegacy("Details: https://example.com/private")?.text)
            assertNull(projectLegacy("https://example.com/private"))
            assertNull(projectLegacy("👍", kind = 7uL))
        }

    @Test(expected = CancellationException::class)
    fun markdownParsingCancellationStillCancelsTheCaller() {
        runBlocking {
            projectTtsSpeakableEntry(
                message = message(plaintext = "Edited value", contentTokens = mdDoc()),
                editedText = "Edited value",
                senderDisplayName = "Alice",
                parseMarkdown = { throw CancellationException("cancelled") },
            )
        }
    }

    private suspend fun projectLegacy(
        plaintext: String,
        kind: ULong = 9uL,
    ): TtsSpeakableEntry? {
        val emptyDocument = mdDoc()
        return projectTtsSpeakableEntry(
            message = message(plaintext = plaintext, kind = kind, contentTokens = emptyDocument),
            editedText = null,
            senderDisplayName = "Alice",
            parseMarkdown = { emptyDocument },
        )
    }

    /** Freezes the supplied name while requiring the stored native document to remain authoritative. */
    private suspend fun namedEntry(
        record: AppMessageRecordFfi,
        name: String,
    ) = projectTtsSpeakableEntry(
        record,
        null,
        "Sender",
        { error("stored tokens should win") },
        { name },
    )!!

    /** Builds a received message record with the given text, kind and markdown tokens. */
    private fun message(
        plaintext: String,
        kind: ULong = 9uL,
        contentTokens: MarkdownDocumentFfi,
    ) = StateRecords.messageRecord(
        messageIdHex = "message",
        sender = "alice",
        plaintext = plaintext,
        contentTokens = contentTokens,
        kind = kind,
    )
}
