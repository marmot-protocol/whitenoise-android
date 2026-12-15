package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicBoolean

/** One visible consent request, used on the main thread by the dialog and playback. */
internal class TtsPlaybackTrustRequest(
    private val ownerIsCurrent: () -> Boolean,
) {
    private val answer = CompletableDeferred<Boolean>()
    private var dismissed = false

    /** True when the reader dismissed the question, not when the app retired it. */
    var declined = false
        private set

    /** Rejects dismissed questions and questions whose playback owner has retired. */
    fun isCurrent(): Boolean = !dismissed && ownerIsCurrent()

    /** Completes this question once, refusing affirmative answers from a retired owner. */
    fun respond(proceed: Boolean) {
        if (!proceed) dismissed = true
        answer.complete(proceed && isCurrent())
    }

    /** The reader's own refusal; it counts as a Stop, so auto-read does not ask again for every arrival. */
    fun decline() {
        if (!answer.isCompleted) declined = true
        respond(false)
    }

    /** Checks that an affirmative answer still belongs to the current playback owner. */
    suspend fun awaitApproval(): Boolean = answer.await() && isCurrent()
}

/** Serializes the app's first-use warning without owning the engine or speech queue. */
internal class TtsPlaybackTrustConsent(
    private val readAloud: AppReadAloud,
    private val attachedHandle: () -> TtsEngineHandle?,
) {
    private var approvedHandle: TtsEngineHandle? = null
    private var approvedGeneration: Long? = null

    var pending by mutableStateOf<TtsPlaybackTrustRequest?>(null)
        private set

    /** Reports whether the attached connection can receive text without a new prompt. */
    fun needsAcknowledgment(): Boolean = attachedHandle()?.let(::needsAcknowledgment) == true

    /** Android does not attest the playback publisher. Approval is limited to this connection and account. */
    private fun needsAcknowledgment(handle: TtsEngineHandle): Boolean =
        approvedHandle !== handle ||
            approvedGeneration?.let(readAloud.host.accountSwitchHandoff::isCurrent) != true

    /** A replacement connection cannot inherit consent from an inferred package. */
    fun onHandleReplaced() {
        approvedHandle = null
        approvedGeneration = null
        cancel()
    }

    /** Dismisses any pending question before its playback owner retires. */
    fun cancel() {
        pending?.respond(false)
    }

    /** Waits for consent only when the current engine connection requires it. */
    suspend fun confirm(isCurrent: () -> Boolean): Boolean {
        if (!isCurrent()) return false
        val handle = attachedHandle()
        return if (handle == null || !needsAcknowledgment(handle)) true else requestApproval(handle, isCurrent)
    }

    /** Binds approval to this engine connection, account generation, and playback request. */
    private suspend fun requestApproval(
        handle: TtsEngineHandle,
        isCurrent: () -> Boolean,
    ): Boolean {
        val accountGeneration = readAloud.host.accountSwitchHandoff.capture()
        val accountIsCurrent = readAloud.captureTtsAccountOwner(readAloud.host.activeAccountRef)
        val playbackIsCurrent = readAloud.ttsController.speechStartProjectionGuard()
        val question =
            TtsPlaybackTrustRequest {
                attachedHandle() === handle &&
                    accountIsCurrent() &&
                    !readAloud.host.appLockScreenVisible &&
                    playbackIsCurrent() &&
                    isCurrent()
            }
        if (pending != null || !question.isCurrent()) return false
        pending = question
        return try {
            if (!question.awaitApproval()) {
                if (question.declined) readAloud.ttsReaderStops++
                false
            } else {
                approvedHandle = handle
                approvedGeneration = accountGeneration
                true
            }
        } finally {
            if (pending === question) pending = null
        }
    }
}

/** Captures a conversation's account before any suspending speech projection. */
internal fun WhiteNoiseAppState.captureTtsAccountOwner(account: String?): () -> Boolean =
    readAloud.captureTtsAccountOwner(
        account,
    )

/**
 * Global read-aloud speech rate. Null override means follow the OS rate from
 * the accessibility settings, so a user who already tuned speech there gets
 * that pace with zero configuration. Android platform preference — not White
 * Noise protocol data.
 */
class TtsRatePreferences(
    private val context: Context,
    providedPreferences: SharedPreferences? = null,
) {
    // Opened on first use as well: opening a file starts its load, and app state is built before the first frame.
    private val preferences by lazy {
        providedPreferences ?: context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    // Read on first use: app state is built on the main thread before the first frame, which never shows this.
    private val _rateOverride by lazy { MutableStateFlow(readStoredOverride()) }
    val rateOverride: StateFlow<Float?> by lazy { _rateOverride.asStateFlow() }

    private val systemRateLock = Any()
    private var cachedSystemRate: Float? = null
    private var activeSystemRateObservers = 0

    fun setRateOverride(rate: Float?) {
        val normalized =
            if (rate == null) {
                null
            } else {
                normalizeRate(rate) ?: return
            }
        if (normalized == _rateOverride.value) return
        _rateOverride.value = normalized
        val edit = preferences.edit()
        if (normalized == null) {
            edit.remove(KEY_RATE_OVERRIDE)
        } else {
            edit.putFloat(KEY_RATE_OVERRIDE, normalized)
        }
        edit.apply()
    }

    /** The rate to hand to the engine: the override when set, else the cached or live OS rate. */
    fun resolvedRate(): Float =
        _rateOverride.value
            ?: synchronized(systemRateLock) {
                if (activeSystemRateObservers > 0) cachedSystemRate else null
            }
            ?: systemRate()

    /**
     * Observes the OS default TTS rate via [ContentObserver] and caches it while collected, so
     * Compose transport recompositions and controller enqueue batches avoid repeated Settings queries.
     * Unregisters automatically when collection stops and rejects queued callbacks from cancelled
     * registrations so stale cached rates can never outlive observation.
     */
    fun observeSystemRate(): Flow<Float> =
        callbackFlow {
            val resolver = context.contentResolver
            val active = AtomicBoolean(true)
            val observer =
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        val updated = publishObservedSystemRateIfActive(active)
                        if (updated != null) trySend(updated)
                    }
                }
            val registered = registerSystemRateObserver(resolver, observer)
            trySend(initialObservedSystemRate(registered))
            awaitClose {
                active.set(false)
                if (registered) {
                    runCatching { resolver.unregisterContentObserver(observer) }
                    clearObservedSystemRateIfIdle()
                }
            }
        }.distinctUntilChanged()

    private fun registerSystemRateObserver(
        resolver: android.content.ContentResolver,
        observer: ContentObserver,
    ): Boolean =
        runCatching {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.TTS_DEFAULT_RATE),
                false,
                observer,
            )
        }.isSuccess

    private fun initialObservedSystemRate(registered: Boolean): Float =
        synchronized(systemRateLock) {
            if (registered) {
                activeSystemRateObservers += 1
                systemRate().also { cachedSystemRate = it }
            } else {
                systemRate()
            }
        }

    private fun publishObservedSystemRateIfActive(active: AtomicBoolean): Float? =
        synchronized(systemRateLock) {
            if (active.get() && activeSystemRateObservers > 0) {
                systemRate().also { cachedSystemRate = it }
            } else {
                null
            }
        }

    private fun clearObservedSystemRateIfIdle() {
        synchronized(systemRateLock) {
            activeSystemRateObservers = (activeSystemRateObservers - 1).coerceAtLeast(0)
            if (activeSystemRateObservers == 0) cachedSystemRate = null
        }
    }

    // Settings.Secure.TTS_DEFAULT_RATE is an integer percentage (100 == 1.0x).
    private fun systemRate(): Float =
        runCatching {
            Settings.Secure.getFloat(context.contentResolver, Settings.Secure.TTS_DEFAULT_RATE)
        }.getOrNull()
            ?.div(SYSTEM_RATE_SCALE)
            ?.takeIf { it > 0f }
            ?: DEFAULT_RATE

    // Normalize persisted custom values too, so values written by older builds
    // or restored preferences obey the same bounds and precision as the picker.
    private fun readStoredOverride(): Float? =
        try {
            preferences
                .getFloat(KEY_RATE_OVERRIDE, MISSING_RATE)
                .takeIf { it > 0f }
                ?.let(::normalizeRate)
        } catch (_: ClassCastException) {
            null
        }

    private fun normalizeRate(rate: Float): Float? {
        if (!rate.isFinite() || rate !in MIN_RATE..MAX_RATE) return null
        return PRESET_RATES.firstOrNull { preset -> preset == rate }
            ?: rate.toBigDecimal().setScale(CUSTOM_RATE_SCALE, RoundingMode.HALF_UP).toFloat()
    }

    companion object {
        // Keep the established presets for quick selection while bounding the
        // custom escape hatch to rates the picker can validate consistently.
        val PRESET_RATES = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f)
        const val DEFAULT_RATE = 1.0f
        const val MIN_RATE = 0.1f
        const val MAX_RATE = 10.0f

        private const val PREFERENCES_NAME = "whitenoise.tts_rate"
        private const val KEY_RATE_OVERRIDE = "rateOverride"
        private const val SYSTEM_RATE_SCALE = 100f
        private const val MISSING_RATE = -1f
        private const val CUSTOM_RATE_SCALE = 1
    }
}
