package dev.ipf.whitenoise.android.notifications

import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.acceptPushWakeRecovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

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
    override fun onNewToken(token: String) {
        fcmDebug { "FCM token rotated (${token.length} chars)" }
        val app = applicationContext as? WhiteNoiseApplication
        when (decidePushTokenRotation(appRuntimeReachable = app != null)) {
            // AppState.onPushTokenRotated persists the token AND schedules a
            // native-push re-sync atomically, so route the whole rotation through it.
            PushTokenRotationDispatch.ToAppRuntime -> app!!.appState.onPushTokenRotated(token)
            // Fallback for when applicationContext can't resolve to
            // WhiteNoiseApplication (early process init, restricted context,
            // teardown): persist the token *and* nudge the runtime to
            // re-register. #755 — persisting alone left the MIP-05 server on a
            // stale token until a later foreground sync. Starting the
            // foreground stream service bootstraps AppState off this Firebase
            // background thread; that bootstrap runs
            // syncNativePushRegistrationIfEnabled() so the rotated token reaches
            // the push server.
            PushTokenRotationDispatch.PersistAndScheduleReRegistration -> {
                try {
                    PushTokenStore.create(applicationContext).setToken(token)
                } catch (_: PushTokenStorageException) {
                    Log.w(TAG, "token_rotation_deferred")
                    return
                }
                val scheduled = NotificationStreamForegroundService.syncNativePushRegistration(applicationContext)
                if (!scheduled) {
                    fcmDebug { "Native-push registration sync start rejected; durable retry recorded" }
                }
            }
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

/**
 * How [MarmotFirebaseMessagingService.onNewToken] should handle a rotated FCM
 * token, derived only from whether the app runtime ([WhiteNoiseApplication]) is
 * reachable from `applicationContext`. Each value couples token persistence
 * with scheduling native push re-registration so the two can never diverge.
 * Keeping this side-effect-free makes the #755 invariant testable without an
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

/** Received priority is policy; original priority is diagnostic evidence only. */
internal enum class PushWakePriority { High, Normal, Unknown }

/** Terminal dispatch acknowledgement; failures never masquerade as durable handoffs. */
internal enum class PushWakeDispatch { Owner, Service, Scheduled, PersistenceFailed, ScheduleFailed, Exhausted }

/** Shared callback boundary, with injectable ownership and platform dispatch seams. */
internal class PushWakeRecoveryCoordinator(
    private val store: PushTokenStore,
    private val acceptOwner: suspend () -> Boolean,
    private val startService: () -> Boolean,
    private val schedule: (Boolean) -> Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** Records first, then transfers responsibility to an explicit owner or confirmed durable work. */
    suspend fun receive(
        priority: PushWakePriority,
        originalPriority: PushWakePriority = priority,
        deleted: Boolean = false,
    ): PushWakeDispatch {
        PushWakeDiagnostics.received(priority, originalPriority, deleted)
        val now = nowMs()
        val persisted = store.recordPendingPushWakeCatchUpAndAdmitEpisode(now)
        val ready = store.pushWakeRetryDelay(now) == 0L
        val highPriority = !deleted && priority == PushWakePriority.High
        return when {
            !persisted -> {
                PushWakeDiagnostics.event(PushWakeEvent.PersistenceFailed)
                PushWakeDispatch.PersistenceFailed
            }
            store.pushWakeAttempts() >= PUSH_WAKE_MAX_ATTEMPTS -> PushWakeDispatch.Exhausted
            ready && acceptOwner() -> {
                PushWakeDiagnostics.event(PushWakeEvent.OwnerAccepted)
                PushWakeDispatch.Owner
            }
            ready && highPriority && runCatching(startService).getOrDefault(false) -> {
                PushWakeDiagnostics.event(PushWakeEvent.ServiceAccepted)
                PushWakeDispatch.Service
            }
            schedule(highPriority) -> PushWakeDispatch.Scheduled
            else -> PushWakeDispatch.ScheduleFailed
        }
    }
}

/** Uses regular work on API 30 so recovery never needs another foreground-service exemption. */
internal fun mayExpeditePushWake(
    requested: Boolean,
    sdk: Int,
): Boolean = requested && sdk >= Build.VERSION_CODES.S

/** Resolves process-owned seams without constructing a second native runtime. */
internal fun WhiteNoiseApplication.pushWakeCoordinator(): PushWakeRecoveryCoordinator =
    PushWakeRecoveryCoordinator(
        store = PushTokenStore.create(this),
        acceptOwner = {
            withContext(Dispatchers.Main.immediate) { initializedAppState()?.acceptPushWakeRecovery() == true }
        },
        startService = { NotificationStreamForegroundService.start(this, ForegroundStartTrigger.PushWake) },
        schedule = { PushWakeRecoveryScheduler.schedule(this, it) },
    )
