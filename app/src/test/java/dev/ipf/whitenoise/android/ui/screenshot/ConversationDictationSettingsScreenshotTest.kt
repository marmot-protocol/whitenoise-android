package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.ui.settings.DictationSettingsScreen
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w320dp-h640dp-mdpi")
class ConversationDictationSettingsScreenshotTest : ShotsComposeV2Test() {
    @Test fun automaticSendExplainsUnsentRecoveryLight() {
        capture("dictation_send_recovery_settings_light.png", ShotsLook.Light)
    }

    /** The same recovery note at double text size, right-to-left, in dark theme. */
    @Test fun automaticSendExplainsUnsentRecoveryLargeRtlDark() {
        capture("dictation_send_recovery_settings_large_rtl_dark.png", ShotsLook.DarkLargeRtl)
    }

    private fun capture(
        name: String,
        look: ShotsLook,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ShotsSettingsFixtures.clearedPrefs("whitenoise.composer_dictation", context)
        val appState = ShotsSettingsFixtures.settingsAppState(context = context)
        appState.conversationDictationPreferences.setFinishAfterSilenceMillis(3_000L)
        appState.conversationDictationPreferences.setSilenceDeliveryMode(ConversationDictationDeliveryMode.SendOnFinish)
        composeRule.setScaledSurface(look, modifier = Modifier.fillMaxSize()) {
            DictationSettingsScreen(appState, onBack = {}, resolveOfflineProvider = { _, _ -> null })
        }
        // OSTT and provider status load off-main; scroll only after the explainer and OSTT card settle.
        val status = context.getString(R.string.dictation_settings_explainer)
        composeRule.waitUntil(STATUS_TIMEOUT_MS) {
            composeRule.onAllNodes(hasText(status)).fetchSemanticsNodes().isNotEmpty()
        }
        val explanation = context.getString(R.string.dictation_send_safety_note)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(explanation, substring = true))
        composeRule.onNodeWithText(explanation, substring = true).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val STATUS_TIMEOUT_MS = 5_000L
    }
}
