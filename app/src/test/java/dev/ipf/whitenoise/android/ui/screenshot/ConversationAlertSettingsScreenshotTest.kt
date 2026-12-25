package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.ui.group.ConversationAlertSetting
import dev.ipf.whitenoise.android.ui.group.ConversationAlertSettingsRows
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class ConversationAlertSettingsScreenshotTest : ShotsComposeTest() {
    @Test fun groupAlertsLight() {
        render(isDm = false)
        composeRule.onNodeWithTag("alerts").captureRoboImage("src/test/snapshots/conversation_alerts_group_light.png")
    }

    @Test fun directAlertsDark() {
        render(isDm = true, dark = true)
        composeRule.onNodeWithTag("alerts").captureRoboImage("src/test/snapshots/conversation_alerts_dm_dark.png")
    }

    @Test fun blockedAlertsLargeRtl() {
        render(isDm = false, blocked = true, rtl = true, fontScale = 2f)
        composeRule.onNodeWithTag("alerts").captureRoboImage(
            "src/test/snapshots/conversation_alerts_blocked_large_rtl.png",
        )
    }

    /** Checks the German labels on the three direct chat alert switches. */
    @Config(qualifiers = "de-w360dp-h780dp-mdpi")
    @Test
    fun alertSwitchesUseTheSameGermanCategoryNames() {
        render(isDm = true)
        composeRule.onNodeWithTag("conversation-alert-messages_dm").assertTextContains("Direktnachrichten")
        composeRule.onNodeWithTag("conversation-alert-mentions").assertTextContains("Erwähnungen")
        composeRule.onNodeWithTag("conversation-alert-reactions_v2").assertTextContains("Reaktionen")
    }

    @Test fun independentSwitchesReportTheirCategory() {
        var changed: Pair<NotificationChannelSpec, Boolean>? = null
        render(isDm = true, onChange = { channel, enabled -> changed = channel to enabled })
        composeRule.onNodeWithTag("conversation-alert-messages_dm").assertIsOff().performClick()
        composeRule.runOnIdle { assertEquals(NotificationChannelSpec.DIRECT_MESSAGES to true, changed) }
        composeRule.onNodeWithTag("conversation-alert-mentions").assertIsOn().performClick()
        composeRule.runOnIdle { assertEquals(NotificationChannelSpec.MENTIONS to false, changed) }
        composeRule.onNodeWithTag("conversation-alert-reactions_v2").assertIsOff()
    }

    /** Renders the conversation alert rows under a density-scaled themed surface. */
    private fun render(
        isDm: Boolean,
        dark: Boolean = false,
        blocked: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        onChange: (NotificationChannelSpec, Boolean) -> Unit = { _, _ -> },
    ) {
        val primary = if (isDm) NotificationChannelSpec.DIRECT_MESSAGES else NotificationChannelSpec.GROUP_MESSAGES
        val stopped = R.string.notification_system_blocked.takeIf { blocked }
        val settings =
            listOf(primary, NotificationChannelSpec.MENTIONS, NotificationChannelSpec.REACTIONS)
                .map { ConversationAlertSetting(it, it == NotificationChannelSpec.MENTIONS, stopped) }
        composeRule.setScaledSurface(
            look = ShotsLook(darkTheme = dark, fontScale = fontScale, rtl = rtl),
            modifier = Modifier.width(360.dp).testTag("alerts"),
        ) {
            ConversationAlertSettingsRows(settings, busy = false, onChange = onChange)
        }
    }
}
