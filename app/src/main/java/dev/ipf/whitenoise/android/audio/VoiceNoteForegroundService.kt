package dev.ipf.whitenoise.android.audio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.NotificationStreamForegroundService
import dev.ipf.whitenoise.android.notifications.isNotificationDeviceLocked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Presents the active take through the same foreground record used by dictation. */
internal class VoiceNoteForegroundService(
    private val service: NotificationStreamForegroundService,
) {
    var notification: Notification? = null
        private set
    val serviceType: Int
        get() =
            if (notification == null) {
                0
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }

    private var recorder: VoiceRecordingController? = null
    private var observer: Job? = null

    /** Routes voice-note foreground commands while satisfying any unmet start deadline. */
    @Suppress("ReturnCount") // Stale actions and failed promotion end without observation.
    fun onCommand(
        intent: Intent,
        startId: Int,
        scope: CoroutineScope,
    ) {
        val token = intent.getStringExtra(EXTRA_TOKEN)
        val owner = ownerResolver(service)
        val current = token?.let { owner?.foregroundRecorder(it) }
        if (intent.action != ACTION_START) {
            if (current != null && current === recorder) {
                when (intent.action) {
                    ACTION_STOP -> current.stop()
                    ACTION_DISCARD -> if (!isDiscardBlockedByLock()) current.cancel()
                }
            } else {
                service.foreground.stopIfIdleWithoutPlaceholder(startId)
            }
            return
        }
        service.foreground.noteForegroundStartPending(startId)
        if (token == null || current == null || !current.isRecording) {
            service.foreground.releaseVoice(startId, satisfyStartDeadline = true)
            return
        }

        val promoted =
            runCatching {
                val card = buildNotification(token)
                service.foreground.promoteVoice(card)
                notification = card
            }.isSuccess
        if (!promoted) {
            service.foreground.releaseVoice(startId, satisfyStartDeadline = true)
            current.interrupt()
            return
        }

        observer?.cancel()
        recorder = current
        observer =
            scope.launch {
                snapshotFlow { !current.isRecording && !current.isFinalizing }.first { it }
                recorder = null
                notification = null
                service.foreground.releaseVoice()
            }
    }

    fun onDestroy() {
        observer?.cancel()
        recorder?.interrupt()
        recorder = null
        notification = null
    }

    private fun buildNotification(token: String): Notification {
        val manager = service.getSystemService(NotificationManager::class.java)
        val title = service.getString(R.string.voice_row_recording)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, title, NotificationManager.IMPORTANCE_LOW))
        return Notification
            .Builder(service, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dictation)
            .setContentTitle(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(action(ACTION_STOP, R.string.voice_recording_stop, token))
            .addAction(action(ACTION_DISCARD, R.string.discard, token, authenticationRequired = true))
            .build()
    }

    /** Rejects destructive lock-screen discard while the device keyguard or App Lock is active (#5130). */
    private fun isDiscardBlockedByLock(): Boolean {
        if (isNotificationDeviceLocked(service)) return true
        return !appLockAllowsActionsResolver(service)
    }

    private fun action(
        command: String,
        label: Int,
        token: String,
        authenticationRequired: Boolean = false,
    ): Notification.Action {
        val intent =
            Intent(service, NotificationStreamForegroundService::class.java)
                .setAction(command)
                .setIdentifier(token)
                .putExtra(EXTRA_TOKEN, token)
        val pending = PendingIntent.getService(service, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Action.Builder(null as Icon?, service.getString(label), pending)
        if (authenticationRequired && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAuthenticationRequired(true)
        }
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "voice_note_capture"
        internal const val ACTION_START = "dev.ipf.whitenoise.android.voice.START"
        internal const val ACTION_STOP = "dev.ipf.whitenoise.android.voice.STOP"
        internal const val ACTION_DISCARD = "dev.ipf.whitenoise.android.voice.DISCARD"
        internal const val EXTRA_TOKEN = "voice_note_session"

        /** Test seam for resolving the process-owned voice-note session owner. */
        internal var ownerResolver: (NotificationStreamForegroundService) -> VoiceNoteSessionOwner? = { host ->
            (host.application as? WhiteNoiseApplication)?.initializedAppState()?.voiceNotes
        }

        /** Test seam for checking App Lock notification-action admission on destructive voice commands (#5130). */
        internal var appLockAllowsActionsResolver: (NotificationStreamForegroundService) -> Boolean = { host ->
            (host.application as? WhiteNoiseApplication)?.initializedAppState()?.appLock?.notificationActionsAllowed
                ?: false
        }

        fun isCommand(intent: Intent?): Boolean = intent?.action in setOf(ACTION_START, ACTION_STOP, ACTION_DISCARD)

        fun start(
            context: Context,
            token: String,
        ): Boolean =
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, NotificationStreamForegroundService::class.java)
                        .setAction(ACTION_START)
                        .putExtra(EXTRA_TOKEN, token),
                )
            }.isSuccess
    }
}

/**
 * The finger's travel during an unlocked hold, published for the strip and the lock hint. It is view state only:
 * the gesture decides cancel and lock itself, and every capture transition resets it.
 */
@Stable
class VoiceHoldGestureState internal constructor() {
    /** Physical horizontal travel toward cancel, capped at the cancel threshold; zero on the other side. */
    var dragOffsetPx: Float by mutableFloatStateOf(0f)
        private set

    /** The last travel before a reset, so a cancelled strip leaves from where the finger let go. */
    var lastDragOffsetPx: Float = 0f
        private set

    /** Share of the cancel threshold travelled, from 0 to 1. */
    var cancelProgress: Float by mutableFloatStateOf(0f)
        private set

    /**
     * The physical side cancel lies on: -1 for left, 1 for right. It is the far side of the composer from the
     * microphone, so it follows RTL and a microphone placed at the start.
     */
    var cancelDirection: Float by mutableFloatStateOf(-1f)
        private set

    /** Vertical travel toward the lock target, never positive. */
    var verticalOffsetPx: Float by mutableFloatStateOf(0f)
        private set

    /** True while releasing here would discard the take. */
    var willCancel: Boolean by mutableStateOf(false)
        private set

    /** True while the finger is past the lock threshold and outside the cancel zone. */
    var willLock: Boolean by mutableStateOf(false)
        private set

    /** Points cancel at the physical side given by [direction] (negative for left). */
    internal fun aimCancel(direction: Float) {
        cancelDirection = if (direction < 0f) -1f else 1f
    }

    /** Travel toward the cancel side for a pointer [deltaX] from the down position; never negative. */
    internal fun cancelTravel(deltaX: Float): Float = (deltaX * cancelDirection).coerceAtLeast(0f)

    /** Records one pointer position relative to the down position. */
    internal fun update(
        deltaX: Float,
        deltaY: Float,
        cancelThresholdPx: Float,
        lockThresholdPx: Float,
    ) {
        val travel = cancelTravel(deltaX)
        dragOffsetPx = travel.coerceAtMost(cancelThresholdPx) * cancelDirection
        cancelProgress = (travel / cancelThresholdPx).coerceIn(0f, 1f)
        verticalOffsetPx = deltaY.coerceAtMost(0f)
        willCancel = travel > cancelThresholdPx
        // Match the actual lock gesture, which also requires staying out of the
        // cancel zone; otherwise the hint shows "armed" in the up+cancel overlap
        // region where release would actually cancel.
        willLock = (-deltaY) > lockThresholdPx && travel <= cancelThresholdPx
    }

    /** Returns the strip and hint to rest. */
    internal fun reset() {
        lastDragOffsetPx = dragOffsetPx
        dragOffsetPx = 0f
        cancelProgress = 0f
        verticalOffsetPx = 0f
        willCancel = false
        willLock = false
    }
}
