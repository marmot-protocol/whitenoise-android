package dev.ipf.whitenoise.android.notifications

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canSyncNativePushImmediately
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Receives MIP-05 silent wake pushes and FCM token rotations.
 *
 * Push payloads are intentionally empty — the server just nudges the device
 * to wake up and let Marmot pull the encrypted event from the relay over
 * the existing transport. We never decrypt anything in this service; we just
 * trigger the foreground stream so the local-notification pipeline can fetch
 * and present whatever's pending.
 *
 * Token rotation is persisted to [PushTokenStore] and forwarded to the app's
 * runtime so it can re-call `upsertPushRegistration` against the MIP-05
 * server with the new value.
 */
class MarmotFirebaseMessagingService : FirebaseMessagingService() {
    /**
     * Persists a rotated FCM token and ensures MIP-05 re-registration without lazily initializing a cold
     * [WhiteNoiseAppState] on Firebase's callback thread (#5384). Routes to the warm runtime only when
     * `marmotRuntime != null && !startupAccountListPending`; otherwise atomically persists the token and
     * pending sync marker, attempts the foreground sync service, and confirms a durable WorkManager backup.
     */
    override fun onNewToken(token: String) {
        if (token.isBlank()) return
        fcmDebug { "FCM token rotated (${token.length} chars)" }
        val app = applicationContext as? WhiteNoiseApplication
        val outcome =
            handlePushTokenRotation(
                token = token,
                initializedAppState = { app?.initializedAppState() },
                canSyncImmediately = { state ->
                    runBlocking(Dispatchers.Main.immediate) { state.canSyncNativePushImmediately() }
                },
                dispatchToAppRuntime = { state, rotated -> state.onPushTokenRotated(rotated) },
                persistTokenAndPendingSync = { state, rotated ->
                    if (state != null) {
                        state.notificationDelivery.recordRotatedTokenAndPendingSync(rotated)
                    } else {
                        PushTokenStore.create(applicationContext).recordRotatedTokenAndPendingSync(rotated)
                    }
                },
                startForegroundSync = {
                    NotificationStreamForegroundService.syncNativePushRegistration(
                        applicationContext,
                        recordPendingMarker = false,
                    )
                },
                scheduleDurableSync = { initialDelayMs ->
                    NativePushRegistrationSyncScheduler.schedule(
                        applicationContext,
                        initialDelayMs = initialDelayMs,
                    )
                },
            )
        when (outcome) {
            PushTokenRotationOutcome.StorageDeferred -> Log.w(TAG, "token_rotation_deferred")
            PushTokenRotationOutcome.WorkScheduled ->
                fcmDebug { "Native-push registration sync start rejected; durable worker scheduled" }
            PushTokenRotationOutcome.ServiceStartedBackupFailed ->
                fcmDebug { "Native-push registration sync service started, but durable backup scheduling failed" }
            PushTokenRotationOutcome.ScheduleFailed ->
                fcmDebug { "Native-push registration sync start and durable worker scheduling failed" }
            PushTokenRotationOutcome.IgnoredBlank,
            PushTokenRotationOutcome.RoutedToAppRuntime,
            PushTokenRotationOutcome.ServiceStarted,
            PushTokenRotationOutcome.Superseded,
            -> Unit
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // MIP-05 wake pushes carry no display notification. If a payload
        // ever sneaks one in we still drop the server-supplied text (the
        // local pipeline owns notification text), but the wake itself
        // must always happen — an early return here would cause a missed
        // foreground-stream resync for the rest of the payload.
        if (message.notification != null) {
            fcmDebug { "Ignoring notification body on MIP-05 push" }
        }
        // A wake only reaches us because native push is registered, and native
        // push is independent of the "Keep connected" toggle — gating the wake
        // on the background-connection preference would silently drop every
        // fetch for a user who runs native push without a persistent
        // connection (the whole point of native push).
        dispatchWake(message.priority, message.originalPriority)
    }

    /** A deleted backlog is an account synchronization obligation, not a list of missing messages. */
    override fun onDeletedMessages() {
        dispatchWake(deleted = true)
    }

    /** Completes the short durable handoff before the platform callback returns. */
    private fun dispatchWake(
        priority: Int = RemoteMessage.PRIORITY_UNKNOWN,
        originalPriority: Int = priority,
        deleted: Boolean = false,
    ) {
        try {
            val app = applicationContext as? WhiteNoiseApplication ?: return
            runBlocking {
                app.pushWakeCoordinator().receive(
                    pushWakePriority(priority),
                    pushWakePriority(originalPriority),
                    deleted,
                )
            }
        } catch (_: Exception) {
            Log.w(TAG, "push_wake_dispatch_failed")
        }
    }

    companion object {
        private const val TAG = "MarmotFcmService"
    }
}

/** Terminal outcome of one [MarmotFirebaseMessagingService.onNewToken] handoff. */
internal enum class PushTokenRotationOutcome {
    IgnoredBlank,
    RoutedToAppRuntime,
    ServiceStarted,
    ServiceStartedBackupFailed,
    WorkScheduled,
    StorageDeferred,
    Superseded,
    ScheduleFailed,
}

/**
 * Coordinates one rotated FCM token without lazily constructing a cold [WhiteNoiseAppState] (#5384).
 * Routes to [WhiteNoiseAppState.onPushTokenRotated] only when an already-initialized runtime is ready
 * to sync immediately; otherwise atomically persists the token and pending marker, attempts the
 * foreground sync service, and confirms a durable WorkManager backup (delayed when the service start
 * succeeded to survive async promotion rejection and process death, or immediate when start threw).
 */
@Suppress("LongParameterList", "ReturnCount")
internal fun handlePushTokenRotation(
    token: String,
    initializedAppState: () -> WhiteNoiseAppState?,
    canSyncImmediately: (WhiteNoiseAppState) -> Boolean,
    dispatchToAppRuntime: (WhiteNoiseAppState, String) -> Unit,
    persistTokenAndPendingSync: (WhiteNoiseAppState?, String) -> Boolean,
    startForegroundSync: () -> Boolean,
    scheduleDurableSync: (initialDelayMs: Long) -> Boolean,
): PushTokenRotationOutcome {
    if (token.isBlank()) return PushTokenRotationOutcome.IgnoredBlank
    val warmAppState = initializedAppState()
    val readyForImmediateSync = warmAppState != null && canSyncImmediately(warmAppState)
    return when (decidePushTokenRotation(appRuntimeReachable = readyForImmediateSync)) {
        PushTokenRotationDispatch.ToAppRuntime -> {
            dispatchToAppRuntime(checkNotNull(warmAppState), token)
            PushTokenRotationOutcome.RoutedToAppRuntime
        }
        PushTokenRotationDispatch.PersistAndScheduleReRegistration -> {
            val retained =
                try {
                    persistTokenAndPendingSync(warmAppState, token)
                } catch (_: PushTokenStorageException) {
                    return PushTokenRotationOutcome.StorageDeferred
                }
            if (!retained) return PushTokenRotationOutcome.Superseded
            if (startForegroundSync()) {
                val backupScheduled =
                    scheduleDurableSync(NATIVE_PUSH_SYNC_FGS_BACKUP_DELAY_MS) ||
                        scheduleDurableSync(0L)
                if (backupScheduled) {
                    PushTokenRotationOutcome.ServiceStarted
                } else {
                    PushTokenRotationOutcome.ServiceStartedBackupFailed
                }
            } else if (scheduleDurableSync(0L)) {
                PushTokenRotationOutcome.WorkScheduled
            } else {
                PushTokenRotationOutcome.ScheduleFailed
            }
        }
    }
}

/**
 * How [MarmotFirebaseMessagingService.onNewToken] should handle a rotated FCM
 * token, derived from whether an already-initialized app runtime is ready to
 * sync native push immediately (#755, #5384). Each value couples token
 * persistence with scheduling native push re-registration so the two can never
 * diverge. Keeping this side-effect-free makes the contract testable without an
 * Android context. See [decidePushTokenRotation].
 */
internal sealed interface PushTokenRotationDispatch {
    /** True iff this dispatch persists the rotated token (every variant must). */
    val persistsToken: Boolean

    /** True iff this dispatch schedules native push re-registration (every variant must). */
    val schedulesReRegistration: Boolean

    /** Runtime reachable → AppState.onPushTokenRotated persists + schedules atomically. */
    data object ToAppRuntime : PushTokenRotationDispatch {
        override val persistsToken = true
        override val schedulesReRegistration = true
    }

    /**
     * Runtime unreachable → persist the token locally AND start the foreground
     * stream service, whose bootstrap re-syncs native push. #755: the old
     * fallback persisted only, stranding the MIP-05 server on a stale token.
     */
    data object PersistAndScheduleReRegistration : PushTokenRotationDispatch {
        override val persistsToken = true
        override val schedulesReRegistration = true
    }
}

/**
 * Pure mapping from "is the app runtime reachable?" to a
 * [PushTokenRotationDispatch]. Extracted from [MarmotFirebaseMessagingService.onNewToken]
 * so the #755 contract — token persistence is always coupled with scheduling
 * re-registration — is pinned by [dev.ipf.whitenoise.android.notifications.PushTokenRotationDispatchTest]
 * and cannot silently regress to a persist-only fallback.
 */
internal fun decidePushTokenRotation(appRuntimeReachable: Boolean): PushTokenRotationDispatch =
    if (appRuntimeReachable) {
        PushTokenRotationDispatch.ToAppRuntime
    } else {
        PushTokenRotationDispatch.PersistAndScheduleReRegistration
    }

private inline fun fcmDebug(message: () -> String) {
    // Debug-only so operational push logs don't ship in release logcat. See #39.
    if (BuildConfig.DEBUG) Log.d("MarmotFcmService", message())
}

/** Maps only the received platform priority into execution policy. */
internal fun pushWakePriority(priority: Int): PushWakePriority =
    when (priority) {
        RemoteMessage.PRIORITY_HIGH -> PushWakePriority.High
        RemoteMessage.PRIORITY_NORMAL -> PushWakePriority.Normal
        else -> PushWakePriority.Unknown
    }
