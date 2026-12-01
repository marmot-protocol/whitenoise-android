package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * An engine and audio focus, in [focusMode], claimed for a prepared start before its language preflight runs off the
 * lock.
 */
internal class LanguagePreflight(
    val engine: TtsSpeechEngine,
    val focusMode: TtsAudioFocusMode,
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
 * where a stop or a state read would wait too. A claim supersedes every earlier start, and the controller ends whatever
 * was playing for it, so the new language is applied with nothing audible and no other session can play while it
 * changes. Only the latest claim may commit, while [generations] stands; a stop or a silence such as a headphone
 * disconnect cancels it, so it can never start later on the phone speaker. A claim shows as a placeholder session so
 * Stop stays available; [endStart] ends that placeholder and gives back the claim's focus. Every method runs under
 * [lock] except the language change inside [ticket].
 */
internal class TtsStartPreflights(
    private val generations: StalenessGuard,
    private val dispatcher: CoroutineDispatcher,
    private val lock: Any,
    private val endStart: () -> Unit,
) {
    /** Guarded by [lock]. */
    private var pending: LanguagePreflight? = null

    /**
     * Whether a pending start holds the audio focus, and with it the headphone listener. A queue's end or a seek
     * settling must then leave both in place, so a disconnect before the start commits still cancels it.
     */
    val holdsFocus: Boolean
        get() = pending != null

    /**
     * Records the latest claim, whose focus now belongs to it. It supersedes an earlier claim and, by advancing
     * [generations], any start still preparing, so neither can begin playing while this claim's language is applied.
     */
    fun claim(
        engine: TtsSpeechEngine,
        focusMode: TtsAudioFocusMode,
    ): LanguagePreflight = LanguagePreflight(engine, focusMode, generations.advance()).also { pending = it }

    /**
     * Applies [locale] to [preflight]'s engine on [dispatcher], then decides under [lock]. A cancelled caller's change
     * never reaches the engine, even one already waiting for silence there. A claim superseded meanwhile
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
        val caller = currentCoroutineContext().job
        val languageStatus =
            try {
                withContext(dispatcher) {
                    preflight.engine.setLanguageWhenSilent(locale) {
                        caller.isActive && generations.isCurrent(preflight.generation)
                    }
                }
            } catch (cancelled: CancellationException) {
                synchronized(lock) { abandon(preflight) }
                throw cancelled
            }
        return synchronized(lock) {
            var decided = false
            try {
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
                }.also { decided = true }
            } finally {
                // An ownership check that throws, as a cancelled caller's can, still ends the claim's placeholder.
                if (!decided) abandon(preflight)
            }
        }
    }

    /**
     * Cancels the pending claim, if any, after a stop, a silence, an engine change or another start. True when one was
     * pending; the caller then ends its placeholder session and gives back its focus.
     */
    fun cancel(): Boolean {
        if (pending == null) return false
        pending = null
        // Drops the claim's language change if it has not reached the engine yet.
        generations.advance()
        return true
    }

    /**
     * Keeps any earlier start, whether applying its language or preparing its text, from beginning, without ending its
     * placeholder or giving back its focus: a newer start is about to take both over.
     */
    fun supersede() {
        pending = null
        generations.advance()
    }

    /** Ends [preflight]'s claim, as when its caller can no longer show it, unless something else took over. */
    fun drop(preflight: LanguagePreflight) = abandon(preflight)

    /** Ends [preflight]'s claim through [endStart], unless a newer start, a stop or a silence took over. */
    private fun abandon(preflight: LanguagePreflight) {
        if (!holds(preflight)) return
        pending = null
        endStart()
    }

    /** Whether [preflight] is still the latest claim and no stop or start advanced [generations] since. */
    private fun holds(preflight: LanguagePreflight): Boolean {
        val latest = pending === preflight
        return latest && generations.isCurrent(preflight.generation)
    }
}
