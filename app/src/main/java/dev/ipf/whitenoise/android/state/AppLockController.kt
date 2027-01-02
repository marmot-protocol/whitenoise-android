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
    var required by mutableStateOf(
        runCatching { preferences.getBoolean(REQUIRE_APP_UNLOCK_KEY, false) }.getOrDefault(true),
    )
        private set
    var lockDelay by mutableStateOf(
        runCatching { AppLockDelay.fromPreference(preferences.getString(APP_LOCK_DELAY_KEY, null)) }
            .getOrDefault(AppLockDelay.Immediately),
    )
        private set
    var credentialAvailable by mutableStateOf(required)
        private set
    var screenVisible by mutableStateOf(false)
        private set

    /** Changes when authentication becomes necessary, even if the app unlocks before a worker checks. */
    @Volatile
    var lockGeneration = 0L
        private set

    /**
     * Whether the lock screen is what the user sees now. [screenVisible] stays true after they leave the app without
     * unlocking, when nothing is on screen to cover (#6351). Also read off Main.
     */
    val coversApp: Boolean
        get() = screenVisible && appInForeground()

    /** Admission for foreground work that requires an unobscured screen, also read off Main. */
    val foregroundWorkAllowed: Boolean
        get() = foregroundEvaluated && appInForeground() && !screenVisible && !evaluationPending

    /** The current lifecycle edge is still within its grace interval while credentials are checked. */
    internal fun hasPendingBackgroundGrace(): Boolean =
        pendingBackgroundBaseline?.let {
            notificationBackgroundGraceAllows(it.elapsedRealtimeMillis, elapsedRealtime(), lockDelay)
        } == true

    internal val coveredForegroundReturn: Boolean
        get() = appInForeground() && evaluationPending && sessions.activeSessionId == null

    /**
     * Rechecks App Lock on IO. The action receiver and dictation service check device lock at entry
     * so admitted background work can finish on a locked device when App Lock is off.
     */
    val notificationActionsAllowed: Boolean
        get() = isNotificationActionsAllowedAt(elapsedRealtime())

    /** Re-evaluates App Lock admission against an explicit monotonic [nowElapsedRealtime] reading. */
    internal fun isNotificationActionsAllowedAt(nowElapsedRealtime: Long = elapsedRealtime()): Boolean {
        if (screenVisible || evaluationPending) return false
        val allowed =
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
        return allowed && !screenVisible && !evaluationPending
    }

    @Volatile
    private var notificationBackgroundedAt: Long? = null

    @Volatile
    private var foregroundEvaluated = false

    var unlockError by mutableStateOf<AppText?>(null)
        private set

    /** Keeps the scrim visible and the prompt deferred while the foreground decision is pending. */
    var evaluationPending by mutableStateOf(false)
        private set

    /** Wakes admission waiters when lock visibility, foreground evaluation or background grace changes. */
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

    @Volatile
    private var pendingBackgroundBaseline: AppLockBaseline? = null
    internal var verifiedBackgroundProbeGeneration: Long? = null
        private set
    private var pendingForegroundNowMillis: Long? = null
    internal val probeGeneration = AtomicLong(0L)
    internal val activeProbeJob = AtomicReference<Job?>(null)

    private val needsDeferredForegroundEvaluation: Boolean
        get() =
            initialCredentialProbePending ||
                evaluationPending ||
                pendingBackgroundBaseline != null ||
                !credentialAvailable

    /** Refreshes credentials off-main without interrupting foreground, grace or enablement decisions. */
    fun refreshCredentialAvailability() {
        if (pendingBackgroundBaseline != null) return
        when {
            evaluationPending && required && appInForeground() ->
                deferForegroundDecision(pendingForegroundNowMillis ?: currentTimeMillis(), forceRestart = true)
            enableRequestPending -> launchEnableProbe()
            else -> launchCredentialProbe(::applyCredentialAvailability)
        }
    }

    /** Verifies credentials off-main on enable. Re-enabling never drops the lock on a transient error. */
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
        lockGeneration += 1L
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

    /** Evaluates the returning foreground session and keeps the audio deadline while grace is pending. */
    fun onAppForegrounded(nowMillis: Long = System.currentTimeMillis()) {
        notificationBackgroundedAt = null
        if (pendingBackgroundBaseline != null) scheduleTtsStopAtLockBoundary() else cancelTtsBoundary()
        maybeShowForForeground(nowMillis)
        foregroundEvaluated = true
        notifyAdmissionChanged()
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

    /** Saves the background time and grants grace only after an off-main check confirms a screen lock. */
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
            val verified = availability == AppLockCredentialAvailability.Available
            if (verified) verifiedBackgroundProbeGeneration = probeGeneration.get()
            applyBackgroundGraceValidation(availability, capturedBaseline)
            pendingBackgroundBaseline = null
        }
    }

    /** Settles the background probe for the current lifecycle state, granting grace on verified credentials. */
    private fun applyBackgroundGraceValidation(
        availability: AppLockCredentialAvailability,
        capturedBaseline: AppLockBaseline,
    ) {
        val foregroundNowMillis = pendingForegroundNowMillis
        if (evaluationPending && appInForeground() && foregroundNowMillis != null) {
            cancelTtsBoundary()
            val verifiedBaseline = capturedBaseline.takeIf { availability == AppLockCredentialAvailability.Available }
            finishForegroundDecision(availability, lastUnlockBaseline, foregroundNowMillis, verifiedBaseline)
            return
        }
        when (availability) {
            AppLockCredentialAvailability.Available -> {
                credentialAvailable = true
                if (required && !appInForeground() && !screenVisible) {
                    notificationBackgroundedAt = capturedBaseline.elapsedRealtimeMillis
                    lastUnlockBaseline = capturedBaseline
                    persistTimestamp(capturedBaseline)
                    notifyAdmissionChanged()
                }
                return
            }
            AppLockCredentialAvailability.ConfirmedUnavailable -> expireBaselineForMissingCredential()
            AppLockCredentialAvailability.Indeterminate -> if (required) credentialAvailable = true
        }
        if (!appInForeground() && required) {
            cancelTtsBoundary()
            stopPrivateAudio()
        }
    }

    /** Gates new audio work during validation and stops existing playback at lock expiry. */
    fun enforceBackgroundAudioLockBoundary(nowElapsedRealtime: Long = elapsedRealtime()): Boolean {
        if (!required || !credentialAvailable) return true
        val pendingAt = pendingBackgroundBaseline?.elapsedRealtimeMillis
        val allowed = isNotificationActionsAllowedAt(nowElapsedRealtime)
        if (!allowed && !notificationBackgroundGraceAllows(pendingAt, nowElapsedRealtime, lockDelay)) {
            cancelTtsBoundary()
            stopPrivateAudio()
        }
        return allowed
    }

    /** Stops background playback at the monotonic deadline, even while credential validation is pending. */
    fun scheduleTtsStopAtLockBoundary(nowElapsedRealtime: Long = elapsedRealtime()) {
        cancelTtsBoundary()
        if (!required || !credentialAvailable) return
        val graceStart = notificationBackgroundedAt ?: pendingBackgroundBaseline?.elapsedRealtimeMillis
        if (graceStart == null || !notificationBackgroundGraceAllows(graceStart, nowElapsedRealtime, lockDelay)) {
            stopPrivateAudio()
            return
        }
        val deadlineElapsedRealtime = graceStart + lockDelay.delayMillis
        ttsBoundaryJob =
            scope.launch {
                while (required && credentialAvailable) {
                    if (appInForeground() && pendingBackgroundBaseline == null) break
                    val remaining = deadlineElapsedRealtime - elapsedRealtime()
                    if (remaining <= 0L) {
                        stopPrivateAudio()
                        return@launch
                    }
                    delay(remaining.coerceAtMost(TTS_LOCK_BOUNDARY_POLL_MS))
                }
            }
    }

    /** Retires the playback deadline when normal foreground admission or a terminal stop takes over. */
    private fun cancelTtsBoundary() {
        ttsBoundaryJob?.cancel()
        ttsBoundaryJob = null
    }

    /** Pre-warms the unlock baseline off-main and preserves any newer baseline recorded during the read. */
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

    /** Covers private content immediately and stops playback when the lock engages. */
    private fun showScreen(stopAudio: Boolean = true) {
        if (!screenVisible) onScreenShown()
        screenVisible = true
        notifyAdmissionChanged()
        if (stopAudio) stopPrivateAudio()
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

    /** Keeps the screen covered while the current probe or a new foreground read resolves grace. */
    private fun deferForegroundDecision(
        nowMillis: Long,
        forceRestart: Boolean = false,
    ) {
        val continueProbe = !forceRestart && foregroundEvaluationActive && activeProbeJob.get()?.isActive == true
        val awaitingBackgroundProbe = pendingBackgroundBaseline != null
        if (continueProbe || (evaluationPending && awaitingBackgroundProbe)) return
        pendingForegroundNowMillis = nowMillis
        evaluationPending = true
        showScreen(stopAudio = !awaitingBackgroundProbe)
        if (awaitingBackgroundProbe) return
        foregroundEvaluationActive = true
        enableRequestPending = false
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
                finishForegroundDecision(availability, loaded, nowMillis)
            }
        replaceActiveProbe(job, generation)
    }

    /** Finishes a covered foreground decision using both wall-clock samples and the current monotonic time. */
    private fun finishForegroundDecision(
        availability: AppLockCredentialAvailability,
        loaded: AppLockBaseline?,
        nowMillis: Long,
        verifiedBackground: AppLockBaseline? = null,
    ) {
        foregroundEvaluationActive = false
        initialCredentialProbePending = false
        credentialAvailable = availability != AppLockCredentialAvailability.ConfirmedUnavailable
        evaluationPending = false
        if (!credentialAvailable) {
            expireBaselineForMissingCredential()
            return
        }
        val lastUnlock = verifiedBackground ?: lastUnlockBaseline ?: loaded ?: AppLockBaseline.Expired
        lastUnlockBaseline = lastUnlock
        val nowElapsedRealtime = elapsedRealtime()
        if (shouldShowAt(lastUnlock, nowMillis, nowElapsedRealtime) ||
            shouldShowAt(lastUnlock, currentTimeMillis(), nowElapsedRealtime)
        ) {
            beginUnlockWithKnownCredential()
            return
        }
        verifiedBackground?.let(::persistTimestamp)
        screenVisible = false
        notifyAdmissionChanged()
        resumeForegroundWork()
        resumeDeferredWork()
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
