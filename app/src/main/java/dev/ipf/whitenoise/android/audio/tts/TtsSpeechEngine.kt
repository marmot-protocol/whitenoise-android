package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import java.util.Locale

internal interface TtsSpeechEngine {
    val effectiveLocale: Locale? get() = null

    fun setLanguage(locale: Locale): Int

    /** Applies [locale] once nothing is audible. A request [isCurrent] no longer allows never reaches the engine. */
    fun setLanguageWhenSilent(
        locale: Locale,
        isCurrent: () -> Boolean,
    ): Int = if (isCurrent()) setLanguage(locale) else TextToSpeech.ERROR

    /**
     * Applies the language for a prepared start. Android suspends here while its platform call runs on I/O.
     *
     * [isCurrent] is scoped to the preflight lifetime and may turn false as soon as [prepareLanguage] returns and
     * commits its ticket. Implementations must evaluate [isCurrent] synchronously before returning and must not
     * re-check it in deferred post-return work. Any deferred catalogue warm-up only pre-opens the read-only voice
     * catalogue connection (guarded by engine retirement/detachment, catalogue release, and sole-bindable-engine
     * checks) and never authorizes speech.
     */
    suspend fun prepareLanguage(
        locale: Locale,
        isCurrent: () -> Boolean,
    ): Int = setLanguageWhenSilent(locale, isCurrent)

    fun setSpeechRate(rate: Float)

    /** True when the engine reports framework-accepted rates asynchronously rather than inline. */
    val reportsConfirmedSpeechRate: Boolean get() = false

    /** True when framework `speak()` acceptance is confirmed asynchronously after [speak] returns. */
    val reportsAsyncAcceptance: Boolean get() = false

    /** True once a confirmed stall has quarantined this adapter so Retry must obtain a fresh handle. */
    val isQuarantined: Boolean get() = false

    /** Returns the framework-accepted speech rate for [utteranceId], or null if unconfirmed/rejected. */
    fun confirmedSpeechRateFor(utteranceId: String): Float? = null

    /** Callback invoked off-gate once framework `speak()` accepts an utterance ID. */
    var onUtteranceAccepted: ((String) -> Unit)?
        get() = null
        set(_) = Unit

    /** Notifies the engine of a confirmed silent playback stall so it quarantines and unblocks waits. */
    fun onPlaybackStalled() = Unit

    fun setCallbacks(
        onStart: (String?) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String?, Int) -> Unit,
        onRangeStart: (String?, Int, Int, Int) -> Unit,
        onStop: (String?, Boolean) -> Unit,
    )

    fun clearCallbacks()

    fun speak(
        text: String,
        utteranceId: String,
    ): Int

    /** Submits an utterance with a bounded per-utterance volume override. */
    fun speak(
        text: String,
        utteranceId: String,
        volume: Float,
    ): Int = speak(text, utteranceId)

    fun stop()
}
