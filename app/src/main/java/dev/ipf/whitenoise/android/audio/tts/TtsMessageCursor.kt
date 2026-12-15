package dev.ipf.whitenoise.android.audio.tts

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.session.PlaybackState
import android.net.Uri
import dev.ipf.whitenoise.android.MainActivity
import java.security.MessageDigest
import java.util.Objects
import java.util.UUID
import java.util.WeakHashMap

/**
 * The read-aloud message a message jump was chosen on: its session, its place in the queue and its progress
 * generation. A jump that carries one moves only while that message is still the one playing.
 */
data class TtsMessageCursor(
    val sessionId: Long,
    val messageIndex: Int,
    val messageProgressGeneration: Long,
) {
    fun matches(state: TtsState): Boolean = this == of(state)

    companion object {
        fun of(state: TtsState) = TtsMessageCursor(state.sessionId, state.messageIndex, state.messageProgressGeneration)
    }
}

/**
 * Moves to the next message from [expected], or from wherever playback is when it is null. The cursor is checked
 * under the controller lock that commits the move, which speech completion also holds, so a message that finished
 * after the jump was chosen cannot turn it into a skip past the following one. Null when the cursor no longer
 * matches; playback and history then stay as they are.
 */
internal fun TtsController.skipNextMessageFrom(
    expected: TtsMessageCursor?,
    deferAtEdge: Boolean,
): TtsNavigationOutcome? =
    synchronized(this) {
        if (expected?.matches(state.value) == false) null else skipNextMessage(deferAtEdge)
    }

/** The previous-message counterpart of [skipNextMessageFrom], under the same lock and with the same cursor rule. */
internal fun TtsController.skipPreviousMessageFrom(
    expected: TtsMessageCursor?,
    deferAtEdge: Boolean,
): TtsNavigationOutcome? =
    synchronized(this) {
        if (expected?.matches(state.value) == false) null else skipPreviousMessage(deferAtEdge)
    }

/**
 * Binds read-aloud notification action [android.app.PendingIntent]s to an opaque per-session token.
 *
 * Android matches `PendingIntent` identity on action + data URI + requestCode (ignoring extras alone),
 * so every notification action embeds the session token in its data URI and is verified atomically
 * under the controller lock before invoking any playback action.
 */
internal object TtsPlaybackNotificationTokens {
    private const val URI_SCHEME = "whitenoise-tts"
    private const val URI_AUTHORITY = "session"

    private data class SessionToken(
        val sessionId: Long,
        val token: String,
    )

    private val lock = Any()
    private val activeTokens = WeakHashMap<TtsController, SessionToken>()

    /** Returns the opaque token for ([controller], [sessionId]), minting a fresh one when the session changes. */
    fun tokenFor(
        controller: TtsController,
        sessionId: Long,
    ): String =
        synchronized(lock) {
            val current = activeTokens[controller]
            if (current != null && current.sessionId == sessionId) {
                current.token
            } else {
                UUID.randomUUID().toString().also { token ->
                    activeTokens[controller] = SessionToken(sessionId, token)
                }
            }
        }

    /** Revokes the token for ([controller], [sessionId]) when that session ends or is replaced. */
    fun revoke(
        controller: TtsController,
        sessionId: Long,
    ) {
        synchronized(lock) {
            if (activeTokens[controller]?.sessionId == sessionId) {
                activeTokens.remove(controller)
            }
        }
    }

    /** Builds the session-scoped data URI embedded in a notification action [Intent]. */
    fun actionUri(
        token: String,
        action: String,
    ): Uri =
        Uri
            .Builder()
            .scheme(URI_SCHEME)
            .authority(URI_AUTHORITY)
            .appendPath(token)
            .appendPath(action)
            .build()

    /**
     * Validates that [intent] carries the active opaque token for [controller]'s current active session.
     * Callers must hold the [controller] monitor so session replacement cannot race dispatch.
     */
    fun matches(
        controller: TtsController,
        intent: Intent,
    ): Boolean {
        val state = controller.state.value
        val candidateToken = extractValidToken(intent)
        val active = synchronized(lock) { activeTokens[controller] }
        val activeSession = candidateToken != null && active != null && TtsPlaybackSessionModel.from(state).isActive
        return activeSession &&
            active!!.sessionId == state.sessionId &&
            MessageDigest.isEqual(
                active.token.toByteArray(Charsets.UTF_8),
                candidateToken!!.toByteArray(Charsets.UTF_8),
            )
    }

    private fun extractValidToken(intent: Intent): String? {
        val action = intent.action
        val uri = intent.data
        val segments = uri?.pathSegments
        val validUri = uri?.scheme == URI_SCHEME && uri.host == URI_AUTHORITY
        val validSegments = segments != null && segments.size == 2 && segments[1] == action
        return if (action != null && validUri && validSegments) segments!![0] else null
    }

    /** Builds an immutable service [PendingIntent] scoped by [action] and optional opaque [sessionToken]. */
    fun actionPendingIntent(
        context: Context,
        action: String,
        sessionToken: String?,
    ): PendingIntent =
        PendingIntent.getService(
            context,
            Objects.hash(action, sessionToken),
            Intent(context, TtsPlaybackForegroundService::class.java).setAction(action).apply {
                if (sessionToken != null) data = actionUri(sessionToken, action)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** Builds the immutable activity [PendingIntent] that brings [MainActivity] to the foreground. */
    fun openAppPendingIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

/**
 * What the background playback surface (foreground-service notification and
 * MediaSession) shows for one controller state. Pure mapping so the
 * notification/session contract is unit-testable without Android.
 *
 * Metadata is deliberately generic: the lock screen and notification shade
 * never see sender names, chat titles, message text, or decrypted previews —
 * only that White Noise is reading messages.
 */
internal data class TtsPlaybackSessionModel(
    val isActive: Boolean,
    val isPlaying: Boolean,
    val navigationEnabled: Boolean,
    val isPreparing: Boolean = false,
    val messageNavigationEnabled: Boolean = false,
    val playbackSpeed: Float = if (isPlaying) 1f else 0f,
) {
    companion object {
        fun from(
            state: TtsState,
            messageNavigationEnabled: Boolean = false,
            playbackSpeed: Float = 1f,
        ): TtsPlaybackSessionModel =
            when (state) {
                is TtsState.Preparing ->
                    TtsPlaybackSessionModel(
                        isActive = true,
                        isPlaying = false,
                        navigationEnabled = state.chunkCount > 0,
                        isPreparing = true,
                        messageNavigationEnabled = false,
                        playbackSpeed = 0f,
                    )

                is TtsState.Speaking ->
                    TtsPlaybackSessionModel(
                        isActive = true,
                        isPlaying = true,
                        navigationEnabled = true,
                        messageNavigationEnabled = messageNavigationEnabled,
                        playbackSpeed = playbackSpeed.takeIf { it.isFinite() && it > 0f } ?: 1f,
                    )

                is TtsState.Paused ->
                    TtsPlaybackSessionModel(
                        isActive = true,
                        isPlaying = false,
                        navigationEnabled = true,
                        messageNavigationEnabled = messageNavigationEnabled,
                        playbackSpeed = 0f,
                    )

                // Idle and Error both mean nothing can play: the queue is
                // already cleared, so a lingering service would hold a stale
                // notification and an idle foreground lease.
                is TtsState.Idle, is TtsState.Error ->
                    TtsPlaybackSessionModel(
                        isActive = false,
                        isPlaying = false,
                        navigationEnabled = false,
                        messageNavigationEnabled = false,
                        playbackSpeed = 0f,
                    )
            }
    }

    /** Maps this transport model into a platform [PlaybackState] with live applied speed and gated jump actions. */
    fun toPlatformPlaybackState(): PlaybackState {
        val baseActions =
            PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS
        val actions =
            when {
                isPreparing -> PlaybackState.ACTION_STOP
                messageNavigationEnabled ->
                    baseActions or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
                else -> baseActions
            }
        val stateCode =
            when {
                isPreparing -> PlaybackState.STATE_BUFFERING
                isPlaying -> PlaybackState.STATE_PLAYING
                else -> PlaybackState.STATE_PAUSED
            }
        return PlaybackState
            .Builder()
            .setActions(actions)
            .setState(stateCode, PlaybackState.PLAYBACK_POSITION_UNKNOWN, playbackSpeed)
            .build()
    }
}
