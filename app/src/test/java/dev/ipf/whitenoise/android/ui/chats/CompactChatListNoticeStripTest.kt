package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies tap-anywhere and inline dismiss behavior on the compact chat-list notice strips. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class CompactChatListNoticeStripTest {
    @get:Rule val composeRule = createComposeRule()

    /** Tapping either the strip body or its trailing Review action opens relay review once per tap. */
    @Test fun relayWarningStripSupportsBodyTapAndActionTap() {
        var reviews = 0
        composeRule.setUiOtherContent {
            ChatRelayWarningBanner(critical = true, changed = false, onReview = { reviews++ })
        }
        composeRule.onNodeWithTag("chats.relay.warning").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, reviews) }
        composeRule.onNodeWithTag("chats.relay.review").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(2, reviews) }
    }

    /** Private-key reminder strip supports tapping the strip or Save key, and inline dismiss calls onNotNow. */
    @Test fun privateKeyReminderStripSupportsTapAndInlineDismiss() {
        var saves = 0
        var dismisses = 0
        composeRule.setUiOtherContent {
            PrivateKeyReminderBanner(onSaveKey = { saves++ }, onNotNow = { dismisses++ })
        }
        composeRule.onNodeWithTag(PRIVATE_KEY_REMINDER_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, saves) }
        composeRule.onNodeWithTag(PRIVATE_KEY_REMINDER_SAVE_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(2, saves) }
        composeRule.onNodeWithTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG).assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, dismisses)
            assertEquals(2, saves)
        }
    }
}
