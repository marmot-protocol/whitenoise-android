package dev.ipf.whitenoise.android.audio.tts

import android.util.Log
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.util.Locale

/** A failure inside the speech pipeline reads the plain text instead of escaping to the thread that prepared it. */
@RunWith(RobolectricTestRunner::class)
class TtsQueuePreparationFallbackTest {
    /** Verifies a projection the pipeline throws on is read as plain text and logged without quoting any of it. */
    @Test
    fun failedSpeechPreparationReadsThePlainTextAndLogsNoContent() {
        // The second mapping ends past the text, so preparing it throws, as any unexpected pipeline failure would.
        val entry =
            entry(
                FIRST_WORD,
                TtsSpokenTextSpan(TtsTextRange(20, 24), TtsVisibleTextSpan("b0/n1", 0, 4)),
            )

        val queued = checkNotNull(with(TtsQueuePreparation(4_000)) { entry.toQueuedMessage(Locale.US) })

        assertReadAsPlainTextAfter("StringIndexOutOfBoundsException", queued)
    }

    /** Verifies an Error such as a stack overflow inside preparation also reads the plain text. */
    @Test
    fun stackOverflowInSpeechPreparationReadsThePlainText() {
        val queued =
            checkNotNull(
                with(TtsQueuePreparation(4_000)) {
                    validEntry().toQueuedMessage(Locale.US) { throw StackOverflowError() }
                },
            )

        assertReadAsPlainTextAfter("StackOverflowError", queued)
    }

    /** Verifies cancellation inside preparation still cancels, with no fallback and no failure logged. */
    @Test
    fun cancellationInSpeechPreparationPropagates() {
        assertThrows(CancellationException::class.java) {
            with(TtsQueuePreparation(4_000)) {
                validEntry().toQueuedMessage(Locale.US) { throw CancellationException("stopped") }
            }
        }
        assertTrue(ShadowLog.getLogsForTag(LOG_TAG).isEmpty())
    }

    /** Asserts [queued] is the plain-text reading and one warning names only [failureName]. */
    private fun assertReadAsPlainTextAfter(
        failureName: String,
        queued: TtsQueuedMessage,
    ) {
        assertNull("the plain-text reading carries no prepared speech", queued.prepared)
        assertEquals(TEXT, queued.chunks.joinToString(" ") { it.text })
        val logs = ShadowLog.getLogsForTag(LOG_TAG)
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertEquals("speech_preparation_failed error=$failureName fallback=plain_text", logs.single().msg)
        assertNull("the log carries no exception, whose message could quote the text", logs.single().throwable)
    }

    /** An entry whose one mapping covers the first word, which the pipeline prepares without failing. */
    private fun validEntry(): TtsSpeakableEntry = entry(FIRST_WORD)

    /** A rendered entry for [TEXT] with the given mappings onto two prose leaves. */
    private fun entry(vararg spans: TtsSpokenTextSpan): TtsSpeakableEntry =
        TtsSpeakableEntry(
            senderKey = "alice",
            senderDisplayName = "",
            text = TEXT,
            spokenTextSpans = spans.toList(),
            speechRoles =
                mapOf(
                    "b0/n0" to SpeechSourceRun("b0/n0", "Meet", SpeechRole.Prose),
                    "b0/n1" to SpeechSourceRun("b0/n1", "Gone", SpeechRole.Prose),
                ),
        )

    private companion object {
        const val TEXT = "Meet at 4321 Elm"
        val FIRST_WORD = TtsSpokenTextSpan(TtsTextRange(0, 4), TtsVisibleTextSpan("b0/n0", 0, 4))
        const val LOG_TAG = "TtsQueuePreparation"
    }
}
