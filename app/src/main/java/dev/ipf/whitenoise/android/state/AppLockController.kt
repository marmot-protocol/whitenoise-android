package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Owns the app-lock setting, lock-screen visibility and the unlock grace baseline.
 *
 * The app state supplies its main-thread mutation scope and the host effects that a lock change
 * releases or suppresses; this class decides when the lock shows and when those effects run.
 */
@Suppress("LongParameterList") // Host lifecycle seams injected by WhiteNoiseAppState without a singleton back-link.
internal class AppLockController(
    private val context: Context,
    preferences: SharedPreferences,
    private val scope: CoroutineScope,
    private val persistSetting: (SharedPreferences.Editor.() -> Unit) -> Unit,
    private val timestampWrite: ((AppLockBaseline) -> Unit)?,
    private val persistenceDispatcher: CoroutineDispatcher,
    private val appInForeground: () -> Boolean,
    private val stopSpeaking: () -> Unit,
    private val presentNotice: (titleRes: Int) -> Unit,
    /** Resumes foreground dictation after the lock hides while the app is visible. */
    private val resumeForegroundWork: () -> Unit,
    /** Resumes work deferred while the lock hid private content. */
    private val resumeDeferredWork: () -> Unit,
    /** Runs after a successful unlock, once deferred work has resumed. */
    private val onUnlockSucceeded: (dismissRetainedVisibleConversation: Boolean) -> Unit,
    private val onScreenShown: () -> Unit,
    private val stopVoicePlayback: () -> Unit = {},
    private val stopVoiceRecording: () -> Unit = {},
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val probeCredentialAvailability: () -> AppLockCredentialAvailability = {
        probeAppLockCredentialAvailability(context)
    },
) {
    var required by mutableStateOf(preferences.getBoolean(REQUIRE_APP_UNLOCK_KEY, false))
        private set
    var lockDelay by mutableStateOf(AppLockDelay.fromPreference(preferences.getString(APP_LOCK_DELAY_KEY, null)))
        private set
    var credentialAvailable by mutableStateOf(required)
        private set
    var screenVisible by mutableStateOf(false)
        private set

    /** Admission for foreground work that requires an unobscured screen, also read off Main. */
    val foregroundWorkAllowed: Boolean
        get() = foregroundEvaluated && appInForeground() && !screenVisible && !evaluationPending

    /**
     * Notification App Lock admission re-evaluated from the runtime's IO dispatcher.
     *
     * Device-lock admission belongs at action entry in `NotificationActionReceiver` and
     * `ConversationDictationForegroundService`, not in this execution-time getter, so
     * already-admitted background workers still deliver while the device is locked when
     * App Lock is off.
     */
    val notificationActionsAllowed: Boolean
        get() = isNotificationActionsAllowedAt(elapsedRealtime())

    /** Re-evaluates App Lock admission against an explicit monotonic [nowElapsedRealtime] reading. */
    internal fun isNotificationActionsAllowedAt(nowElapsedRealtime: Long = elapsedRealtime()): Boolean =
        notificationActionsAllowed(
            appLockScreenVisible = screenVisible,
            requireUnlock = required,
            credentialAvailable = credentialAvailable,
            authenticatedSessionAvailable =
                (foregroundEvaluated && appInForeground()) ||
                    notificationBackgroundGraceAllows(
                        notificationBackgroundedAt,
                        nowElapsedRealtime,
                        lockDelay,
                    ),
        )

    @Volatile
    private var notificationBackgroundedAt: Long? = null

    @Volatile
    private var foregroundEvaluated = false

    var unlockError by mutableStateOf<AppText?>(null)
        private set

    // True while the foreground lock decision waits for off-main unlock time. The secure scrim remains visible,
    // and the prompt waits for the real value so the grace period is not falsely treated as expired.
    var evaluationPending by mutableStateOf(false)
        private set

    val sessions = AppUnlockSessionController()
    val promptRequestId: Long
        get() = sessions.latestSessionId

    // Null until an event captures it or the secure store has been read.
    private var lastUnlockBaseline: AppLockBaseline? = null
    private val timestampWriteMutex = Mutex()
    private var ttsBoundaryJob: Job? = null
    private var initialCredentialProbePending = required
    private var foregroundEvaluation: Job? = null
    private val credentialRefreshGeneration = AtomicLong(0L)
    private val credentialRefreshJob = AtomicReference<Job?>(null)
    private val enableRequestGeneration = AtomicLong(0L)
    private val enableRequestJob = AtomicReference<Job?>(null)

    fun refreshCredentialAvailability() {
        val generation = credentialRefreshGeneration.incrementAndGet()
        val job =
            scope.launch {
                if (generation != credentialRefreshGeneration.get()) return@launch
                val availability = withContext(persistenceDispatcher) { probeCredentialAvailability() }
                if (generation != credentialRefreshGeneration.get()) return@launch
                applyCredentialAvailability(availability)
            }
        replaceProbeJob(credentialRefreshJob, credentialRefreshGeneration, job, generation)
    }

    fun updateRequired(enabled: Boolean) {
        foregroundEvaluation?.cancel()
        evaluationPending = false
        initialCredentialProbePending = false
        cancelCredentialRefresh()
        cancelEnableRequest()
        if (!enabled) {
            required = false
            persistSetting { putBoolean(REQUIRE_APP_UNLOCK_KEY, false) }
            clearLock()
            return
        }
        val generation = enableRequestGeneration.incrementAndGet()
        val job =
            scope.launch {
                if (generation != enableRequestGeneration.get()) return@launch
                val availability = withContext(persistenceDispatcher) { probeCredentialAvailability() }
                if (generation != enableRequestGeneration.get()) return@launch
                cancelCredentialRefresh()
                if (availability != AppLockCredentialAvailability.Available) {
                    if (availability == AppLockCredentialAvailability.ConfirmedUnavailable) {
                        credentialAvailable = false
                    }
                    required = false
                    persistSetting { putBoolean(REQUIRE_APP_UNLOCK_KEY, false) }
                    presentNotice(R.string.toast_app_lock_screen_lock_required)
                    clearLock()
                    return@launch
                }
                credentialAvailable = true
                required = true
                persistSetting { putBoolean(REQUIRE_APP_UNLOCK_KEY, true) }
                beginUnlockWithKnownCredential()
            }
        replaceProbeJob(enableRequestJob, enableRequestGeneration, job, generation)
    }

    fun updateDelay(delay: AppLockDelay) {
        lockDelay = delay
        persistSetting { putString(APP_LOCK_DELAY_KEY, delay.preferenceValue) }
    }

    /** Refreshes the device credential only when a lock decision actually needs it. */
    private fun refreshRequiredCredential(): Boolean {
        if (!required) return false
        refreshCredentialAvailability()
        return credentialAvailable
    }

    fun requestUnlock() {
        if (evaluationPending) return
        if (!refreshRequiredCredential()) return
        beginUnlockWithKnownCredential()
    }

    /** Starts authentication after the current lock decision has already checked the device credential. */
    private fun beginUnlockWithKnownCredential() {
        showScreen()
        if (sessions.begin()) unlockError = null
    }

    /** Publish successful authentication immediately; persist its captured grace baseline asynchronously. */
    fun markUnlockSucceeded(
        nowMillis: Long = System.currentTimeMillis(),
        dismissRetainedVisibleConversation: Boolean = true,
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ) {
        cancelCredentialRefresh()
        initialCredentialProbePending = false
        val baseline = AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)
        lastUnlockBaseline = baseline
        persistTimestamp(baseline)
        screenVisible = false
        unlockError = null
        resumeForegroundWork()
        resumeDeferredWork()
        onUnlockSucceeded(dismissRetainedVisibleConversation)
    }

    fun markUnlockFailed(message: AppText = AppText.Resource(R.string.app_lock_auth_cancelled)) {
        if (!screenVisible) return
        unlockError = message
    }

    fun shouldSecureWindowWhileBackgrounded(): Boolean = shouldSecureAppLockWindowWhileBackgrounded(required)

    /** Cancels the background TTS boundary and decides whether returning to the app shows the lock. */
    fun onAppForegrounded(nowMillis: Long = System.currentTimeMillis()) {
        ttsBoundaryJob?.cancel()
        ttsBoundaryJob = null
        notificationBackgroundedAt = null
        maybeShowForForeground(nowMillis)
        foregroundEvaluated = true
    }

    fun maybeShowForForeground(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ) {
        if (required && (initialCredentialProbePending || evaluationPending)) {
            deferForegroundDecision(nowMillis)
            return
        }
        if (!refreshRequiredCredential()) return
        evaluateForegroundWithKnownCredential(nowMillis, nowElapsedRealtime)
    }

    private fun evaluateForegroundWithKnownCredential(
        nowMillis: Long,
        nowElapsedRealtime: Long,
    ) {
        val promptActive = sessions.activeSessionId != null
        if (promptActive) showScreen()
        if (!promptActive && !sessions.consumeForegroundReturn(nowElapsedRealtime)) {
            val knownLastUnlock = lastUnlockBaseline
            if (knownLastUnlock == null) {
                deferForegroundDecision(nowMillis)
            } else if (shouldShowAt(knownLastUnlock, nowMillis, nowElapsedRealtime)) {
                beginUnlockWithKnownCredential()
            }
        }
    }

    /** Start the away-time grace period only for an authenticated, credentialed background transition. */
    fun onAppBackgrounded(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ) {
        foregroundEvaluated = false
        foregroundEvaluation?.cancel()
        sessions.clearForegroundReturn()
        notificationBackgroundedAt = null
        if (required && !initialCredentialProbePending && !evaluationPending) refreshCredentialAvailability()
        if (
            !shouldRefreshAppLockDelayBaselineOnBackground(
                requireUnlock = required,
                credentialAvailable = credentialAvailable,
                lockScreenVisible = screenVisible,
            )
        ) {
            return
        }
        notificationBackgroundedAt = nowElapsedRealtime
        // The delay means time spent away from the app, not time since the
        // last credential prompt while the user was actively reading chats.
        val baseline = AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)
        lastUnlockBaseline = baseline
        persistTimestamp(baseline)
    }

    /**
     * Re-evaluates App Lock expiry against monotonic `elapsedRealtime()` (which continues ticking during CPU sleep)
     * and stops private audio immediately if the lock or background grace boundary has elapsed.
     */
    fun enforceBackgroundAudioLockBoundary(nowElapsedRealtime: Long = elapsedRealtime()): Boolean {
        if (!required || !credentialAvailable) return true
        val allowed = isNotificationActionsAllowedAt(nowElapsedRealtime)
        if (!allowed) {
            ttsBoundaryJob?.cancel()
            ttsBoundaryJob = null
            stopPrivateAudio()
        }
        return allowed
    }

    /** Stops speech and voice playback when the configured monotonic lock delay elapses in the background. */
    fun scheduleTtsStopAtLockBoundary(nowElapsedRealtime: Long = elapsedRealtime()) {
        ttsBoundaryJob?.cancel()
        ttsBoundaryJob = null
        if (!required || !credentialAvailable) return
        val backgroundedAt = notificationBackgroundedAt
        val delayMillis = lockDelay.delayMillis
        val expiredAlready =
            backgroundedAt != null &&
                !notificationBackgroundGraceAllows(backgroundedAt, nowElapsedRealtime, lockDelay)
        if (delayMillis == 0L || expiredAlready) {
            stopPrivateAudio()
            return
        }
        val deadlineElapsedRealtime = (backgroundedAt ?: nowElapsedRealtime) + delayMillis
        ttsBoundaryJob =
            scope.launch {
                while (!appInForeground() && required && credentialAvailable) {
                    val remaining = deadlineElapsedRealtime - elapsedRealtime()
                    if (remaining <= 0L) {
                        stopPrivateAudio()
                        return@launch
                    }
                    delay(remaining.coerceAtMost(TTS_LOCK_BOUNDARY_POLL_MS))
                }
            }
    }

    /**
     * Pre-warm the Keystore-backed unlock timestamp off-main so the first foreground lock evaluation
     * is a cache hit. Assigned on Main, and only if an unlock hasn't already stamped a newer value.
     */
    fun prewarmUnlockTimestamp() {
        if (!required) return
        scope.launch {
            val warmed = withContext(Dispatchers.IO) { AppLockPreferences.readUnlockBaseline(context) }
            if (lastUnlockBaseline == null) lastUnlockBaseline = warmed
        }
    }

    private fun clearLock() {
        sessions.clear()
        screenVisible = false
        unlockError = null
        resumeDeferredWork()
    }

    private fun showScreen() {
        if (!screenVisible) onScreenShown()
        screenVisible = true
        stopPrivateAudio()
    }

    /** Stops read-aloud speech, voice-note playback, and active voice capture whenever App Lock engages (#5130). */
    private fun stopPrivateAudio() {
        stopSpeaking()
        stopVoicePlayback()
        stopVoiceRecording()
    }

    private fun shouldShowAt(
        lastUnlock: AppLockBaseline,
        nowMillis: Long,
        nowElapsedRealtime: Long,
    ): Boolean =
        shouldShowAppLock(
            requireUnlock = required,
            credentialAvailable = credentialAvailable,
            lastUnlockedAtMillis = lastUnlock.wallMillis,
            nowMillis = nowMillis,
            delay = lockDelay,
            lastUnlockedAtElapsedRealtime = lastUnlock.elapsedRealtimeMillis,
            nowElapsedRealtime = nowElapsedRealtime,
        )

    /** Keeps the screen covered until the first credential check and any unlock-time read finish on IO. */
    private fun deferForegroundDecision(nowMillis: Long) {
        if (foregroundEvaluation?.isActive == true) return
        val checkCredential = initialCredentialProbePending || evaluationPending
        cancelCredentialRefresh()
        evaluationPending = true
        showScreen()
        val cachedBaseline = lastUnlockBaseline
        foregroundEvaluation =
            scope.launch {
                val (availability, loaded) =
                    withContext(persistenceDispatcher) {
                        val availability =
                            if (checkCredential) {
                                probeCredentialAvailability()
                            } else {
                                AppLockCredentialAvailability.Available
                            }
                        val lockApplies = availability != AppLockCredentialAvailability.ConfirmedUnavailable
                        val baseline =
                            if (lockApplies) cachedBaseline ?: AppLockPreferences.readUnlockBaseline(context) else null
                        availability to baseline
                    }
                if (checkCredential) {
                    initialCredentialProbePending = false
                    credentialAvailable = availability != AppLockCredentialAvailability.ConfirmedUnavailable
                }
                evaluationPending = false
                if (loaded == null) {
                    notificationBackgroundedAt = null
                    clearLock()
                    resumeForegroundWork()
                    return@launch
                }
                val lastUnlock = lastUnlockBaseline ?: loaded.also { lastUnlockBaseline = it }
                // Re-read the clocks after IO so a grace period that expired during loading cannot dismiss the lock.
                val decisionNowMillis = maxOf(nowMillis, System.currentTimeMillis())
                if (shouldShowAt(lastUnlock, decisionNowMillis, elapsedRealtime())) {
                    beginUnlockWithKnownCredential()
                } else {
                    screenVisible = false
                    resumeForegroundWork()
                    resumeDeferredWork()
                }
            }
    }

    private fun applyCredentialAvailability(availability: AppLockCredentialAvailability) {
        initialCredentialProbePending = false
        when (availability) {
            AppLockCredentialAvailability.Available -> {
                val recovered = !credentialAvailable
                credentialAvailable = true
                if (recovered && required && appInForeground()) {
                    evaluateForegroundWithKnownCredential(
                        nowMillis = System.currentTimeMillis(),
                        nowElapsedRealtime = elapsedRealtime(),
                    )
                }
            }
            AppLockCredentialAvailability.ConfirmedUnavailable -> {
                credentialAvailable = false
                notificationBackgroundedAt = null
                clearLock()
            }
            AppLockCredentialAvailability.Indeterminate -> {
                // Fail closed when App Lock is enabled: transient or unreadable probe statuses must never unlock.
                if (required) credentialAvailable = true
            }
        }
    }

    private fun cancelCredentialRefresh() {
        credentialRefreshGeneration.incrementAndGet()
        credentialRefreshJob.getAndSet(null)?.cancel()
    }

    private fun cancelEnableRequest() {
        enableRequestGeneration.incrementAndGet()
        enableRequestJob.getAndSet(null)?.cancel()
    }

    private fun replaceProbeJob(
        slot: AtomicReference<Job?>,
        generationCounter: AtomicLong,
        job: Job,
        generation: Long,
    ) {
        while (true) {
            val previous = slot.get()
            if (generation != generationCounter.get()) {
                job.cancel()
                return
            }
            if (slot.compareAndSet(previous, job)) {
                previous?.cancel()
                return
            }
        }
    }

    /** Capture on Main; serialize before dispatch so a slower old write cannot overtake a newer event. */
    private fun persistTimestamp(value: AppLockBaseline) {
        scope.launch {
            timestampWriteMutex.withLock {
                withContext(persistenceDispatcher) {
                    val write = timestampWrite
                    if (write != null) {
                        write(value)
                    } else {
                        AppLockPreferences.writeUnlockBaseline(context, value)
                    }
                }
            }
        }
    }

    internal companion object {
        const val REQUIRE_APP_UNLOCK_KEY = "require_app_unlock"
        const val APP_LOCK_DELAY_KEY = "app_lock_delay"
        private const val TTS_LOCK_BOUNDARY_POLL_MS = 5_000L
    }
}
