package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.media.AudioManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import dev.ipf.whitenoise.android.audio.AudioFocusOwner
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Thin platform seam for [TextToSpeech] engine enumeration so unit tests can
 * supply deterministic engine lists without constructing real instances.
 */
interface TtsEngineCatalog {
    fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo>

    fun defaultEnginePackage(tts: TextToSpeech): String?

    /**
     * Package Android actually connected for this [TextToSpeech] instance, when
     * the public API can report it. Null means the active package cannot be
     * verified (for example after a silent fallback bind).
     */
    fun connectedEnginePackage(
        tts: TextToSpeech,
        requestedPackage: String?,
    ): String?
}

object AndroidTtsEngineCatalog : TtsEngineCatalog {
    override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> = tts.engines

    override fun defaultEnginePackage(tts: TextToSpeech): String? = tts.defaultEngine

    override fun connectedEnginePackage(
        tts: TextToSpeech,
        requestedPackage: String?,
    ): String? = null
}

/** One synchronous PackageManager and Settings snapshot of installed and bindable TTS engines. */
internal class TtsServicesSnapshot(
    val services: List<ResolveInfo>,
    val defaultEngine: String?,
    val bindable: Set<String>,
    val ownerRoute: TtsProviderRoute? = null,
)

/**
 * Every engine Android could bind for a connection that names no engine, or names one it cannot bind: its default
 * engine, or its first-ranked system engine when the default is gone or cannot be bound. Android ranks system engines
 * by declared priority, so this names every system engine sharing the top priority. It may name more engines than
 * Android would use, never fewer. It reads only settings and the package list, so it never waits for a speech engine.
 */
internal fun androidBindableEnginePackages(
    context: Context,
    services: List<ResolveInfo> = androidTtsServices(context),
    defaultEngine: String? =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH),
): Set<String> {
    val installed = services.map { it.serviceInfo.packageName }.toSet()
    val system = services.filter { (it.serviceInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0 }
    val topPriority = system.maxOfOrNull { it.priority }
    val firstRanked = system.filter { it.priority == topPriority }.map { it.serviceInfo.packageName }
    val default = defaultEngine?.takeIf { it in installed }
    return setOfNotNull(default) + firstRanked
}

/** Captures installed TTS services, Android's default engine, and bindable fallback engines in one pass. */
internal fun captureAndroidTtsServices(
    context: Context,
    ownerRoute: TtsProviderRoute? = null,
): TtsServicesSnapshot {
    val services = androidTtsServices(context)
    val defaultEngine = Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
    val bindable = androidBindableEnginePackages(context, services, defaultEngine)
    return TtsServicesSnapshot(services, defaultEngine, bindable, ownerRoute)
}

internal fun androidTtsServices(context: Context): List<ResolveInfo> =
    context.packageManager
        .queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), PackageManager.MATCH_DEFAULT_ONLY)
        .filter { it.serviceInfo != null }

/**
 * Whether a connection that asked for [requested] can only have reached [enginePackage], given [bindable], the engines
 * Android could bind in its place. A connection that asked for no engine reaches one of them, so they must exist.
 */
internal fun reachesOnly(
    bindable: Set<String>?,
    enginePackage: String,
    requested: String?,
): Boolean {
    if (bindable == null || bindable.any { it != enginePackage }) return false
    return requested == enginePackage || bindable.isNotEmpty()
}

/**
 * Audio-focus ownership for read-aloud, held through the process-wide
 * [AudioFocusOwner] so read-aloud, voice messages and recording hand off to one
 * another instead of competing for platform focus. Ordinary long-form speech
 * keeps full GAIN, while the explicit media-mix policy leaves platform focus
 * untouched so speech and external media can remain active together. Every loss
 * pauses the queue at its retained position rather than destroying the session
 * (#1484). Permanent loss releases the spent request so resume() asks again.
 */
internal class TtsAudioFocusOwner(
    context: Context,
) : TtsAudioFocus {
    init {
        AudioFocusOwner.attach(context)
    }

    /** Preserves the established full-gain behavior for ordinary read-aloud. */
    override fun acquire(
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean = acquire(TtsAudioFocusMode.Full, onFocusLoss, onOwnerSurrender)

    /** Owns full focus for ordinary speech and records MediaMix without requesting focus. */
    override fun acquire(
        mode: TtsAudioFocusMode,
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean =
        when (mode) {
            TtsAudioFocusMode.MediaMix -> {
                release()
                true
            }
            TtsAudioFocusMode.Full ->
                AudioFocusOwner.acquireWithFocusChanges(
                    owner = AudioFocusOwner.Owner.Tts,
                    audioAttributes = AudioFocusOwner.ttsSpeechAttributes,
                    focusGain = AudioManager.AUDIOFOCUS_GAIN,
                    onFocusChange = { change ->
                        when (change) {
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                            -> onFocusLoss()
                            AudioManager.AUDIOFOCUS_LOSS -> {
                                release()
                                onOwnerSurrender()
                            }
                        }
                    },
                    onOwnerSurrender = onOwnerSurrender,
                )
        }

    /** Abandons read-aloud focus if read-aloud still holds it. */
    override fun release() {
        AudioFocusOwner.release(AudioFocusOwner.Owner.Tts)
    }
}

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

/** Marks a sentence whose voice changed during its check, so it checks again against the new voice. */
internal const val RECHECK_VOICE = Int.MIN_VALUE

/** How long an idle hand-off worker keeps its thread. */
private const val HAND_OFF_IDLE_SECONDS = 30L

/** Outcome of one per-sentence voice check plus any fresh post-read services snapshot to reuse immediately. */
internal class VoiceCheckResult(
    val allowed: Boolean?,
    val postReadServices: TtsServicesSnapshot? = null,
)

/** Callbacks used to verify offline voice identity on catalogue or playback-connection routes. */
internal data class OfflineVoiceChecks(
    val current: () -> Boolean,
    val awaitPlaybackSilent: () -> Boolean,
    val playbackVoice: () -> Voice?,
    val playbackVoices: () -> Set<Voice>?,
    val readCatalogue: () -> TtsVoiceRead?,
)

internal fun stillListsOffline(
    applied: Voice?,
    appliedKey: TtsVoiceKey?,
    checks: OfflineVoiceChecks,
): VoiceCheckResult =
    when (val read = checks.readCatalogue() ?: TtsVoiceRead.EngineUnverified) {
        is TtsVoiceRead.Listed -> VoiceCheckResult(read.voices.confirmsUniqueOffline(applied), read.postReadServices)
        TtsVoiceRead.EngineUnverified ->
            VoiceCheckResult(
                if (checks.awaitPlaybackSilent()) {
                    verifyUnverifiedPlaybackVoice(applied, appliedKey, checks)
                } else {
                    null
                },
            )
        TtsVoiceRead.Unreadable -> VoiceCheckResult(false)
    }

@Suppress("ReturnCount")
private fun verifyUnverifiedPlaybackVoice(
    applied: Voice?,
    appliedKey: TtsVoiceKey?,
    checks: OfflineVoiceChecks,
): Boolean? {
    if (!checks.current()) return null
    val currentVoice = checks.playbackVoice() ?: return false
    if (!checks.current()) return null
    val voices = checks.playbackVoices() ?: return false
    val identityMatches =
        when {
            applied != null -> currentVoice.matchesVoiceIdentity(applied)
            appliedKey != null -> currentVoice.matchesVoiceKey(appliedKey)
            else -> true
        }
    return currentVoice.isInstalledOffline() && identityMatches && voices.confirmsUniqueOffline(currentVoice)
}

/**
 * A worker of one engine's own that hands its sentences to the speech service in order, off the main thread, so a voice
 * lookup stuck on a replaced engine never holds up the next one. Its thread ends once idle.
 */
@Suppress("MissingUseCall") // Daemon worker thread auto-retires after idle timeout; returned to caller as Executor.
internal fun newHandOffWorker(): Executor =
    ThreadPoolExecutor(0, 1, HAND_OFF_IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "tts-hand-off").apply { isDaemon = true }
    }

@Suppress("MissingUseCall") // Shared daemon pool auto-retires idle threads after timeout.
private val frameworkStopExecutor: Executor =
    ThreadPoolExecutor(0, Int.MAX_VALUE, HAND_OFF_IDLE_SECONDS, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "tts-stop").apply { isDaemon = true }
    }

/** Runs framework [TextToSpeech.stop] with a bounded wait so a wedged binder IPC cannot deadlock the controller. */
@Suppress("SwallowedException")
internal fun runBoundedFrameworkStop(
    timeoutMs: Long,
    action: () -> Int,
): Int? =
    try {
        CompletableFuture.supplyAsync(action, frameworkStopExecutor).get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: ExecutionException) {
        TextToSpeech.ERROR
    }

/**
 * The utterances the playback connection accepted and has not yet finished, failed or stopped. They are known only
 * while the queue's listener reports their ends; until then any of them may be audible.
 */
internal class PlaybackActivity {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    /** Optional hook invoked right as a waiter enters [awaitSilent]'s blocking wait (deterministic testing). */
    @Volatile
    var onAwaitEntered: (() -> Unit)? = null

    /** Guarded by [lock]. */
    private val active = mutableSetOf<String>()

    /** Guarded by [lock]. Whether a listener reports each utterance's end. */
    private var tracking = false

    /** Starts or stops tracking with the queue's listener. Without it, no utterance can be known to have ended. */
    fun track(listening: Boolean) =
        lock.withLock {
            tracking = listening
            active.clear()
            changed.signalAll()
        }

    /** Records an utterance about to be handed to the playback connection. */
    fun started(utteranceId: String) =
        lock.withLock {
            if (tracking) active += utteranceId
        }

    /** Records that the playback connection finished, failed or stopped [utteranceId]. */
    fun finished(utteranceId: String?) =
        lock.withLock {
            if (active.remove(utteranceId)) changed.signalAll()
        }

    /** Whether an accepted utterance may still be audible. Without a listener reporting their ends, any may be. */
    fun mayBeAudible(): Boolean = lock.withLock { !tracking || active.isNotEmpty() }

    /**
     * Waits until no accepted utterance is audible, or until [current] reports its queue stopped. True when the
     * connection is silent and the queue still current.
     */
    fun awaitSilent(current: () -> Boolean): Boolean =
        lock.withLock {
            while (active.isNotEmpty() && current()) {
                onAwaitEntered?.invoke()
                changed.await()
            }
            current()
        }

    /** Forgets every utterance once a stop has silenced them, and wakes waiting checks and language changes. */
    fun clear() =
        lock.withLock {
            active.clear()
            changed.signalAll()
        }
}

/**
 * What one language change did on the playback connection. [applied] is false when Android kept its current language
 * and voice, and then nothing else is recorded. [refused] marks a language without an installed offline voice.
 */
internal class LanguageChange(
    val status: Int,
    val applied: Boolean = false,
    val locale: Locale? = null,
    val voice: Voice? = null,
    val voiceKey: TtsVoiceKey? = null,
    val enforceOfflineVoice: Boolean? = null,
    val refused: Boolean = false,
)

internal fun androidTtsProgressListener(
    onStart: (String?) -> Unit,
    onDone: (String?) -> Unit,
    onError: (String?, Int) -> Unit,
    onRangeStart: (String?, Int, Int, Int) -> Unit,
    onStop: (String?, Boolean) -> Unit,
): UtteranceProgressListener =
    object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            onStart(utteranceId)
        }

        override fun onDone(utteranceId: String?) {
            onDone(utteranceId)
        }

        override fun onStop(
            utteranceId: String?,
            interrupted: Boolean,
        ) {
            onStop(utteranceId, interrupted)
        }

        override fun onRangeStart(
            utteranceId: String?,
            start: Int,
            end: Int,
            frame: Int,
        ) {
            onRangeStart(utteranceId, start, end, frame)
        }

        @Deprecated("Framework fallback without a detailed error code")
        override fun onError(utteranceId: String?) {
            onError(utteranceId, TextToSpeech.ERROR)
        }

        override fun onError(
            utteranceId: String?,
            errorCode: Int,
        ) {
            onError(utteranceId, errorCode)
        }
    }
