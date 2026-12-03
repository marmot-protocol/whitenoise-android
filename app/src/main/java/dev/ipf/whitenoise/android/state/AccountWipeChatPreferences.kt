package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.translation.clearAccountTranslationChoices
import dev.ipf.whitenoise.android.ui.conversation.clearAccountWaveHiDismissals

/**
 * Removes the wiped account's per-chat alert, vibration, translation and Wave Hi choices, keeping other accounts'.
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
        ).all { it.getOrDefault(false) }
    if (!choicesCleared) {
        appStateDebug { "per-chat choice cleanup failed after wipe account=${accountRef.take(8)}" }
    }
}
