package dev.ipf.whitenoise.android.audio

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager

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

/** Service meta-data a build declares when it strips declared context from the request audio. */
internal const val OFFLINE_SPEECH_TO_TEXT_CAPABILITY_CONTEXT_EDGES =
    "app.offlinespeechtotext.capability.CALLER_AUDIO_CONTEXT_EDGES"

/** Service meta-data declaring how many seconds of continuous caller-supplied PCM one request accepts. */
internal const val OFFLINE_SPEECH_TO_TEXT_CAPABILITY_MAX_SECONDS =
    "app.offlinespeechtotext.capability.CALLER_AUDIO_MAX_SECONDS"

/** Minimum provider stream budget required to switch from short chunks to continuous live streaming. */
internal const val CONTINUOUS_CALLER_AUDIO_MIN_PROVIDER_SECONDS = 120

/** Pause-aligned rotation floor when live-streaming continuously to a long-audio provider. */
internal const val CONTINUOUS_CALLER_AUDIO_PAUSE_SEAL_SECONDS = 45

/** Hard segment ceiling when live-streaming continuously, leaving 30 seconds of headroom in the 90-second buffer. */
internal const val CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS = 60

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

/** Opens the serial provider stream without framing audio for context-aware providers. */
internal fun ConversationDictationCallerAudio.openProviderStream(
    onFailure: (ConversationDictationCallerAudioFailure) -> Unit = {},
): ConversationDictationCallerAudioStream? = openProviderStream(onFailure, contextEdges = null)

internal fun ConversationDictationCallerAudio.openProviderStream(
    packageManager: PackageManager,
    component: ComponentName,
    listener: ConversationDictationRecognitionListener,
): ConversationDictationCallerAudioStream? =
    openProviderStream(
        mainThreadDictationCallerAudioFailure(listener, ::acknowledgeFailure),
        packageManager.callerAudioContextEdges(component),
    )

internal fun ConversationDictationCallerAudioStream.withCallerAudio(intent: Intent): Intent =
    intent.withConversationDictationAudioSource(providerEnd).withConversationDictationContextEdges(contextEdges)

/**
 * Only an integrated offline service build that declares the capability gets context. Any other
 * provider, or a build without the declaration, would transcribe the context as speech and repeat
 * words. [declaredCapability] reads the service's meta-data value, 0 when absent.
 */
internal fun conversationDictationContextEdges(
    component: ComponentName?,
    declaredCapability: () -> Int,
): ConversationDictationContextEdges? =
    ConversationDictationContextEdges().takeIf {
        component == OFFLINE_SPEECH_TO_TEXT_SERVICE && declaredCapability() >= 1
    }

/** Reads the capability from the service's meta-data, and only for the offline service. */
internal fun PackageManager.callerAudioContextEdges(component: ComponentName): ConversationDictationContextEdges? =
    conversationDictationContextEdges(component) {
        runCatching {
            getServiceInfo(component, PackageManager.GET_META_DATA)
                .metaData
                ?.getInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_CONTEXT_EDGES, 0)
        }.getOrNull() ?: 0
    }

/**
 * Only the integrated offline service build that declares a multi-minute caller-audio budget receives
 * an unchunked live stream. Older builds and other providers keep bounded short chunks.
 */
internal fun conversationDictationSupportsContinuousCallerAudio(
    component: ComponentName?,
    declaredMaxSeconds: () -> Int,
): Boolean =
    component == OFFLINE_SPEECH_TO_TEXT_SERVICE &&
        declaredMaxSeconds() >= CONTINUOUS_CALLER_AUDIO_MIN_PROVIDER_SECONDS

/** Reads the continuous caller-audio duration budget from the offline service's meta-data. */
internal fun PackageManager.supportsContinuousCallerAudio(component: ComponentName): Boolean =
    conversationDictationSupportsContinuousCallerAudio(component) {
        runCatching {
            getServiceInfo(component, PackageManager.GET_META_DATA)
                .metaData
                ?.getInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_MAX_SECONDS, 0)
        }.getOrNull() ?: 0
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
