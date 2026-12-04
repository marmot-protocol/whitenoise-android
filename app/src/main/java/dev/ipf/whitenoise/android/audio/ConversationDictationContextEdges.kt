package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Intent

/**
 * Extras the integrated offline service reads to tell request audio from neighbouring context.
 *
 * Every chunk boundary otherwise looks like the end of speech to the recognizer, so a sentence cut
 * at a pause or at the chunk ceiling comes back as two sentences. Context audio is decoded only to
 * settle the punctuation and capitalization at the request's two edges; it never adds words.
 */
internal const val OFFLINE_SPEECH_TO_TEXT_EXTRA_LEADING_CONTEXT_MS =
    "app.offlinespeechtotext.extra.LEADING_CONTEXT_MS"
internal const val OFFLINE_SPEECH_TO_TEXT_EXTRA_TRAILING_CONTEXT_MS =
    "app.offlinespeechtotext.extra.TRAILING_CONTEXT_MS"

private val OFFLINE_SPEECH_TO_TEXT_SERVICE =
    ComponentName(OFFLINE_SPEECH_TO_TEXT_PACKAGE, "dev.notune.transcribe.VoiceRecognitionService")

/** The first offline service build that strips declared context from the request audio. */
private const val CONTEXT_EDGES_MIN_VERSION_CODE = 71L

/** Recognized audio before a request: a few words of the sentence it may continue. */
private const val LEADING_CONTEXT_MILLIS = 3_000

/** Captured audio after a request: enough for the next words after a typical mid-sentence pause. */
private const val TRAILING_CONTEXT_MILLIS = 2_000

private const val PCM16_BYTES_PER_MILLI = CALLER_AUDIO_SAMPLE_RATE_HZ * 2 / 1_000

/**
 * Fixed context lengths declared once per provider request.
 *
 * The declaration is a contract: the provider treats exactly this many leading and trailing bytes
 * as context, so the feeder always writes both, zero-filled where no neighbouring audio exists.
 */
internal data class ConversationDictationContextEdges(
    val leadingMillis: Int = LEADING_CONTEXT_MILLIS,
    val trailingMillis: Int = TRAILING_CONTEXT_MILLIS,
) {
    val leadingBytes: Int get() = leadingMillis * PCM16_BYTES_PER_MILLI
    val trailingBytes: Int get() = trailingMillis * PCM16_BYTES_PER_MILLI
}

/** Neighbouring PCM copied for one claimed request; wiped once written. */
internal class ConversationDictationEdgeContext(
    val leading: ByteArray,
    val trailing: ByteArray,
) {
    fun wipe() {
        leading.fill(0)
        trailing.fill(0)
    }
}

/**
 * Only the integrated offline service build that understands the extras gets context. Any other
 * provider, or an older build of this one, would transcribe the context as speech and repeat words.
 */
internal fun conversationDictationContextEdges(
    provider: ConversationDictationCallerAudioProvider?,
): ConversationDictationContextEdges? =
    ConversationDictationContextEdges().takeIf {
        provider != null &&
            provider.component == OFFLINE_SPEECH_TO_TEXT_SERVICE &&
            provider.versionCode >= CONTEXT_EDGES_MIN_VERSION_CODE
    }

/** Declares the context lengths the feeder will write around the request audio. */
internal fun Intent.withConversationDictationContextEdges(edges: ConversationDictationContextEdges?): Intent =
    if (edges == null) {
        this
    } else {
        Intent(this).apply {
            putExtra(OFFLINE_SPEECH_TO_TEXT_EXTRA_LEADING_CONTEXT_MS, edges.leadingMillis)
            putExtra(OFFLINE_SPEECH_TO_TEXT_EXTRA_TRAILING_CONTEXT_MS, edges.trailingMillis)
        }
    }
