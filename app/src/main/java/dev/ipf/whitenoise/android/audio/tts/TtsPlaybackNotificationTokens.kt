package dev.ipf.whitenoise.android.audio.tts

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.ipf.whitenoise.android.MainActivity
import java.security.MessageDigest
import java.util.Objects
import java.util.UUID
import java.util.WeakHashMap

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
