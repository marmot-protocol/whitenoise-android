package dev.ipf.whitenoise.android.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.R

internal const val DICTATION_RECOVERY_NOTIFICATION_TAG = "dictation-recovery"
internal const val DICTATION_RECOVERY_NOTIFICATION_ID = 1002

/** Renders metadata-free dictation status and requests live promotion during the active session. */
internal fun buildConversationDictationNotification(
    context: Context,
    controller: ConversationDictationController,
    actionIntent: (String, String) -> PendingIntent,
): Notification {
    val recovery = controller.state is ConversationDictationState.Failed || controller.recoveryHandedToComposer
    return Notification
        .Builder(context, conversationDictationChannelId(context))
        // Only the live session gets the microphone mark; recovery keeps the app mark.
        .setSmallIcon(if (recovery) R.drawable.ic_stat_whitenoise else R.drawable.ic_stat_dictation)
        .setContentTitle(
            context.getString(
                if (recovery) {
                    R.string.dictation_recovery_title
                } else {
                    R.string.dictation_notification_title
                },
            ),
        ).setContentText(
            context.getString(
                when {
                    !recovery -> dictationNotificationStatus(controller)
                    controller.state is ConversationDictationState.Failed -> R.string.dictation_recovery_text
                    else -> R.string.dictation_processing
                },
            ),
        )
        // Status names the phase; an indeterminate progress bar looked stuck during normal provider restarts.
        .setContentIntent(openDictationAppIntent(context))
        // Keep VISIBILITY_PUBLIC so Cancel remains reachable on the lock screen; transcript-mutating actions
        // require device unlock on API 31+ and are rejected while locked by the service on every version.
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .apply {
            if (recovery) {
                addRecoveryActions(context, controller, actionIntent)
            } else {
                extras.putBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING, true)
                addActiveActions(context, controller, actionIntent)
            }
        }.build()
}

/** Optional audio recovery uses the existing drawer surface without taking composer controls. */
private fun Notification.Builder.addRecoveryActions(
    context: Context,
    controller: ConversationDictationController,
    actionIntent: (String, String) -> PendingIntent,
) {
    addAction(0, context.getString(R.string.dictation_recovery_open), openDictationAppIntent(context))
    if (!controller.recoveryHandedToComposer) return
    val token = requireNotNull(controller.notificationSessionToken)
    if (controller.canRetryRetainedAudio && !controller.foregroundMicrophoneRequired) {
        addUnlockedAction(
            context.getString(R.string.retry),
            actionIntent(ConversationDictationForegroundService.ACTION_RETRY_AUDIO, token),
        )
    }
    // This destroys the only copy of what was said, so a locked device cannot do it by accident.
    addUnlockedAction(
        context.getString(R.string.discard),
        actionIntent(ConversationDictationForegroundService.ACTION_DISCARD_RECOVERY, token),
    )
}

/** Protection expiry leaves a dismissible Open-app notice without consuming retained recovery data. */
internal fun notifyConversationDictationRecoveryExpired(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    ConversationDictationForegroundService.ensureChannel(context)
    val notification =
        Notification
            .Builder(context, conversationDictationChannelId(context))
            .setSmallIcon(R.drawable.ic_stat_whitenoise)
            .setContentTitle(context.getString(R.string.dictation_recovery_expired_title))
            .setContentText(context.getString(R.string.dictation_recovery_expired_text))
            .setContentIntent(openDictationAppIntent(context))
            .setAutoCancel(true)
            .build()
    manager.notify(DICTATION_RECOVERY_NOTIFICATION_TAG, DICTATION_RECOVERY_NOTIFICATION_ID, notification)
}

/**
 * Shows only the actions currently available to this capture session. Cancel stays usable on the lock
 * screen so the microphone can be stopped, while Paste and Send act on the dictated text and need an unlock.
 */
private fun Notification.Builder.addActiveActions(
    context: Context,
    controller: ConversationDictationController,
    actionIntent: (String, String) -> PendingIntent,
) {
    if (controller.closingRecorder || controller.deliveryInProgress) return
    val token = requireNotNull(controller.notificationSessionToken)
    addAction(
        0,
        context.getString(R.string.cancel),
        actionIntent(ConversationDictationForegroundService.ACTION_CANCEL, token),
    )
    if (!controller.completionActionsEnabled) return
    addUnlockedAction(
        context.getString(R.string.paste),
        actionIntent(ConversationDictationForegroundService.ACTION_PASTE, token),
    )
    if (!controller.sendOffered) return
    addUnlockedAction(
        context.getString(R.string.send),
        actionIntent(ConversationDictationForegroundService.ACTION_SEND, token),
    )
}

/** Adds an action that, on Android 12 and later, asks to unlock a locked device before it runs. */
private fun Notification.Builder.addUnlockedAction(
    title: String,
    intent: PendingIntent,
) {
    val action = Notification.Action.Builder(null as Icon?, title, intent)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(true)
    addAction(action.build())
}

/** Opens the app where it was, the card and its notices never name the chat they belong to. */
internal fun openDictationAppIntent(context: Context): PendingIntent =
    PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

/** Describes actual readiness/finalization, never a model download or invented percentage. */
private fun dictationNotificationStatus(controller: ConversationDictationController): Int =
    when {
        controller.deliveryInProgress -> R.string.message_status_pending
        controller.state is ConversationDictationState.Starting && controller.captureInProgress ->
            R.string.dictation_starting
        controller.state is ConversationDictationState.Processing || !controller.captureInProgress ->
            R.string.dictation_processing
        !controller.sendOffered -> R.string.dictation_listening
        else -> R.string.dictation_notification_text
    }
