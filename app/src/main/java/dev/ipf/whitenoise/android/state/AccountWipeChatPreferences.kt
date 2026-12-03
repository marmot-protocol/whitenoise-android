package dev.ipf.whitenoise.android.state

import androidx.work.WorkManager
import dev.ipf.whitenoise.android.notifications.NotificationActionWorkData
import dev.ipf.whitenoise.android.translation.clearAccountTranslationChoices
import dev.ipf.whitenoise.android.ui.conversation.clearAccountWaveHiDismissals

/**
 * Removes the wiped account's per-chat alert, vibration, translation and Wave Hi choices and its queued notification
 * actions, keeping other accounts'. Pruning drops finished WorkManager rows, whose input data names the chat.
 * Call after channel cleanup, which reads the vibration inventory. Runs on a background thread.
 */
internal fun WhiteNoiseAppState.clearWipedAccountChatPreferences(accountRef: String) {
    val alertsCleared = runCatching { conversationAlertPreferences.clearAccount(accountRef) }.getOrDefault(false)
    if (!alertsCleared) {
        appStateDebug { "local alert preference cleanup will retry during account retention" }
    }
    val choicesCleared =
        listOf(
            runCatching { conversationVibrationPreferences.clearAccount(accountRef) },
            runCatching { clearAccountTranslationChoices(appContext, accountRef) },
            runCatching { clearAccountWaveHiDismissals(appContext, accountRef) },
            runCatching { cancelAccountNotificationWork(accountRef) },
        ).all { it.getOrDefault(false) }
    if (!choicesCleared) {
        appStateDebug { "per-chat choice cleanup failed after wipe" }
    }
}

private fun WhiteNoiseAppState.cancelAccountNotificationWork(accountRef: String): Boolean {
    val work = WorkManager.getInstance(appContext)
    work.cancelAllWorkByTag(NotificationActionWorkData.accountTag(accountRef)).result.get()
    work.pruneWork().result.get()
    return true
}
