package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal enum class NotificationPreviewMode(
    val storedValue: String,
) {
    FULL("full"),
    NAME_ONLY("name_only"),
    NONE("none"),
    ;

    val showsNames: Boolean get() = this != NONE
    val showsMessageText: Boolean get() = this == FULL

    companion object {
        fun fromStored(value: String): NotificationPreviewMode = entries.firstOrNull { it.storedValue == value } ?: NONE
    }
}

internal data class NotificationPreviewToken(
    val session: String,
    val revision: Long,
    val allowed: Boolean,
    val messageText: Boolean = allowed,
)

/** Device-local notification preview privacy preference with atomic epoch fencing across presenters. */
internal object NotificationPreviewPreferences {
    const val KEY = "show_notification_previews"
    const val MODE_KEY = "notification_preview_mode"
    private const val MODE_EPOCH_KEY = "notification_preview_mode_epoch"
    private const val EPOCH_KEY = "notification_preview_epoch"
    const val EXTRA_REVISION = "dev.ipf.whitenoise.android.notify.preview_revision"
    const val EXTRA_SESSION = "dev.ipf.whitenoise.android.notify.preview_session"
    const val EXTRA_ALLOWED = "dev.ipf.whitenoise.android.notify.preview_allowed"
    const val EXTRA_HIDDEN = "dev.ipf.whitenoise.android.notify.preview_hidden"
    const val EXTRA_CORRECTION = "dev.ipf.whitenoise.android.notify.preview_correction"
    const val EXTRA_MESSAGE_TEXT = "dev.ipf.whitenoise.android.notify.preview_message_text"
    private const val CLEANUP_TIMEOUT_MS = 25_000L
    private val writes = Mutex()
    private val stateLock = Any()
    private var application: Context? = null
    private var session = UUID.randomUUID().toString()
    private var revision = 0L
    private var blocked = false

    private fun bind(context: Context) {
        if (application === context.applicationContext) return
        application = context.applicationContext
        session = UUID.randomUUID().toString()
        val savedEpoch = runCatching { preferences(context).getLong(EPOCH_KEY, 0L) }.getOrNull()
        revision = savedEpoch?.takeIf { it >= 0L } ?: 0L
        blocked = savedEpoch == null || savedEpoch < 0L
    }

    fun mode(context: Context): NotificationPreviewMode =
        synchronized(stateLock) {
            bind(context)
            if (blocked) {
                NotificationPreviewMode.NONE
            } else {
                runCatching {
                    val prefs = preferences(context)
                    if (prefs.getBoolean(KEY, true)) {
                        NotificationPreviewMode.FULL
                    } else {
                        prefs
                            .getString(MODE_KEY, null)
                            ?.takeIf { prefs.getLong(MODE_EPOCH_KEY, -1L) == prefs.getLong(EPOCH_KEY, 0L) }
                            ?.let(NotificationPreviewMode::fromStored)
                            ?.takeIf { it != NotificationPreviewMode.FULL }
                            ?: NotificationPreviewMode.NONE
                    }
                }.getOrDefault(NotificationPreviewMode.NONE)
            }
        }

    fun capture(context: Context): NotificationPreviewToken =
        synchronized(stateLock) {
            bind(context)
            val mode = mode(context)
            NotificationPreviewToken(session, revision, mode.showsNames, mode.showsMessageText)
        }

    fun stamp(
        builder: NotificationCompat.Builder,
        token: NotificationPreviewToken,
        correction: Boolean,
    ) {
        builder.setLocalOnly(token.messageText).addExtras(
            Bundle().apply {
                putString(EXTRA_SESSION, token.session)
                putLong(EXTRA_REVISION, token.revision)
                putBoolean(EXTRA_ALLOWED, token.allowed)
                putBoolean(EXTRA_CORRECTION, correction)
                putBoolean(EXTRA_MESSAGE_TEXT, token.messageText)
            },
        )
    }

    suspend fun setMode(
        context: Context,
        mode: NotificationPreviewMode,
        scrub: suspend () -> Boolean = { redactActiveNotificationPreviews(context) },
    ): Boolean =
        writes.withLock {
            val savedEpoch =
                synchronized(UserEventNotificationGroup.mutationLock) {
                    synchronized(stateLock) {
                        bind(context)
                        revision++
                        blocked = true
                        revision + if (mode.showsNames) 1L else 0L
                    }
                }
            val saved =
                runCatching {
                    preferences(context)
                        .edit()
                        .apply {
                            putString(MODE_KEY, mode.storedValue)
                            putBoolean(KEY, mode == NotificationPreviewMode.FULL)
                            putLong(EPOCH_KEY, savedEpoch)
                            putLong(MODE_EPOCH_KEY, savedEpoch)
                        }.commit()
                }.getOrDefault(false)
            synchronized(UserEventNotificationGroup.mutationLock) {
                synchronized(stateLock) {
                    if (saved && mode.showsNames) revision++
                    blocked = !saved
                }
            }
            val cleaned = if (!mode.showsMessageText || !saved) boundedCleanup(scrub) else true
            saved && cleaned
        }

    suspend fun recover(
        context: Context,
        scrub: suspend () -> Boolean = { redactActiveNotificationPreviews(context) },
    ): Boolean = writes.withLock { if (mode(context).showsMessageText) true else boundedCleanup(scrub) }

    private suspend fun boundedCleanup(scrub: suspend () -> Boolean): Boolean =
        try {
            withTimeoutOrNull(CLEANUP_TIMEOUT_MS) { scrub() } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            false
        }

    fun canExpose(
        context: Context,
        notification: Notification,
        current: Notification? = null,
    ): Boolean {
        val extras = notification.extras
        if (!mode(context).showsNames ||
            extras.getBoolean(EXTRA_HIDDEN) ||
            extras.getBoolean(EXTRA_CONTENT_REDACTED)
        ) {
            return false
        }
        val prepared = hasCurrentProvenance(context, notification)
        val visible = current != null && canRetainPreview(context, current)
        val sameGeneration =
            current != null &&
                current.extras.getString(UserEventNotificationGroup.EXTRA_GENERATION) ==
                extras.getString(UserEventNotificationGroup.EXTRA_GENERATION)
        val copiedVisible = visible && sameGeneration && canRetainPreview(context, notification)
        val correctionAllowed = !extras.getBoolean(EXTRA_CORRECTION) || current == null || visible
        return correctionAllowed && (prepared || copiedVisible)
    }

    fun canRetainPreview(
        context: Context,
        notification: Notification,
    ): Boolean {
        val token = capture(context)
        val extras = notification.extras
        val textAllowed = token.messageText || !extras.getBoolean(EXTRA_MESSAGE_TEXT, true)
        val redacted = extras.getBoolean(EXTRA_HIDDEN) || extras.getBoolean(EXTRA_CONTENT_REDACTED)
        if (!token.allowed || !textAllowed || redacted) return false
        val legacy = token.revision == 0L && !extras.containsKey(EXTRA_SESSION)
        val allowedEpoch = extras.getBoolean(EXTRA_ALLOWED) && extras.getLong(EXTRA_REVISION, -1L) == token.revision
        return legacy || allowedEpoch
    }

    fun hasCurrentProvenance(
        context: Context,
        notification: Notification,
    ): Boolean {
        val token = capture(context)
        val extras = notification.extras
        return extras.getBoolean(EXTRA_ALLOWED) &&
            extras.getString(EXTRA_SESSION) == token.session &&
            extras.getLong(EXTRA_REVISION, -1L) == token.revision
    }

    private fun preferences(context: Context): SharedPreferences {
        val app = context.applicationContext
        return app.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
    }
}
