package dev.ipf.whitenoise.android.audio.tts

import android.util.Log
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        val text = "Meet at 4321 Elm"
        // The second mapping ends past the text, so preparing it throws, as any unexpected pipeline failure would.
        val entry =
            TtsSpeakableEntry(
                senderKey = "alice",
                senderDisplayName = "",
                text = text,
                spokenTextSpans =
                    listOf(
                        TtsSpokenTextSpan(TtsTextRange(0, 4), TtsVisibleTextSpan("b0/n0", 0, 4)),
                        TtsSpokenTextSpan(TtsTextRange(20, 24), TtsVisibleTextSpan("b0/n1", 0, 4)),
                    ),
                speechRoles =
                    mapOf(
                        "b0/n0" to SpeechSourceRun("b0/n0", "Meet", SpeechRole.Prose),
                        "b0/n1" to SpeechSourceRun("b0/n1", "Gone", SpeechRole.Prose),
                    ),
            )

        val queued = checkNotNull(with(TtsQueuePreparation(4_000)) { entry.toQueuedMessage(Locale.US) })

        assertNull("the plain-text reading carries no prepared speech", queued.prepared)
        assertEquals(text, queued.chunks.joinToString(" ") { it.text })
        val logs = ShadowLog.getLogsForTag("TtsQueuePreparation")
        assertEquals(1, logs.size)
        assertEquals(Log.WARN, logs.single().type)
        assertEquals(
            "speech_preparation_failed error=StringIndexOutOfBoundsException fallback=plain_text",
            logs.single().msg,
        )
        assertNull("the log carries no exception, whose message could quote the text", logs.single().throwable)
    }
}
