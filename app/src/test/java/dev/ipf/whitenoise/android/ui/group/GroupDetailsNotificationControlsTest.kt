package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ErrorCollector
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupDetailsNotificationControlsTest {
    @get:Rule
    val composeRule = createComposeRule()

    @get:Rule
    val visualErrors = ErrorCollector()
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** New groups keep All; independent device switches can retain mentions-only and restore All. */
    @Test fun newGroupStartsWithAllAndCanChooseOnlyMentions() = verifyCategoryControls()

    @Test fun notificationCategoryControlsDark() = verifyCategoryControls(darkTheme = true, suffix = "_dark")

    @Test fun notificationCategoryControlsAmoled() {
        verifyCategoryControls(darkTheme = true, amoled = true, suffix = "_amoled")
    }

    /**
     * A legacy All choice still waiting to move to MDK shows as All in chat details while MDK reports direct mentions
     * only, after that MDK mode first showed as Only mentions.
     */
    @Test
    fun pendingAllChoiceShowsUntilMdkHoldsIt() {
        clearChoiceFiles()
        val fixture = notificationControlsFixture(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
        render(fixture, darkTheme = false, amoled = false)
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        composeRule.onNodeWithText(context.getString(R.string.notifications)).performScrollTo()
        awaitNotificationsValue(R.string.notify_only_mentions)
        val groupId = fixture.controller.group.groupIdHex
        fixture.appState.chatMutePreferences.setNotifyForMode(ACCOUNT_REF, groupId, ChatNotifyMode.ALL)
        awaitNotificationsValue(R.string.notify_all_messages)
    }

    /**
     * Opens the chat's Notifications page, turns Group messages and Reactions off, then Group messages back on, and
     * checks the saved choices, the switches and the screenshots along the way.
     */
    private fun verifyCategoryControls(
        darkTheme: Boolean = false,
        amoled: Boolean = false,
        suffix: String = "",
    ) {
        clearChoiceFiles()
        val fixture = notificationControlsFixture()
        val groupId = fixture.controller.group.groupIdHex
        render(fixture, darkTheme = darkTheme, amoled = amoled)
        composeRule.onNodeWithTag("chat_info.chat_settings").performScrollTo().performClick()
        composeRule
            .onNodeWithText(context.getString(R.string.notifications))
            .performScrollTo()
            .performClick()
        val messagesTag = "conversation-alert-messages_group"
        val reactionsTag = "conversation-alert-reactions_v2"
        // Capture the prepared category rows, not the transient delivery-only fallback.
        composeRule.waitUntil(5_000) {
            composeRule
                .onAllNodesWithTag("open-conversation-notification-messages_group")
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag(messagesTag).assertIsOn()
        composeRule.onNodeWithTag("conversation-alert-mentions").assertIsOn()
        visualErrors.checkSucceeds {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/group_notify_new_all$suffix.png")
        }
        composeRule.onNodeWithTag(messagesTag).performClick()
        awaitSaved {
            ConversationAlertPreferences(context)
                .choice(ACCOUNT_REF, groupId, NotificationChannelSpec.GROUP_MESSAGES) == false &&
                alertControlReady(messagesTag, ToggleableState.Off)
        }
        composeRule.onNodeWithTag(reactionsTag).performClick()
        awaitSaved {
            ConversationAlertPreferences(context)
                .choice(ACCOUNT_REF, groupId, NotificationChannelSpec.REACTIONS) == false &&
                alertControlReady(reactionsTag, ToggleableState.Off)
        }
        composeRule.onNodeWithTag(messagesTag).assertIsOff()
        composeRule.onNodeWithTag(reactionsTag).assertIsOff()
        composeRule.onNodeWithTag("conversation-alert-mentions").assertIsOn()
        composeRule.waitForIdle()
        visualErrors.checkSucceeds {
            composeRule.onRoot().captureRoboImage("src/test/snapshots/group_notify_selected_mentions$suffix.png")
        }
        val restored = ConversationAlertPreferences(context)
        assertEquals(false, restored.choice(ACCOUNT_REF, groupId, NotificationChannelSpec.GROUP_MESSAGES))
        assertEquals(false, restored.choice(ACCOUNT_REF, groupId, NotificationChannelSpec.REACTIONS))
        composeRule.onNodeWithTag(messagesTag).performClick()
        awaitSaved {
            ConversationAlertPreferences(context)
                .choice(ACCOUNT_REF, groupId, NotificationChannelSpec.GROUP_MESSAGES) == true &&
                alertControlReady(messagesTag, ToggleableState.On)
        }
        composeRule.onNodeWithTag(messagesTag).assertIsOn()
    }

    /**
     * Waits for [condition] while idling the main looper, where the account-owned alert save resumes after its I/O —
     * the rule's `waitUntil` never idles it.
     */
    private fun awaitSaved(condition: () -> Boolean) =
        composeRule.waitUntil(5_000) {
            ShadowLooper.idleMainLooper()
            condition()
        }

    /**
     * Waits, idling the main looper, until the chat's Notifications row in details shows [label] as its value. The
     * row's merged node carries both its title and its value.
     */
    private fun awaitNotificationsValue(
        @StringRes label: Int,
    ) = awaitSaved {
        val row = hasText(context.getString(R.string.notifications))
        val value = hasText(context.getString(label), substring = true)
        composeRule.onAllNodes(row and value).fetchSemanticsNodes().isNotEmpty()
    }

    /** Clears the stored All/Only-mentions choices and the per-category alert choices before a test renders. */
    private fun clearChoiceFiles() {
        listOf("whitenoise.chat_mute", "whitenoise.conversation_alerts").forEach { name ->
            context
                .getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    /** Whether the switch tagged [tag] is enabled and shows [state]. */
    private fun alertControlReady(
        tag: String,
        state: ToggleableState,
    ): Boolean {
        val node =
            composeRule
                .onAllNodesWithTag(tag)
                .fetchSemanticsNodes()
                .singleOrNull()
                ?.config ?: return false
        return !node.contains(SemanticsProperties.Disabled) && node[SemanticsProperties.ToggleableState] == state
    }

    /** Renders chat details for [testController] in the requested theme and waits for the first frame. */
    private fun render(
        testController: GroupDetailsTestController,
        darkTheme: Boolean,
        amoled: Boolean,
    ) {
        composeRule.setUiOtherContent(darkTheme = darkTheme, amoled = amoled) {
            GroupDetailsScreen(
                appState = testController.appState,
                controller = testController.controller,
                onBack = {},
                onLeft = {},
                onOpenSearch = null,
                onStartGroupWithPeer = {},
            )
        }
        composeRule.waitForIdle()
    }
}

private const val ACCOUNT_REF = "account-a"
