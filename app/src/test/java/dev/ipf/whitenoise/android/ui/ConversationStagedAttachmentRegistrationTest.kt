package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.CollectionRecoveryTarget
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.attachmentCollections
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A mounted conversation offers its composer's attachment-aware send to senders that bypass the composer,
 * such as dictation, and withdraws it as soon as the screen leaves composition.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class ConversationStagedAttachmentRegistrationTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The sender exists only while the screen is composed, and an empty shelf reports nothing staged. */
    @Test fun senderIsRegisteredWhileMountedAndWithdrawnOnExit() {
        val appState = appState()
        val controller = ConversationController(appState = appState, initialGroup = group())
        controller.markAuthoritativeTimelinePublishedForTest()
        var mounted by mutableStateOf(true)
        composeRule.setUiOtherContent {
            if (mounted) {
                ConversationScreen(
                    appState = appState,
                    chat =
                        ChatListItem(
                            group = group(),
                            latest = null,
                            otherMemberAccount = null,
                            memberCount = 2,
                            memberSnapshot = null,
                        ),
                    controller = controller,
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        val sender = controller.stagedAttachmentSender
        assertNotNull("the mounted screen registers its attachment send", sender)
        assertFalse("an empty shelf is not a staged send", sender!!.hasStagedAttachments())
        composeRule.runOnIdle { mounted = false }
        composeRule.waitForIdle()
        assertNull("leaving composition withdraws the send", controller.stagedAttachmentSender)
    }

    /** Opening only the replacement must show the old caption without taking over the editable composer. */
    @Test fun successorKeepsTypingSeparateFromTheOldDictation() {
        val app = appState()
        val current = group()
        val controller = ConversationController(appState = app, initialGroup = current)
        controller.markAuthoritativeTimelinePublishedForTest()
        val registry = app.attachmentCollections
        val notices = registry.retiredDictations
        val target = CollectionRecoveryTarget(ACCOUNT_REF, "a3".repeat(32), registry.admissions)
        notices.recover(target, "Old caption", retiredInStorage = true)
        notices.redirect(notices.words.value.single(), current.groupIdHex)
        var mounted by mutableStateOf(true)
        composeRule.setUiOtherContent {
            if (mounted) {
                ConversationScreen(
                    appState = app,
                    chat = ChatListItem(current, null, null, 2, null),
                    controller = controller,
                    onBack = {},
                )
            }
        }
        val composer = composeRule.onNode(hasSetTextAction())
        composer.performTextInput("New draft")
        composeRule.onNodeWithText("Show text").performClick()
        composeRule.onNodeWithText("Old caption").assertIsDisplayed()
        composeRule.onNodeWithText("The original chat ended.", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Close").performClick()
        composeRule.onNodeWithText("Discard").performClick()
        composeRule.onNodeWithText("Show text").assertDoesNotExist()
        composer.assertTextContains("New draft")
        composeRule.runOnIdle { mounted = false }
        composeRule.waitForIdle()
        assertTrue(notices.words.value.isEmpty())
        controller.onCleared()
    }

    /** A signed-in app state with one running local account and no persisted drafts. */
    private fun appState() =
        UiOtherFixtures.appState(
            context,
            ACCOUNT_REF,
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_ID)),
            accountIdHexResolver = { ACCOUNT_ID },
        )

    /** A two-member group the account administers, enough to mount the conversation. */
    private fun group() =
        UiOtherFixtures.groupRecord(GROUP_ID, "03".repeat(32)).copy(
            endpoint = "wss://relay.example",
            profilePresent = true,
            name = "Send group",
            admins = listOf(ACCOUNT_ID),
        )

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "a1".repeat(32)
        val GROUP_ID = "b2".repeat(32)
    }
}
