package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.text.AnnotatedString
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.audio.tts.TtsQueueHarness
import dev.ipf.whitenoise.android.audio.tts.TtsQueuePreparation
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.markdownDocumentOf
import dev.ipf.whitenoise.android.ui.linkFixture
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

class TextAttachmentReaderPolicyTest {
    @Test
    fun plainTextLoadsWithoutInvokingMarkdownParser() =
        runTest {
            var parserCalled = false

            val result =
                loadTextAttachmentPreview(
                    candidate = plainCandidate(),
                    bytes = "hello".toByteArray(),
                    parseMarkdown = {
                        parserCalled = true
                        document(it)
                    },
                )

            assertFalse(parserCalled)
            assertEquals("hello", (result as TextAttachmentReaderState.Ready).preview.text)
        }

    @Test
    fun markdownLoadsTheParsedDocumentAndPreservesTruncation() =
        runTest {
            val parsed = document("Rendered", truncated = true)

            val result =
                loadTextAttachmentPreview(
                    candidate = markdownCandidate(),
                    bytes = "# Rendered".toByteArray(),
                    parseMarkdown = { parsed },
                ) as TextAttachmentReaderState.Ready

            assertSame(parsed, result.preview.markdownDocument)
            assertTrue(result.preview.isTruncated)
        }

    @Test
    fun unsafePayloadsNeverReachTheMarkdownParser() =
        runTest {
            var parserCalled = false

            val result =
                loadTextAttachmentPreview(
                    candidate = markdownCandidate(),
                    bytes = "safe\u0000hidden".toByteArray(),
                    parseMarkdown = {
                        parserCalled = true
                        document(it)
                    },
                )

            assertFalse(parserCalled)
            assertEquals(TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.Binary), result)
        }

    @Test
    fun copyPrefersTheActiveSelectionAndOtherwiseUsesTheFullSource() {
        assertEquals(
            "selected\nsecond",
            textAttachmentCopyText(
                selected = listOf(AnnotatedString("selected"), AnnotatedString("second")),
                fullText = "full source",
            ),
        )
        assertEquals("full source", textAttachmentCopyText(emptyList(), "full source"))
    }

    @Test
    fun markdownSpeechUsesRenderedLabelsWithoutPublishingTheUrl() {
        val preview =
            TextAttachmentPreview(
                candidate = markdownCandidate(),
                text = "[documentation](https://example.com/private)",
                markdownDocument =
                    markdownDocumentOf(
                        MarkdownBlockFfi.Paragraph(
                            listOf(
                                linkFixture(
                                    dest = "https://example.com/private",
                                    title = null,
                                    children = listOf(MarkdownInlineFfi.Text("documentation")),
                                    classification = MarkdownLinkDestinationKindFfi.WEB,
                                ),
                            ),
                        ),
                    ),
            )
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 2)
        assertEquals("documentation.", entry.text)
        assertFalse(entry.text.contains("example.com"))
        assertEquals("attachment:message:2", entry.messageIdHex)
        assertEquals("alice", entry.senderKey)
        assertEquals("Alice", entry.senderDisplayName)
        assertEquals("notes.md", entry.attachmentDisplayName)
    }

    @Test
    fun readerPlaybackStartsWithDocumentContent() {
        val previews =
            listOf(
                TextAttachmentPreview(plainCandidate(), "Hello world."),
                TextAttachmentPreview(markdownCandidate(), "Hello world.", document("Hello world.")),
            )
        previews.forEach { preview ->
            val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 2)
            val prepared = with(TtsQueuePreparation(100)) { requireNotNull(entry.toQueuedMessage(Locale.US)) }
            val harness = TtsQueueHarness()
            harness.queue.start(listOf(prepared))
            assertEquals("Hello world.", harness.spokenText())
            assertEquals(
                null,
                harness.enqueued
                    .single()
                    .first.senderPrefix,
            )
            assertEquals(
                "attachment:message:2",
                harness.queue.state.value.passage
                    ?.messageIdHex,
            )
        }
    }

    /** Display-only identity cannot consume the engine's utterance budget or reject document speech. */
    @Test
    fun longDocumentIdentityDoesNotPreventPlayback() {
        val preview = TextAttachmentPreview(plainCandidate().copy(displayName = "notes".repeat(60)), "Hello world.")
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice".repeat(60), "message", 2)
        val prepared = with(TtsQueuePreparation(20)) { requireNotNull(entry.toQueuedMessage(Locale.US)) }
        val harness = TtsQueueHarness()
        harness.queue.start(listOf(prepared))
        assertEquals("Hello world.", harness.spokenText())
        assertEquals(preview.candidate.displayName, prepared.attachmentDisplayName)
    }

    @Test
    fun emptyMarkdownAstFallsBackToBoundedSourceProjection() {
        val preview =
            TextAttachmentPreview(
                candidate = markdownCandidate(),
                text = "fallback source",
                markdownDocument = emptyMarkdownDocument(),
            )
        assertEquals("fallback source.", textAttachmentSpeakableText(preview))
    }

    @Test
    fun oversizedPayloadReturnsBeforeParsing() =
        runTest {
            var parserCalled = false

            val result =
                loadTextAttachmentPreview(
                    candidate = markdownCandidate(),
                    bytes = ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1),
                    parseMarkdown = {
                        parserCalled = true
                        document(it)
                    },
                )

            assertFalse(parserCalled)
            assertEquals(TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.TooLarge), result)
        }

    @Test
    fun cancellationFromMarkdownParsingPropagates() =
        runTest {
            var cancelled = false
            try {
                loadTextAttachmentPreview(
                    candidate = markdownCandidate(),
                    bytes = "# title".toByteArray(),
                    parseMarkdown = { throw kotlinx.coroutines.CancellationException("closed") },
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
        }

    @Test
    fun plainTextSpeechIsBounded() {
        val preview = TextAttachmentPreview(candidate = plainCandidate(), text = "word ".repeat(20_000))
        val spoken = textAttachmentSpeakableText(preview)
        assertTrue(spoken.length <= 32_000)
        assertFalse(spoken.lastOrNull()?.isHighSurrogate() == true)
    }

    private fun plainCandidate() = TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText)

    private fun markdownCandidate(): TextAttachmentCandidate {
        val format = TextAttachmentFormat.Markdown
        return TextAttachmentCandidate("notes.md", "text/markdown", format)
    }

    private fun document(
        text: String,
        truncated: Boolean = false,
    ) = MarkdownDocumentFfi(
        truncated = truncated,
        blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(text)))),
        blankLinesBefore = ByteArray(0),
    )

    @Test
    fun classifierNormalizesMimeAndUsesOnlyTheFinalSanitizedExtension() {
        assertEquals(
            TextAttachmentFormat.Markdown,
            textAttachmentCandidate(" TEXT/MARKDOWN ; charset=UTF-8 ", "../notes.bin")?.format,
        )
        assertEquals(
            TextAttachmentFormat.Markdown,
            textAttachmentCandidate("application/octet-stream", "../notes.MARKDOWN")?.format,
        )
        assertNull(textAttachmentCandidate("application/octet-stream", "notes.md.exe"))
        assertEquals("report.txt", textAttachmentCandidate("application/octet-stream", "report.\u202Etxt")?.displayName)
        assertEquals("attachment", textAttachmentCandidate("text/plain", "\u202E\u2066")?.displayName)
        assertNull(textAttachmentCandidate("text/plain\napplication/json", "payload.bin"))
        assertEquals("text/plain", textAttachmentCandidate("invalid mime", "payload.txt")?.normalizedMime)
    }

    @Test
    fun classifierAllowsBoundedTextFamiliesButLeavesUnknownFilesExternal() {
        listOf(
            "text/plain" to "notes.bin",
            "text/html" to "page.html",
            "application/json" to "data.bin",
            "application/problem+json" to "problem.bin",
            "application/atom+xml" to "feed.bin",
            "application/octet-stream" to "notes.YML",
            "application/pdf" to "misleading.txt",
        ).forEach { (mime, name) ->
            assertEquals(TextAttachmentFormat.PlainText, textAttachmentCandidate(mime, name)?.format)
        }
        assertNull(textAttachmentCandidate("application/pdf", "report.pdf"))
        assertNull(textAttachmentCandidate("problem+json", "problem.bin"))
    }

    @Test
    fun exactByteBoundaryIsDecodedBeforeAnyOversizedStringCanBeBuilt() {
        val exact = ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES) { 'a'.code.toByte() }
        val oversized = exact + 'b'.code.toByte()
        assertTrue(decodeTextAttachment(exact) is TextAttachmentDecodeResult.Success)
        assertEquals(TextAttachmentDecodeResult.TooLarge, decodeTextAttachment(oversized))
    }

    @Test
    fun strictUtf8AndDeclaredUtf16BomsDecodeWithoutLeakingTheBom() {
        assertEquals(
            TextAttachmentDecodeResult.Success("hello", TextAttachmentEncoding.Utf8),
            decodeTextAttachment(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hello".toByteArray()),
        )
        assertEquals(
            TextAttachmentDecodeResult.Success("hello", TextAttachmentEncoding.Utf16Le),
            decodeTextAttachment(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hello".toByteArray(Charsets.UTF_16LE)),
        )
        assertEquals(
            TextAttachmentDecodeResult.Success("hello", TextAttachmentEncoding.Utf16Be),
            decodeTextAttachment(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "hello".toByteArray(Charsets.UTF_16BE)),
        )
    }

    @Test
    fun malformedUndeclaredAndBinaryPayloadsFailClosed() {
        assertEquals(TextAttachmentDecodeResult.InvalidEncoding, decodeTextAttachment(byteArrayOf(0xC3.toByte(), 0x28)))
        assertEquals(
            TextAttachmentDecodeResult.InvalidEncoding,
            decodeTextAttachment(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x61)),
        )
        assertEquals(TextAttachmentDecodeResult.Binary, decodeTextAttachment("hello".toByteArray(Charsets.UTF_16LE)))
        assertEquals(TextAttachmentDecodeResult.Binary, decodeTextAttachment("safe\u0000hidden".toByteArray()))
        assertEquals(TextAttachmentDecodeResult.Binary, decodeTextAttachment("safe\u0001hidden".toByteArray()))
    }

    @Test
    fun emptyAndHtmlTextRemainInertPlainText() {
        assertEquals(
            TextAttachmentDecodeResult.Success("", TextAttachmentEncoding.Utf8),
            decodeTextAttachment(byteArrayOf()),
        )
        val html = "<script>alert('never execute')</script>"
        assertEquals(
            TextAttachmentDecodeResult.Success(html, TextAttachmentEncoding.Utf8),
            decodeTextAttachment(html.toByteArray()),
        )
    }

    /** A file declaring more than the reader may hold is rejected before a single byte is copied. */
    @Test
    fun aFileDeclaredOverThePreviewLimitIsRejectedBeforeAnyCopy() =
        runTest {
            val source = StreamingPlaintext(declaredSize = 33L * 1024L * 1024L, streamedBytes = 0L)

            val failure = runCatching { readForTextReader(source) }.exceptionOrNull()

            assertTrue("expected a too-large failure, got $failure", failure is AttachmentTooLargeToPresentException)
            assertEquals("the oversized file was copied", 0L, source.copied)
            assertEquals(
                TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.TooLarge),
                textAttachmentLoadFailureState(checkNotNull(failure)),
            )
        }

    @Test
    fun aSourceThatUnderstatesItsSizeStopsAtTheLimit() =
        runTest {
            val source = StreamingPlaintext(declaredSize = 16L, streamedBytes = 4L * 1024L * 1024L)

            val failure = runCatching { readForTextReader(source) }.exceptionOrNull()

            assertTrue("expected a too-large failure, got $failure", failure is AttachmentTooLargeToPresentException)
            assertNull((failure as AttachmentTooLargeToPresentException).declaredBytes)
            assertTrue(
                "streamed ${source.copied} bytes past the reader limit",
                source.copied <= TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1L + CHUNK_BYTES,
            )
            assertEquals(
                TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.TooLarge),
                textAttachmentLoadFailureState(failure),
            )
        }

    @Test
    fun aFileJustOverThePreviewLimitDecodesAsTooLarge() =
        runTest {
            val bytes = ByteArray(TEXT_ATTACHMENT_PREVIEW_MAX_BYTES + 1) { 'a'.code.toByte() }

            val read = readForTextReader(AttachmentPlaintext.Bytes(bytes))
            val state = loadTextAttachmentPreview(CANDIDATE, read) { error("plain text is not parsed") }

            assertEquals(bytes.size, read.size)
            assertEquals(TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.TooLarge), state)
        }

    @Test
    fun otherLoadFailuresStayRetryableDownloadFailures() {
        assertEquals(
            TextAttachmentReaderState.Unavailable(TextAttachmentUnavailableReason.DownloadFailed),
            textAttachmentLoadFailureState(IOException("relay unavailable")),
        )
    }

    /** Declares [declaredSize] and streams [streamedBytes] in fixed chunks, counting what was actually copied. */
    private class StreamingPlaintext(
        private val declaredSize: Long,
        private val streamedBytes: Long,
    ) : AttachmentPlaintext {
        var copied = 0L
            private set

        override val size: Long
            get() = declaredSize

        override fun copyTo(output: OutputStream) {
            val chunk = ByteArray(CHUNK_BYTES) { 'b'.code.toByte() }
            while (copied < streamedBytes) {
                val length = minOf(CHUNK_BYTES.toLong(), streamedBytes - copied).toInt()
                output.write(chunk, 0, length)
                copied += length
            }
        }

        override fun close() = Unit
    }

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
        val CANDIDATE = TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText)
    }
}
