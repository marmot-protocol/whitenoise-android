package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.group.ConversationAlertControls
import dev.ipf.whitenoise.android.ui.group.ConversationMuteSettingsSwitch
import dev.ipf.whitenoise.android.ui.group.ConversationNotificationSettingsScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

/** Mute settings copy stays visible and readable across normal, active, and timed states. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ConversationMuteSettingsScreenshotTest : ShotsComposeTest() {
    @get:Rule val clock = ShotsClockRule(locale = Locale.US)

    /** The unmuted subtitle says that mute silences mentions too, before mute is selected. */
    @Test fun unmutedLightSaysMuteSilencesMentions() {
        capture("conversation_mute_unmuted_light", isMuted = false)
        composeRule
            .onNodeWithText(
                "Silences every alert from this chat, including mentions.",
                useUnmergedTree = true,
            ).assertExists()
    }

    /** The active durable-mute row says that mentions are silenced too. */
    @Test fun mutedDarkSaysMentionsAreMuted() {
        capture(null, isMuted = true)
        composeRule.onNodeWithText("Muted, including mentions.", useUnmergedTree = true).assertExists()
    }

    /** The timed-mute explanation remains visible at 200% text and in RTL. */
    @Test fun timedMuteRtlLargeTextKeepsTheMentionTextVisible() {
        capture(
            "conversation_mute_timed_rtl_large",
            isMuted = true,
            expiryMillis = 1_893_456_000_000L,
            fontScale = 2f,
            layoutDirection = LayoutDirection.Rtl,
        )
        composeRule
            .onNodeWithText(", including mentions.", substring = true, useUnmergedTree = true)
            .assertExists()
    }

    /** The settings of a muted chat say on every row with a switch, Mentions included, that its alerts are paused. */
    @Test fun everyAlertRowOfAMutedGroupSaysItIsPaused() {
        openMutedChat(isDm = false)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/conversation_mute_alert_rows_light.png")
        assertEveryRowPaused()
    }

    /** A muted direct chat pauses the same rows. */
    @Test fun everyAlertRowOfAMutedDirectChatSaysItIsPaused() {
        openMutedChat(isDm = true)
        assertEveryRowPaused()
    }

    /** The plain switches shown while the category rows load say the same. */
    @Test fun theSwitchesShownWhileCategoriesLoadSayTheyArePaused() {
        val appState = appState()
        composeRule.setScaledContent {
            ConversationAlertControls(
                appState = appState,
                groupIdHex = CHAT,
                isDm = false,
                legacyMode = ChatNotifyMode.ALL,
                isMuted = true,
                blockedChannels = emptySet(),
            )
        }
        assertEquals(ALERT_SWITCHES, alertSwitchIds().size)
        alertSwitchIds().forEach { id ->
            composeRule.onNodeWithTag("$ALERT_SWITCH_TAG$id").assertTextContains(PAUSED, substring = true)
        }
    }

    /** Opens a muted chat's notification settings and waits for its category rows. */
    private fun openMutedChat(isDm: Boolean) {
        val appState = appState()
        composeRule.setScaledContent {
            ConversationNotificationSettingsScreen(
                appState = appState,
                groupIdHex = CHAT,
                conversationTitle = "Garden",
                conversationAvatarUrl = null,
                isDm = isDm,
                isMuted = true,
                muteCommandPending = false,
                muteExpiryMillis = null,
                notifyForMode = ChatNotifyMode.ALL,
                vibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
                onBack = {},
                onToggleMute = {},
                onChooseVibrationPattern = {},
            )
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule
                .onAllNodesWithTag("$CATEGORY_ROW_TAG${NotificationChannelSpec.MENTIONS.id}")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    /** Checks the category row around each alert switch on screen. */
    private fun assertEveryRowPaused() {
        assertEquals(ALERT_SWITCHES, alertSwitchIds().size)
        alertSwitchIds().forEach { id ->
            composeRule.onNodeWithTag("$CATEGORY_ROW_TAG$id").assertTextContains(PAUSED, substring = true)
        }
    }

    /** The category of every alert switch on screen. */
    private fun alertSwitchIds(): List<String> =
        composeRule
            .onAllNodes(
                SemanticsMatcher("is an alert switch") { node ->
                    node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(ALERT_SWITCH_TAG) == true
                },
                useUnmergedTree = true,
            ).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.TestTag].removePrefix(ALERT_SWITCH_TAG) }

    /** A signed-in state with no chats, enough to prepare a conversation's notification categories. */
    private fun appState() =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { "muted-self" },
            accounts = emptyList(),
            activeAccountRef = "muted-account",
            profileReader = { null },
        )

    /** Render the same settings row used by the production screen at a stable width. */
    private fun capture(
        name: String?,
        isMuted: Boolean,
        expiryMillis: Long? = null,
        darkTheme: Boolean = false,
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(darkTheme = darkTheme, fontScale = fontScale, layoutDirection = layoutDirection) {
                Surface(modifier = Modifier.width(360.dp).testTag("conversation-mute-settings")) {
                    SettingsGroup {
                        row("mute") { rowContext ->
                            ConversationMuteSettingsSwitch(
                                rowContext = rowContext,
                                isMuted = isMuted,
                                muteExpiryMillis = expiryMillis,
                                muteCommandPending = false,
                                onToggleMute = {},
                            )
                        }
                    }
                }
            }
        }
        if (name != null) {
            composeRule.onNodeWithTag("conversation-mute-settings").captureRoboImage("src/test/snapshots/$name.png")
        }
    }

    private companion object {
        const val CHAT = "muted-chat"
        const val PAUSED = "Paused while this chat is muted"
        const val ALERT_SWITCH_TAG = "conversation-alert-"
        const val CATEGORY_ROW_TAG = "open-conversation-notification-"

        /** Messages, mentions and reactions. */
        const val ALERT_SWITCHES = 3
    }
}
