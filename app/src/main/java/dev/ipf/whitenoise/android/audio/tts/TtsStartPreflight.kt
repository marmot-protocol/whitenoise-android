package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.Locale

/** An engine and audio focus claimed for a prepared start, before its language preflight runs off the lock. */
internal class LanguagePreflight(
    val engine: TtsSpeechEngine,
    val focus: TtsStartFocus,
    val generation: Long,
)

/** A prepared start whose language preflight passed: [languageStatus] is what [engine] answered for the language. */
internal class PreparationTicket(
    val generation: Long,
    val engine: TtsSpeechEngine,
    val locale: Locale,
    val languageStatus: Int,
)

/**
 * The prepared start still applying its language, outside the controller's [lock]. A language change can wait on the
 * engine's playback connection while a voice check reads it, so it never runs on the caller's thread or under [lock],
 * where a stop or a state read would wait too. A claim supersedes every earlier start, and the controller pauses a
 * playing message for it, so the new language is applied with nothing audible. Only the latest claim may commit, while
 * [generations] stands; a stop or a silence such as a headphone disconnect cancels it, so it can never start later on
 * the phone speaker. Every method runs under [lock] except the language change inside [ticket]. [restore] decides what
 * becomes of the message or start a refused claim paused or superseded.
 */
internal class TtsStartPreflights(
    private val generations: StalenessGuard,
    private val dispatcher: CoroutineDispatcher,
    private val lock: Any,
    private val audioFocus: TtsAudioFocus,
    private val restore: (TtsStartFocus) -> Unit,
) {
    /** Guarded by [lock]. */
    private var pending: LanguagePreflight? = null

    /**
     * Whether a pending start holds the audio focus, and with it the headphone listener. The previous queue's end, or a
     * parked seek settling, must then leave both in place, so a disconnect before the start commits still cancels it.
     */
    val holdsFocus: Boolean
        get() = pending != null

    /**
     * Records the latest claim, whose focus now belongs to it. It supersedes an earlier claim and, by advancing
     * [generations], any start still preparing, so neither can begin playing while this claim's language is applied.
     * A message an earlier claim paused stays this claim's to resume if it too is refused.
     */
    fun claim(
        engine: TtsSpeechEngine,
        focus: TtsStartFocus,
    ): LanguagePreflight {
        val paused = pending?.focus?.takeIf { it.wasSpeaking && !focus.wasSpeaking }
        val owned = paused?.let { focus.copy(wasSpeaking = true, previousMode = it.previousMode) } ?: focus
        return LanguagePreflight(engine, owned, generations.advance()).also { pending = it }
    }

    /**
     * Applies [locale] to [preflight]'s engine on [dispatcher], then decides under [lock]. A claim superseded meanwhile
     * yields null and leaves focus to its new owner. One no longer [stillOwned], or whose language the engine refused
     * (after [onUnsupported]), gives its focus back and yields null. Otherwise [begin] runs with the language the
     * engine uses, and the claim becomes a ticket under a new preparation generation.
     */
    suspend fun ticket(
        preflight: LanguagePreflight,
        locale: Locale,
        stillOwned: () -> Boolean,
        onUnsupported: () -> Unit,
        begin: (effective: Locale) -> Unit,
    ): PreparationTicket? {
        val languageStatus =
            try {
                withContext(dispatcher) {
                    preflight.engine.setLanguageWhenSilent(locale) { generations.isCurrent(preflight.generation) }
                }
            } catch (cancelled: CancellationException) {
                synchronized(lock) { abandon(preflight) }
                throw cancelled
            }
        return synchronized(lock) {
            when {
                !holds(preflight) -> null
                !stillOwned() -> null.also { abandon(preflight) }
                languageStatus < TextToSpeech.LANG_AVAILABLE -> {
                    onUnsupported()
                    null.also { abandon(preflight) }
                }
                else -> {
                    pending = null
                    val effective = preflight.engine.effectiveLocale ?: locale
                    begin(effective)
                    PreparationTicket(generations.advance(), preflight.engine, effective, languageStatus)
                }
            }
        }
    }

    /**
     * Cancels the pending claim, if any, after a stop or a silence. Its focus goes back here unless
     * [speechGivesBackFocus], when the speaking or preparing queue being stopped gives it back.
     */
    fun cancel(speechGivesBackFocus: Boolean) {
        if (pending == null) return
        pending = null
        // Drops the claim's language change if it has not reached the engine yet.
        generations.advance()
        if (!speechGivesBackFocus) audioFocus.release()
    }

    /** Ends [preflight]'s claim and gives back its focus, unless a newer start, a stop or a silence took over. */
    private fun abandon(preflight: LanguagePreflight) {
        if (!holds(preflight)) return
        pending = null
        audioFocus.release()
        restore(preflight.focus)
    }

    /** Whether [preflight] is still the latest claim and no stop or start advanced [generations] since. */
    private fun holds(preflight: LanguagePreflight): Boolean {
        val latest = pending === preflight
        return latest && generations.isCurrent(preflight.generation)
    }
}
