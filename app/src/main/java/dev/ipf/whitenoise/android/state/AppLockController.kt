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
import kotlinx.coroutines.flow.MutableStateFlow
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
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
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

    /** Monotonic revision bumped whenever lock visibility or pending foreground evaluation settles on Main. */
    internal val admissionRevision = MutableStateFlow(0L)

    val sessions = AppUnlockSessionController()
    val promptRequestId: Long
        get() = sessions.latestSessionId

    // Null until an event captures it or the secure store has been read.
    private var lastUnlockBaseline: AppLockBaseline? = null
    private val timestampWriteMutex = Mutex()
    private var ttsBoundaryJob: Job? = null
    private var initialCredentialProbePending = required
    private var foregroundEvaluationActive = false
    private var enableRequestPending = false
    private var pendingBackgroundBaseline: AppLockBaseline? = null
    private var pendingForegroundNowMillis: Long? = null
    private val probeGeneration = AtomicLong(0L)
    private val activeProbeJob = AtomicReference<Job?>(null)

    private val hasPendingProbeEvaluation: Boolean
        get() = initialCredentialProbePending || evaluationPending || pendingBackgroundBaseline != null

    private val needsDeferredForegroundEvaluation: Boolean
        get() = hasPendingProbeEvaluation || !credentialAvailable

    /**
     * Probes device credentials off-main under the unified probe generation, preserving any in-flight
     * foreground cover, pending background grace validation, or pending enable request.
     */
    fun refreshCredentialAvailability() {
        val pendingBackground = pendingBackgroundBaseline
        when {
            evaluationPending && required && appInForeground() ->
                deferForegroundDecision(pendingForegroundNowMillis ?: currentTimeMillis(), forceRestart = true)
            pendingBackground != null && canGrantPendingBackgroundGrace() ->
                launchBackgroundGraceProbe(pendingBackground)
            enableRequestPending -> launchEnableProbe()
            else -> launchCredentialProbe(::applyCredentialAvailability)
        }
    }

    /**
     * Enables or disables App Lock. Enabling verifies credentials off-main and is idempotent when
     * App Lock is already enabled so transient probe errors cannot disable an active lock.
     */
    fun updateRequired(enabled: Boolean) {
        if (enabled && required) {
            refreshCredentialAvailability()
            return
        }
        cancelActiveProbe()
        evaluationPending = false
        foregroundEvaluationActive = false
        pendingBackgroundBaseline = null
        initialCredentialProbePending = false
        if (!enabled) {
            enableRequestPending = false
            required = false
            persistSetting { putBoolean(REQUIRE_APP_UNLOCK_KEY, false) }
            clearLock()
            return
        }
        launchEnableProbe()
    }

    /** Probes credentials off-main before enabling App Lock; refuses unconfirmed or unavailable credentials. */
    private fun launchEnableProbe() {
        pendingBackgroundBaseline = null
        enableRequestPending = true
        launchCredentialProbe { availability ->
            enableRequestPending = false
            if (availability != AppLockCredentialAvailability.Available) {
                if (availability == AppLockCredentialAvailability.ConfirmedUnavailable) credentialAvailable = false
                required = false
                persistSetting { putBoolean(REQUIRE_APP_UNLOCK_KEY, false) }
                presentNotice(R.string.toast_app_lock_screen_lock_required)
                clearLock()
                return@launchCredentialProbe
            }
            credentialAvailable = true
            required = true
            persistSetting { putBoolean(REQUIRE_APP_UNLOCK_KEY, true) }
            beginUnlockWithKnownCredential()
        }
    }

    /** Runs one off-main credential probe under the unified probe generation and drops stale results. */
    private fun launchCredentialProbe(onResult: (AppLockCredentialAvailability) -> Unit) {
        val generation = probeGeneration.incrementAndGet()
        val job =
            scope.launch {
                if (generation != probeGeneration.get()) return@launch
                val availability = withContext(persistenceDispatcher) { probeCredentialAvailability() }
                if (generation != probeGeneration.get()) return@launch
                onResult(availability)
            }
        replaceActiveProbe(job, generation)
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
        cancelActiveProbe()
        evaluationPending = false
        foregroundEvaluationActive = false
        enableRequestPending = false
        pendingBackgroundBaseline = null
        initialCredentialProbePending = false
        val baseline = AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)
        lastUnlockBaseline = baseline
        persistTimestamp(baseline)
        screenVisible = false
        unlockError = null
        notifyAdmissionChanged()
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

    /** Evaluates whether returning to the foreground must show App Lock or defer while probing off-main. */
    fun maybeShowForForeground(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ) {
        if (required && needsDeferredForegroundEvaluation) {
            deferForegroundDecision(nowMillis)
            return
        }
        if (!refreshRequiredCredential()) return
        evaluateForegroundWithKnownCredential(nowMillis, nowElapsedRealtime)
    }

    /** Applies the foreground lock policy using the current known credential state and grace baseline. */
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

    /**
     * Captures the lifecycle-edge timestamp and grants away-time grace only after an off-main
     * credential probe confirms the device still has an active screen lock.
     */
    fun onAppBackgrounded(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ) {
        foregroundEvaluated = false
        if (evaluationPending || pendingBackgroundBaseline != null) {
            cancelActiveProbe()
            foregroundEvaluationActive = false
            pendingBackgroundBaseline = null
        }
        sessions.clearForegroundReturn()
        notificationBackgroundedAt = null
        if (!required || initialCredentialProbePending || evaluationPending) return
        if (!shouldRefreshAppLockDelayBaselineOnBackground(required, credentialAvailable, screenVisible)) {
            refreshCredentialAvailability()
            return
        }
        // The delay means time spent away from the app; capture at the lifecycle edge and validate off-main.
        val capturedBaseline = AppLockBaseline(nowMillis.coerceAtLeast(0L), nowElapsedRealtime)
        launchBackgroundGraceProbe(capturedBaseline)
    }

    /** Validates credentials off-main before granting away-time grace from [capturedBaseline]. */
    private fun launchBackgroundGraceProbe(capturedBaseline: AppLockBaseline) {
        pendingBackgroundBaseline = capturedBaseline
        launchCredentialProbe { availability ->
            pendingBackgroundBaseline = null
            applyBackgroundGraceValidation(availability, capturedBaseline)
        }
    }

    /** Applies an off-main background validation result without leaking grace after credential removal. */
    private fun applyBackgroundGraceValidation(
        availability: AppLockCredentialAvailability,
        capturedBaseline: AppLockBaseline,
    ) {
        initialCredentialProbePending = false
        when (availability) {
            AppLockCredentialAvailability.Available -> {
                credentialAvailable = true
                if (!canGrantPendingBackgroundGrace()) return
                notificationBackgroundedAt = capturedBaseline.elapsedRealtimeMillis
                lastUnlockBaseline = capturedBaseline
                persistTimestamp(capturedBaseline)
            }
            AppLockCredentialAvailability.ConfirmedUnavailable -> expireBaselineForMissingCredential()
            AppLockCredentialAvailability.Indeterminate -> {
                // Fail closed: never grant fresh grace or persist a baseline on an unverified probe.
                if (required) credentialAvailable = true
                if (!appInForeground() && required) {
                    ttsBoundaryJob?.cancel()
                    ttsBoundaryJob = null
                    stopPrivateAudio()
                }
            }
        }
    }

    private fun canGrantPendingBackgroundGrace(): Boolean = required && !appInForeground() && !screenVisible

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
        notifyAdmissionChanged()
        resumeDeferredWork()
    }

    private fun showScreen() {
        if (!screenVisible) onScreenShown()
        screenVisible = true
        notifyAdmissionChanged()
        stopPrivateAudio()
    }

    private fun notifyAdmissionChanged() {
        admissionRevision.value += 1L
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

    /** Keeps the screen covered until credential probing and any unlock-time read finish off-main. */
    private fun deferForegroundDecision(
        nowMillis: Long,
        forceRestart: Boolean = false,
    ) {
        if (!forceRestart && foregroundEvaluationActive && activeProbeJob.get()?.isActive == true) return
        pendingForegroundNowMillis = nowMillis
        pendingBackgroundBaseline = null
        evaluationPending = true
        foregroundEvaluationActive = true
        enableRequestPending = false
        showScreen()
        val cachedBaseline = lastUnlockBaseline
        val generation = probeGeneration.incrementAndGet()
        val job =
            scope.launch {
                if (generation != probeGeneration.get()) return@launch
                val (availability, loaded) =
                    withContext(persistenceDispatcher) {
                        val availability = probeCredentialAvailability()
                        val lockApplies = availability != AppLockCredentialAvailability.ConfirmedUnavailable
                        val baseline =
                            if (lockApplies) cachedBaseline ?: AppLockPreferences.readUnlockBaseline(context) else null
                        availability to baseline
                    }
                if (generation != probeGeneration.get()) return@launch
                foregroundEvaluationActive = false
                initialCredentialProbePending = false
                credentialAvailable = availability != AppLockCredentialAvailability.ConfirmedUnavailable
                evaluationPending = false
                if (loaded == null) {
                    expireBaselineForMissingCredential()
                    return@launch
                }
                val lastUnlock = lastUnlockBaseline ?: loaded.also { lastUnlockBaseline = it }
                // Check pre-IO and post-IO wall clocks so forward expiry or rollback during IO expires grace.
                val postIoNowMillis = currentTimeMillis()
                val postIoElapsedRealtime = elapsedRealtime()
                val expired =
                    shouldShowAt(lastUnlock, nowMillis, postIoElapsedRealtime) ||
                        shouldShowAt(lastUnlock, postIoNowMillis, postIoElapsedRealtime)
                if (expired) {
                    beginUnlockWithKnownCredential()
                } else {
                    screenVisible = false
                    notifyAdmissionChanged()
                    resumeForegroundWork()
                    resumeDeferredWork()
                }
            }
        replaceActiveProbe(job, generation)
    }

    /** Applies an off-main credential probe result, failing closed on indeterminate statuses. */
    private fun applyCredentialAvailability(availability: AppLockCredentialAvailability) {
        initialCredentialProbePending = false
        when (availability) {
            AppLockCredentialAvailability.Available -> applyRecoveredCredentialAvailability()
            AppLockCredentialAvailability.ConfirmedUnavailable -> expireBaselineForMissingCredential()
            AppLockCredentialAvailability.Indeterminate -> {
                // Fail closed when App Lock is enabled: transient or unreadable probe statuses must never unlock.
                if (required) applyRecoveredCredentialAvailability()
            }
        }
    }

    /** Clears an active lock and expires any stored grace baseline once credential removal is confirmed. */
    private fun expireBaselineForMissingCredential() {
        val wasVisible = screenVisible
        evaluationPending = false
        foregroundEvaluationActive = false
        pendingBackgroundBaseline = null
        credentialAvailable = false
        notificationBackgroundedAt = null
        if (required && lastUnlockBaseline != AppLockBaseline.Expired) {
            lastUnlockBaseline = AppLockBaseline.Expired
            persistTimestamp(AppLockBaseline.Expired)
        }
        clearLock()
        if (wasVisible) resumeForegroundWork()
    }

    /** Marks credentials available and re-evaluates foreground lock when recovering from ConfirmedUnavailable. */
    private fun applyRecoveredCredentialAvailability() {
        val recovered = !credentialAvailable
        credentialAvailable = true
        if (recovered && required && appInForeground()) {
            evaluateForegroundWithKnownCredential(currentTimeMillis(), elapsedRealtime())
        }
    }

    /** Invalidates the current probe generation and cancels any in-flight credential probe. */
    private fun cancelActiveProbe() {
        probeGeneration.incrementAndGet()
        activeProbeJob.getAndSet(null)?.cancel()
    }

    /** Installs [job] as the active probe only if [generation] is still the newest probe generation. */
    private fun replaceActiveProbe(
        job: Job,
        generation: Long,
    ) {
        while (true) {
            val previous = activeProbeJob.get()
            if (generation != probeGeneration.get()) {
                job.cancel()
                return
            }
            if (activeProbeJob.compareAndSet(previous, job)) {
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
                    timestampWrite?.invoke(value) ?: AppLockPreferences.writeUnlockBaseline(context, value)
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
