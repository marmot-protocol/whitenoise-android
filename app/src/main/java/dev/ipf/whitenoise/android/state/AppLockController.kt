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
import kotlinx.coroutines.Job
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
    internal val persistenceDispatcher: CoroutineDispatcher,
    internal val appInForeground: () -> Boolean,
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
    internal val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
    private val probeCredentialAvailability: () -> AppLockCredentialAvailability = {
        probeAppLockCredentialAvailability(context)
    },
    passcodeOwner: AppLockPasscodeOwner = AppLockPasscodeOwner.create(context, persistenceDispatcher),
) {
    var required by mutableStateOf(preferences.appLockRequired())
        private set
    internal val passcode =
        AppLockPasscodeController(
            preferences,
            scope,
            persistenceDispatcher,
            passcodeOwner,
            required,
            elapsedRealtime,
            onPolicyUncertain = ::coverUncertainPolicy,
            onVerificationStorageUnavailable = ::coverUnavailablePasscode,
        )
    val method: AppLockMethod get() = passcode.method
    val usesPasscodeCover: Boolean get() = required && passcode.usesPasscodeCover
    internal var foregroundAccessGeneration = 0L
        private set
    internal val deviceCredentialAvailable: Boolean
        get() = if (usesPasscodeCover) lastDeviceCredentialAvailable else credentialAvailable
    private var lastDeviceCredentialAvailable by mutableStateOf(required)
    var lockDelay by mutableStateOf(
        runCatching { AppLockDelay.fromPreference(preferences.getString(APP_LOCK_DELAY_KEY, null)) }
            .getOrDefault(AppLockDelay.Immediately),
    )
        private set
    var credentialAvailable by mutableStateOf(required)
        private set
    var screenVisible by mutableStateOf(false)
        private set

    /** Admission for foreground work that requires an unobscured screen, also read off Main. */
    val foregroundWorkAllowed: Boolean
        get() =
            foregroundEvaluated &&
                appInForeground() &&
                !screenVisible &&
                !evaluationPending &&
                !(usesPasscodeCover && passcode.storageUnavailable)

    /**
     * Rechecks App Lock on IO. The action receiver and dictation service check device lock at entry
     * so admitted background work can finish on a locked device when App Lock is off.
     */
    val notificationActionsAllowed: Boolean
        get() = isNotificationActionsAllowedAt(elapsedRealtime())

    /** Re-evaluates App Lock admission against an explicit monotonic [nowElapsedRealtime] reading. */
    internal fun isNotificationActionsAllowedAt(nowElapsedRealtime: Long = elapsedRealtime()): Boolean {
        val unavailable = usesPasscodeCover && passcode.storageUnavailable
        if (screenVisible || evaluationPending || unavailable) return false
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
    internal var notificationBackgroundedAt: Long? = null
        private set

    @Volatile
    private var foregroundEvaluated = false

    var unlockError by mutableStateOf<AppText?>(null)
        private set

    /** Keeps the scrim visible and the prompt deferred while the foreground decision is pending. */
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
    internal var ttsBoundaryJob: Job? = null
    private var initialCredentialProbePending = required
    private var foregroundEvaluationActive = false
    private var enableRequestPending = false

    @Volatile
    internal var pendingBackgroundBaseline: AppLockBaseline? = null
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
        if (passcode.usesPasscodeCover) return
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
        } else {
            launchEnableProbe()
        }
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
        passcode.onUnlockSucceeded()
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
        if (!usesPasscodeCover) notificationBackgroundedAt = null
        if (pendingBackgroundBaseline == null && notificationBackgroundedAt == null) cancelTtsBoundary()
        maybeShowForForeground(nowMillis)
        foregroundEvaluated = true
    }

    /** Evaluates whether returning to the foreground must show App Lock or defer while probing off-main. */
    fun maybeShowForForeground(
        nowMillis: Long = System.currentTimeMillis(),
        nowElapsedRealtime: Long = SystemClock.elapsedRealtime(),
    ) {
        if (required && (needsDeferredForegroundEvaluation || usesPasscodeCover)) {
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
        if (usesPasscodeCover && passcode.storageUnavailable) {
            coverUnavailablePasscode()
            return
        }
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
        foregroundAccessGeneration++
        passcode.checkpointOnBackground()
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

    /** Covers private content immediately and stops playback when the lock engages. */
    private fun showScreen(stopAudio: Boolean = true) {
        if (!screenVisible) {
            foregroundAccessGeneration++
            onScreenShown()
        }
        screenVisible = true
        notifyAdmissionChanged()
        if (stopAudio) stopPrivateAudio()
    }

    private fun notifyAdmissionChanged() {
        admissionRevision.value += 1L
    }

    /** Stops read-aloud speech, voice-note playback, and active voice capture whenever App Lock engages (#5130). */
    internal fun stopPrivateAudio() {
        stopSpeaking()
        stopVoicePlayback()
        stopVoiceRecording()
    }

    /** Check the grace period against both clocks using one captured baseline. */
    private fun shouldShowAt(
        lastUnlock: AppLockBaseline,
        nowMillis: Long,
        nowElapsedRealtime: Long,
    ): Boolean =
        shouldShowAppLock(
            required,
            credentialAvailable,
            lastUnlock.wallMillis,
            nowMillis,
            lockDelay,
            lastUnlock.elapsedRealtimeMillis,
            nowElapsedRealtime,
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
        showScreen(stopAudio = !preserveAudioDuringValidation())
        if (awaitingBackgroundProbe) return
        foregroundEvaluationActive = true
        enableRequestPending = false
        launchCredentialProbeWithBaseline(lastUnlockBaseline) { availability, baseline ->
            finishForegroundDecision(availability, baseline, nowMillis)
        }
    }

    /** Finishes a covered foreground decision using both wall-clock samples and the current monotonic time. */
    private fun finishForegroundDecision(
        availability: AppLockCredentialAvailability,
        loaded: AppLockBaseline?,
        nowMillis: Long,
        verifiedBackground: AppLockBaseline? = null,
    ) {
        foregroundEvaluationActive = false
        notificationBackgroundedAt = null
        cancelTtsBoundary()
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
        if (required && appInForeground() && recovered) {
            evaluateForegroundWithKnownCredential(currentTimeMillis(), elapsedRealtime())
        }
    }

    /** Capture on Main; serialize before dispatch so a slower old write cannot overtake a newer event. */
    internal fun persistTimestamp(value: AppLockBaseline) {
        scope.launch {
            timestampWriteMutex.withLock {
                withContext(persistenceDispatcher) {
                    timestampWrite?.invoke(value) ?: AppLockPreferences.writeUnlockBaseline(context, value)
                }
            }
        }
    }

    /** Release deferred work only after clearing the prompt and the cover together. */
    internal fun clearLock() {
        sessions.clear()
        passcode.onUnlockSucceeded()
        screenVisible = false
        unlockError = null
        notifyAdmissionChanged()
        resumeDeferredWork()
    }

    /** Apply a persisted method change and invalidate pending decisions from the previous method. */
    internal fun commitPasscodePolicyState(
        newRequired: Boolean,
        recordFreshBaseline: Boolean,
        clearCover: Boolean,
    ) {
        evaluationPending = false
        foregroundEvaluationActive = false
        enableRequestPending = false
        pendingBackgroundBaseline = null
        initialCredentialProbePending = false
        required = newRequired
        credentialAvailable = newRequired || lastDeviceCredentialAvailable
        if (recordFreshBaseline) {
            val baseline = AppLockBaseline(currentTimeMillis().coerceAtLeast(0L), elapsedRealtime())
            lastUnlockBaseline = baseline
            persistTimestamp(baseline)
        }
        if (clearCover) clearLock()
    }

    /** Keep a newer unlock or expiry if the background read finishes late. */
    internal fun prewarmBaselineIfUnset(warmed: AppLockBaseline) {
        if (lastUnlockBaseline == null) lastUnlockBaseline = warmed
    }

    /** Track the alternative device method independently of passcode availability. */
    internal fun updateLastDeviceCredentialAvailable(available: Boolean) {
        lastDeviceCredentialAvailable = available
    }

    /** Clear the previous attempt message when the countdown takes over. */
    internal fun clearUnlockError() {
        unlockError = null
    }

    /** Rejects an unlock result after the app leaves the foreground or begins a new lock evaluation. */
    internal fun canCommitPasscodeUnlock(): Boolean {
        val awaitingPasscode = screenVisible && !evaluationPending && usesPasscodeCover
        return appInForeground() && awaitingPasscode
    }

    /** Keeps the cover active if a policy edit could not be reconciled with persistent storage. */
    private fun coverUncertainPolicy() {
        required = true
        coverUnavailablePasscode()
    }

    /** Revokes existing grace and locks private surfaces after a passcode storage error. */
    internal fun coverUnavailablePasscode() {
        if (usesPasscodeCover) expireGraceAndRequireUnlock()
    }

    /** Cover private surfaces and require fresh authentication with the current method. */
    internal fun expireGraceAndRequireUnlock() {
        cancelActiveProbe()
        sessions.clear()
        notificationBackgroundedAt = null
        lastUnlockBaseline = AppLockBaseline.Expired
        persistTimestamp(AppLockBaseline.Expired)
        commitPasscodePolicyState(newRequired = true, recordFreshBaseline = false, clearCover = false)
        cancelTtsBoundary()
        beginUnlockWithKnownCredential()
    }

    internal val probeDeviceCredentialAvailability get() = probeCredentialAvailability
    internal val lockContext: Context get() = context
    internal val lockScope: CoroutineScope get() = scope

    internal companion object {
        const val REQUIRE_APP_UNLOCK_KEY = "require_app_unlock"
        const val APP_LOCK_DELAY_KEY = "app_lock_delay"
    }
}
