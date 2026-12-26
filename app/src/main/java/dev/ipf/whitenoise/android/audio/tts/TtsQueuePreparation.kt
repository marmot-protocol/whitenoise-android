package dev.ipf.whitenoise.android.audio.tts

import android.util.Log
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import kotlinx.coroutines.CancellationException
import java.util.Locale

private const val LOG_TAG = "TtsQueuePreparation"

/** Pure projections created for the current request, with no retained protocol data. */
internal class TtsQueuePreparation(
    private val maxChunkLength: Int,
) {
    /** Cancelling or failing any entry rejects the entire replacement queue. */
    fun List<TtsSpeakableEntry>.toQueuedMessages(
        locale: Locale,
        isCancelled: () -> Boolean = { false },
    ): List<TtsQueuedMessage> =
        boundedSpeakableEntries(this).map {
            if (isCancelled()) {
                return emptyList()
            } else {
                it.toQueuedMessage(locale, isCancelled)
                    ?: return emptyList()
            }
        }

    /**
     * Preserves rendered mappings and entry kind while budgeting only audible sender prefixes. A failure inside the
     * speech pipeline reads the plain text, and cancellation returns null.
     */
    fun TtsSpeakableEntry.toQueuedMessage(
        locale: Locale,
        isCancelled: () -> Boolean = { false },
    ): TtsQueuedMessage? {
        // Ad-hoc engine previews have no rendered projection to transform.
        return when {
            spokenTextSpans.isEmpty() && speechRoles.isEmpty() -> legacyQueuedMessage(locale)
            senderAnnouncementReserve() >= maxChunkLength -> null
            else ->
                runCatching { renderedQueuedMessage(locale, isCancelled) }.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    // An unexpected failure in the speech pipeline, an Error such as a stack overflow included, reads
                    // the plain text instead of escaping to the calling thread and ending the app. The log names the
                    // class only, because an exception message can quote the text being read.
                    val failureName = failure.javaClass.simpleName
                    Log.w(LOG_TAG, "speech_preparation_failed error=$failureName fallback=plain_text")
                    legacyQueuedMessage(locale)
                }
        }
    }

    /** Verbalizes the rendered projection and maps it to chunks, or returns null once [isCancelled] reports true. */
    private fun TtsSpeakableEntry.renderedQueuedMessage(
        locale: Locale,
        isCancelled: () -> Boolean,
    ): TtsQueuedMessage? =
        prepareSpeech(SpeechContext(voiceLocale = locale, mode = speechMode), isCancelled)?.let { prepared ->
            preparedQueuedMessage(
                prepared = prepared,
                senderKey = senderKey,
                senderDisplayName = senderDisplayName.trim(),
                maxChunkLength =
                    (
                        maxChunkLength -
                            senderAnnouncementReserve()
                    ).coerceAtLeast(1),
                timelineAt = timelineAt,
            )?.let { queued ->
                queued.copy(
                    preview = queued.preview.take(TTS_PREVIEW_MAX_LENGTH),
                    announcementsPrepared = false,
                    attachmentDisplayName = attachmentDisplayName,
                    presentationEntry = this,
                    conversationMemberCount = conversationMemberCount,
                )
            }
        }

    /** Maps ad-hoc text into chunks without introducing document metadata into spoken content. */
    private fun TtsSpeakableEntry.legacyQueuedMessage(locale: Locale): TtsQueuedMessage? {
        val trimStart = text.indexOfFirst { !it.isWhitespace() }.takeIf { it >= 0 } ?: return null
        val trimEnd = text.indexOfLast { !it.isWhitespace() } + 1
        val trimmed = text.substring(trimStart, trimEnd)
        val announcementName = senderDisplayName.trim()
        val sentenceChunks =
            TtsChunker.chunk(
                text = trimmed,
                locale = locale,
                maxChunkLength = maxChunkLength,
                leadingChunkReserve = senderAnnouncementReserve(),
            )
        return sentenceChunks.takeIf { it.isNotEmpty() }?.let { chunks ->
            TtsQueuedMessage(
                senderKey = senderKey,
                senderDisplayName = announcementName,
                attachmentDisplayName = attachmentDisplayName,
                preview = trimmed.take(TTS_PREVIEW_MAX_LENGTH),
                // The queue reflattens indices itself — sentence identity must survive.
                chunks =
                    chunks.map { chunk ->
                        val sourceStart = trimStart + chunk.sourceStart
                        val sourceEnd = trimStart + chunk.sourceEnd
                        chunk.copy(
                            index = 0,
                            messageIdHex = messageIdHex,
                            projectionId = projectionId,
                            timelineAt = timelineAt,
                            visibleSpans = spokenTextSpans.forChunk(sourceStart, sourceEnd),
                        )
                    },
                messageIdHex = messageIdHex,
                projectionId = projectionId,
                timelineAt = timelineAt,
                presentationEntry = this,
                conversationMemberCount = conversationMemberCount,
            )
        }
    }

    /** Clips each source mapping to the chunk and rebases its spoken offsets. */
    private fun List<TtsSpokenTextSpan>.forChunk(
        sourceStart: Int,
        sourceEnd: Int,
    ): List<TtsSpokenTextSpan> =
        mapNotNull { span ->
            val start = maxOf(sourceStart, span.spoken.start)
            val end = minOf(sourceEnd, span.spoken.end)
            if (start >= end) {
                null
            } else {
                val visibleStart = span.visible.start + (start - span.spoken.start)
                TtsSpokenTextSpan(
                    spoken = TtsTextRange(start - sourceStart, end - sourceStart),
                    visible =
                        TtsVisibleTextSpan(
                            leafId = span.visible.leafId,
                            start = visibleStart,
                            end = visibleStart + (end - start),
                        ),
                )
            }
        }

    /** Only message entries reserve a spoken sender prefix; long filenames cannot reject document content. */
    private fun TtsSpeakableEntry.senderAnnouncementReserve(): Int =
        senderDisplayName
            .trim()
            .takeIf { attachmentDisplayName == null && it.isNotEmpty() }
            ?.let { "$it: ".length } ?: 0
}
