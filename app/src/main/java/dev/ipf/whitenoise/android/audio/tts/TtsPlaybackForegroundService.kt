package dev.ipf.whitenoise.android.audio.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.isNotificationDeviceLocked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/**
 * `mediaPlayback` foreground service that keeps a read-aloud session alive
 * across app switches and screen off, and exposes it as one MediaSession so
 * the notification shade, lock screen, and headset/Bluetooth buttons operate
 * the same session the in-app transport does (#1484).
 *
 * The service owns no queue state: [dev.ipf.whitenoise.android.audio.tts.TtsController]
 * (via the app state) stays the single source of truth, and this class
 * only mirrors its state and forwards transport commands. Notification and
 * MediaSession metadata are deliberately generic — no sender names, chat
 * titles, or message text ever reach the shade or lock screen.
 *
 * Lifecycle: the app state starts the service when a session starts;
 * the service stops itself when the controller goes terminal (natural
 * completion, explicit stop, or a pre-playback error). Synthesis failures
 * pause and retain the unfinished queue for Resume. Pause keeps the service and its notification alive: a paused
 * session does not expire merely because time passed or the app was
 * backgrounded.
 */
@Suppress("TooManyFunctions") // Service callbacks + one builder per surface share this lifecycle owner.
class TtsPlaybackForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var observeJob: Job? = null
    private var playbackOwner: TtsPlaybackSessionHost? = null
    private var playbackSessionId: Long? = null
    private var observedController: TtsController? = null
    private var callbackSessionId: Long? = null
    private var latestStartId: Int = 0

    /** True only between a successful promotion and the stop or rejection that ends it. */
    private var promoted = false
    private var screenStateReceiver: BroadcastReceiver? = null

    /** Registers a screen off/on receiver so monotonic App Lock expiry is re-checked on wake. */
    override fun onCreate() {
        super.onCreate()
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    (playbackOwner ?: hostResolver(this@TtsPlaybackForegroundService))?.enforceAppLockBoundary()
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
        runCatching {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenStateReceiver = receiver
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Promotes each start, except a notification action on an already-promoted service, before any
     * early stop, and threads [startId] into teardown.
     */
    @Suppress("ReturnCount")
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        val host = hostResolver(this)
        val startState = host?.controller?.state?.value
        val model = TtsPlaybackSessionModel.from(startState ?: TtsState.Idle())
        val isActionStart = intent?.action != null
        // Create the media session first, so the promotion notification already
        // carries its token. Android posts a foreground notification asynchronously,
        // so a tokenless one could otherwise land after the observer's first notify.
        if (host != null && (model.isActive || isActionStart)) ensureSession(host)
        // Playback starts enter through startForegroundService(), so promote before
        // any early stop to satisfy Android's foreground-service deadline even
        // when the host is unavailable or the session ended during startup.
        // Notification actions arrive through startService() and carry no deadline,
        // so an already-promoted service skips promotion for them — a promotion built
        // from the pre-action state could land after the observer's notify and
        // restore stale controls. An unpromoted service still promotes, guarded.
        if (needsPromotion(isActionStart) && !promoteForeground(model)) {
            // Without a foreground notification the private speech has no visible
            // stop control, so end it — the same policy AppReadAloud applies when
            // the service cannot start at all. Only when this start actually stops
            // the service, though — a declined stop means a newer start is queued
            // and owns whatever session is now playing.
            if (stopForegroundIfStopped(startId)) host?.let { stopSessionIfCurrent(it, startState?.sessionId) }
            return START_NOT_STICKY
        }
        if (host == null) {
            stopForegroundIfStopped(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == null && !model.isActive) {
            // Started for a session that already ended before the service came
            // up — do not park a stale notification.
            stopForegroundIfStopped(startId)
            return START_NOT_STICKY
        }
        if (model.isActive) {
            playbackOwner = host
            playbackSessionId = host.controller.state.value.sessionId
        }
        observe(host)
        intent?.action?.let { dispatchAction(host, it) }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away is an explicit dismissal of the whole app; a
        // voice that keeps reading private messages afterwards would be a
        // louder privacy failure than the lost convenience.
        hostResolver(this)?.stopSession()
        super.onTaskRemoved(rootIntent)
    }

    /** Unregisters screen-state monitoring, cancels observers, stops active playback, and releases MediaSession. */
    override fun onDestroy() {
        screenStateReceiver?.let { receiver -> runCatching { unregisterReceiver(receiver) } }
        screenStateReceiver = null
        observeJob?.cancel()
        serviceScope.cancel()
        playbackOwner?.let { stopSessionIfCurrent(it, playbackSessionId) }
        playbackOwner = null
        playbackSessionId = null
        observedController = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    /** Every start promotes except a startService() notification action on an already-promoted service. */
    private fun needsPromotion(isActionStart: Boolean): Boolean = !(isActionStart && promoted)

    /** Stops [owner]'s playback only while [sessionId] is still its active session, under the queue lock. */
    private fun stopSessionIfCurrent(
        owner: TtsPlaybackSessionHost,
        sessionId: Long?,
    ) {
        synchronized(owner.controller) {
            val state = owner.controller.state.value
            if (state.sessionId == sessionId && TtsPlaybackSessionModel.from(state).isActive) {
                owner.stopSession()
            }
        }
    }

    /**
     * Promotes as a typed `mediaPlayback` foreground service, returning false when the platform
     * rejects it: a background start throws ForegroundServiceStartNotAllowedException (an
     * IllegalStateException) and a missing grant throws SecurityException. Either one would crash
     * Main if it escaped onStartCommand. Records the outcome in [promoted].
     */
    private fun promoteForeground(model: TtsPlaybackSessionModel): Boolean {
        // Built outside the try so only the platform's promotion rejections are contained.
        val notification = buildNotification(model)
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            promoted = true
            true
        } catch (rejected: IllegalStateException) {
            logRejectedPromotion(rejected)
            promoted = false
            false
        } catch (rejected: SecurityException) {
            logRejectedPromotion(rejected)
            promoted = false
            false
        }
    }

    /** Debug-only trace of a contained promotion rejection, so release logcat stays quiet. */
    private fun logRejectedPromotion(error: RuntimeException) {
        if (BuildConfig.DEBUG) Log.w(LOG_TAG, "read-aloud foreground promotion rejected", error)
    }

    /** Reposts the already-promoted notification for [model] without re-entering startForeground. */
    private fun updateNotification(model: TtsPlaybackSessionModel) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(model))
    }

    /** Routes notification intents through the same sentence-level host as MediaSession. */
    private fun dispatchAction(
        host: TtsPlaybackSessionHost,
        action: String,
    ) {
        when (action) {
            ACTION_PLAY -> if (isPlaybackControlAllowed(host)) host.controller.resume()
            ACTION_PAUSE -> host.controller.pause()
            ACTION_STOP, ACTION_DISMISS -> host.stopSessionByReader()
            ACTION_NEXT_SENTENCE -> if (isPlaybackControlAllowed(host)) host.nextSentence()
            ACTION_PREVIOUS_SENTENCE -> if (isPlaybackControlAllowed(host)) host.previousSentence()
        }
    }

    /** Re-evaluates monotonic App Lock expiry first (stopping if expired), then gates on device lock. */
    private fun isPlaybackControlAllowed(host: TtsPlaybackSessionHost): Boolean {
        val appLockAllowed = host.enforceAppLockBoundary()
        return appLockAllowed && !isNotificationDeviceLocked(this) && host.playbackNavigationAllowed()
    }

    /** Creates the single platform session that mirrors the app-owned controller. */
    private fun ensureSession(host: TtsPlaybackSessionHost) {
        mediaSession?.let {
            // A new valid service start can retain the platform session while
            // replacing the generation-bound callback that operates it.
            bindCallback(host)
            return
        }
        mediaSession =
            MediaSession(this, SESSION_TAG).apply {
                setMetadata(
                    MediaMetadata
                        .Builder()
                        .putString(
                            MediaMetadata.METADATA_KEY_TITLE,
                            getString(R.string.tts_playback_notification_title),
                        ).putString(
                            MediaMetadata.METADATA_KEY_ARTIST,
                            getString(R.string.app_name),
                        ).build(),
                )
                isActive = true
            }
        bindCallback(host)
    }

    /** Points the platform transport at [host]'s current playback session. */
    private fun bindCallback(host: TtsPlaybackSessionHost) {
        val callback = TtsPlaybackMediaSessionCallback(host) { isNotificationDeviceLocked(this) }
        mediaSession?.setCallback(callback)
        callbackSessionId = callback.sessionId
    }

    /** Mirrors active playback state to the foreground notification and stops on terminal state. */
    private fun observe(host: TtsPlaybackSessionHost) {
        if (observeJob?.isActive == true && observedController === host.controller) return
        observeJob?.cancel()
        observedController = host.controller
        observeJob =
            serviceScope.launch {
                host.controller.state
                    // Skip intra-sentence word highlights so 7-10 Hz range callbacks do not
                    // wake Main to allocate session models or re-run App Lock checks per word.
                    // Every session, playback-state, and sentence/chunk transition still runs
                    // enforceAppLockBoundary() below.
                    .distinctUntilChanged(::isSamePlaybackBoundary)
                    .map { state -> state.sessionId to TtsPlaybackSessionModel.from(state) }
                    .onEach { (_, model) ->
                        if (model.isActive) host.enforceAppLockBoundary()
                    }
                    // Sentence transitions do not alter the notification's generic controls, so
                    // collapse identical transport models before reposting.
                    .distinctUntilChanged()
                    .takeWhile { (_, model) ->
                        if (!model.isActive) {
                            // Terminal: completion, explicit stop, or error —
                            // the queue is already cleared, so tear everything
                            // down exactly once and unsubscribe. A replacement
                            // session must enter through a new service start.
                            stopForegroundIfStopped(latestStartId)
                        }
                        model.isActive
                    }.collect { (sessionId, model) ->
                        // A replacement queue can reach this observer before its own service start
                        // does. Its controls are advertised only once the callback operates it, so a
                        // Stop pressed in between ends the new session rather than being dropped.
                        if (sessionId != callbackSessionId) bindCallback(host)
                        publishPlaybackState(model)
                        // Promotion happens once per service start, so a state change only
                        // reposts — re-entering startForeground from the background can throw.
                        updateNotification(model)
                    }
            }
    }

    /** True when [old] and [new] share session, slot, progress generation, and transport state. */
    private fun isSamePlaybackBoundary(
        old: TtsState,
        new: TtsState,
    ): Boolean {
        val sameSlot =
            old.sessionId == new.sessionId &&
                old.chunkIndex == new.chunkIndex &&
                old.messageIndex == new.messageIndex
        val sameVersion = old::class == new::class && old.messageProgressGeneration == new.messageProgressGeneration
        val samePreparing = old !is TtsState.Preparing || (old.chunkCount > 0) == (new.chunkCount > 0)
        return sameSlot && sameVersion && samePreparing
    }

    /** Removes foreground only when [startId] actually stops the service, returning whether it did. */
    private fun stopForegroundIfStopped(startId: Int): Boolean {
        if (stopSelfResult(startId)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            promoted = false
            return true
        }
        return false
    }

    private fun publishPlaybackState(model: TtsPlaybackSessionModel) {
        val state =
            PlaybackState
                .Builder()
                .setActions(
                    if (model.isPreparing) {
                        PlaybackState.ACTION_STOP
                    } else {
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                            PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    },
                ).setState(
                    if (model.isPreparing) {
                        PlaybackState.STATE_BUFFERING
                    } else if (model.isPlaying) {
                        PlaybackState.STATE_PLAYING
                    } else {
                        PlaybackState.STATE_PAUSED
                    },
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    1f,
                ).build()
        mediaSession?.setPlaybackState(state)
    }

    /** Builds the privacy-safe system transport with sentence-level previous and next actions. */
    private fun buildNotification(model: TtsPlaybackSessionModel): Notification {
        val builder = baseNotificationBuilder(model)
        if (model.isPreparing) {
            return builder
                .addAction(
                    action(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        R.string.tts_playback_action_stop,
                        ACTION_STOP,
                    ),
                ).build()
        }
        return builder
            .addAction(
                action(
                    android.R.drawable.ic_media_previous,
                    R.string.tts_playback_action_previous_sentence,
                    ACTION_PREVIOUS_SENTENCE,
                    authenticationRequired = true,
                ),
            ).addAction(
                if (model.isPlaying) {
                    action(android.R.drawable.ic_media_pause, R.string.tts_playback_action_pause, ACTION_PAUSE)
                } else {
                    action(
                        android.R.drawable.ic_media_play,
                        R.string.tts_playback_action_play,
                        ACTION_PLAY,
                        authenticationRequired = true,
                    )
                },
            ).addAction(
                action(
                    android.R.drawable.ic_media_next,
                    R.string.tts_playback_action_next_sentence,
                    ACTION_NEXT_SENTENCE,
                    authenticationRequired = true,
                ),
            ).addAction(
                action(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    R.string.tts_playback_action_stop,
                    ACTION_STOP,
                ),
            ).build()
    }

    private fun baseNotificationBuilder(model: TtsPlaybackSessionModel): Notification.Builder {
        ensureChannel(this)
        val style =
            Notification.MediaStyle().apply {
                if (model.isPreparing) setShowActionsInCompactView(0) else setShowActionsInCompactView(0, 1, 2)
            }
        mediaSession?.let { style.setMediaSession(it.sessionToken) }
        return Notification
            .Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_whitenoise)
            .setContentTitle(getString(R.string.tts_playback_notification_title))
            .setContentText(getString(R.string.tts_playback_notification_text))
            .setContentIntent(openAppIntent())
            .setDeleteIntent(actionIntent(ACTION_DISMISS))
            .setStyle(style)
            // The text is generic by design, so lock-screen transport controls
            // can show without exposing anything private.
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(model.isPlaying || model.isPreparing)
            .setShowWhen(false)
    }

    private fun action(
        icon: Int,
        labelRes: Int,
        action: String,
        authenticationRequired: Boolean = false,
    ): Notification.Action =
        Notification.Action
            .Builder(
                Icon.createWithResource(this, icon),
                getString(labelRes),
                actionIntent(action),
            ).apply {
                if (authenticationRequired && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setAuthenticationRequired(true)
                }
            }.build()

    private fun actionIntent(action: String): PendingIntent =
        PendingIntent.getService(
            this,
            action.hashCode(),
            Intent(this, TtsPlaybackForegroundService::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    companion object {
        private const val SESSION_TAG = "whitenoise-read-aloud"
        private const val LOG_TAG = "TtsPlaybackService"
        private const val CHANNEL_ID = "read_aloud_playback"
        internal const val NOTIFICATION_ID = 0x77A1
        internal const val ACTION_PLAY = "dev.ipf.whitenoise.android.tts.PLAY"
        internal const val ACTION_PAUSE = "dev.ipf.whitenoise.android.tts.PAUSE"
        internal const val ACTION_STOP = "dev.ipf.whitenoise.android.tts.STOP"
        internal const val ACTION_DISMISS = "dev.ipf.whitenoise.android.tts.DISMISS"
        internal const val ACTION_NEXT_SENTENCE = "dev.ipf.whitenoise.android.tts.NEXT_SENTENCE"
        internal const val ACTION_PREVIOUS_SENTENCE = "dev.ipf.whitenoise.android.tts.PREVIOUS_SENTENCE"

        /**
         * Test seam: resolves what the service mirrors. Production reaches the
         * process-wide app state through the Application.
         */
        internal var hostResolver: (Service) -> TtsPlaybackSessionHost? = { service ->
            (service.application as? WhiteNoiseApplication)?.appState?.let { appState ->
                val appLock = appState.appLock
                object : TtsPlaybackSessionHost {
                    override val controller: TtsController get() = appState.ttsController

                    override fun nextSentence() {
                        appState.ttsHistorySession.nextSentence()
                    }

                    override fun previousSentence() {
                        appState.ttsHistorySession.previousSentence()
                    }

                    override fun stopSession() {
                        appState.stopSpeaking()
                    }

                    override fun stopSessionByReader() {
                        appState.stopSpeaking(byReader = true)
                    }

                    override fun enforceAppLockBoundary(): Boolean = appLock.enforceBackgroundAudioLockBoundary()

                    override fun playbackNavigationAllowed(): Boolean =
                        appState.appLock.enforceBackgroundAudioLockBoundary() && !isNotificationDeviceLocked(service)
                }
            }
        }

        fun start(context: Context): Boolean =
            runCatching {
                context.startForegroundService(
                    Intent(context, TtsPlaybackForegroundService::class.java),
                )
                true
            }.getOrDefault(false)

        // Idempotence comes from the manager itself, not a process-static
        // flag: createNotificationChannel is a no-op for an existing id, and a
        // static flag would leak across application instances (tests included).
        private fun ensureChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.notification_channel_read_aloud),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description =
                        context.getString(R.string.notification_channel_read_aloud_description)
                    setShowBadge(false)
                },
            )
        }
    }
}
