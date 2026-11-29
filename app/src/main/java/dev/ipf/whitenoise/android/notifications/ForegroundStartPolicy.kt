package dev.ipf.whitenoise.android.notifications

import android.content.pm.ServiceInfo

/**
 * A token-rotation fallback should not turn a one-shot re-registration nudge
 * into a persistent background connection notification unless the user already
 * enabled keep-connected. Existing stream starts keep their prior behavior.
 */
internal fun shouldStopAfterNativePushRegistrationSync(
    syncRequested: Boolean,
    backgroundConnectionEnabled: Boolean,
): Boolean =
    shouldStopAfterOneShotForegroundStart(
        oneShotRequested = syncRequested,
        backgroundConnectionEnabled = backgroundConnectionEnabled,
    )

internal fun shouldHoldPushWakeLock(trigger: ForegroundStartTrigger): Boolean =
    trigger == ForegroundStartTrigger.PushWake

internal fun shouldRecordPendingPushWakeCatchUp(
    trigger: ForegroundStartTrigger,
    foregroundStartAccepted: Boolean,
): Boolean = trigger == ForegroundStartTrigger.PushWake && !foregroundStartAccepted

internal fun shouldStopStickySystemWakeRestart(
    hasIntent: Boolean,
    trigger: ForegroundStartTrigger,
    backgroundConnectionEnabled: Boolean,
): Boolean = !hasIntent && trigger == ForegroundStartTrigger.SystemWake && !backgroundConnectionEnabled

/**
 * The pure decision about how [NotificationStreamForegroundService.onStartCommand] should proceed,
 * derived only from whether the foreground start succeeded, whether a bootstrap
 * is already in flight, and whether this intent is a one-shot native-push sync.
 * Each value maps 1:1 to an action in onStartCommand; keeping this side-effect-free
 * makes the truth table testable without an Android context. See #164 and #158.
 */
internal sealed interface ForegroundStartDecision {
    /** start-foreground succeeded, no bootstrap in flight → launch a new bootstrap, START_STICKY. */
    data object BootstrapAndKeep : ForegroundStartDecision

    /** start-foreground succeeded, bootstrap already active → do nothing extra, START_STICKY. */
    data object KeepRunningExistingBootstrap : ForegroundStartDecision

    /** Background-connection foreground start rejected → notify AppState, stopSelf, START_NOT_STICKY. */
    data object RejectBackgroundConnectionStartAndStop : ForegroundStartDecision

    /** One-shot native-push sync foreground start rejected → stopSelf only, START_NOT_STICKY. */
    data object RejectNativePushSyncAndStop : ForegroundStartDecision
}

/**
 * Pure mapping from the observable start state to a [ForegroundStartDecision].
 * Extracted from onStartCommand so the rejection-notification contract (#164),
 * the sync-only rejection contract (#755), and the bootstrap-dedupe idempotency
 * contract are pinned by [ForegroundStartDecisionTest] and cannot silently
 * regress in a refactor.
 */
internal fun decideForegroundStart(
    startForegroundSucceeded: Boolean,
    bootstrapInFlight: Boolean,
    syncNativePushRegistrationRequested: Boolean,
): ForegroundStartDecision =
    when {
        !startForegroundSucceeded && syncNativePushRegistrationRequested ->
            ForegroundStartDecision.RejectNativePushSyncAndStop
        !startForegroundSucceeded -> ForegroundStartDecision.RejectBackgroundConnectionStartAndStop
        bootstrapInFlight -> ForegroundStartDecision.KeepRunningExistingBootstrap
        else -> ForegroundStartDecision.BootstrapAndKeep
    }

internal fun shouldReconcileBackgroundConnectionRejection(trigger: ForegroundStartTrigger): Boolean =
    trigger == ForegroundStartTrigger.UserToggle

internal fun foregroundServiceTypeForTrigger(trigger: ForegroundStartTrigger): Int =
    when (trigger) {
        // Android 14+ forbids BOOT_COMPLETED / MY_PACKAGE_REPLACED starts for
        // remoteMessaging foreground services. The user-enabled persistent
        // encrypted-message connection still needs to come back after those
        // system wakes, so only that path uses the manifest-declared specialUse
        // type; user and FCM starts keep the narrower remoteMessaging type.
        ForegroundStartTrigger.SystemWake -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        ForegroundStartTrigger.UserToggle,
        ForegroundStartTrigger.PushWake,
        ForegroundStartTrigger.CapabilityFallback,
        -> ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
    }
