package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.DictationSettingsScreen
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w320dp-h640dp-mdpi")
class ConversationDictationSettingsScreenshotTest : ShotsComposeV2Test() {
    @Test fun automaticSendExplainsUnsentRecoveryLight() {
        capture("dictation_send_recovery_settings_light.png", dark = false, scale = 1f, rtl = false)
    }

    /** The same recovery note at double text size, right-to-left, in dark theme. */
    @Test fun automaticSendExplainsUnsentRecoveryLargeRtlDark() {
        capture("dictation_send_recovery_settings_large_rtl_dark.png", dark = true, scale = 2f, rtl = true)
    }

    private fun capture(
        name: String,
        dark: Boolean,
        scale: Float,
        rtl: Boolean,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise.composer_dictation", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "missing-account",
            )
        appState.conversationDictationPreferences.setFinishAfterSilenceMillis(3_000L)
        appState.conversationDictationPreferences.setSilenceDeliveryMode(ConversationDictationDeliveryMode.SendOnFinish)
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                fontScale = scale,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DictationSettingsScreen(appState, onBack = {}, resolveOfflineProvider = { _, _ -> null })
                }
            }
        }
        val explanation = context.getString(R.string.dictation_send_safety_note)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(explanation, substring = true))
        composeRule.onNodeWithText(explanation, substring = true).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }
}
