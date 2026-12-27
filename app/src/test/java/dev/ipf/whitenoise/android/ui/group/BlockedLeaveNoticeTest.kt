package dev.ipf.whitenoise.android.ui.group

import android.app.Application
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.BlockedLeaveEngine
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/**
 * GRP-075 on the real chat notice and the real Chat Info screen. Chat Info reads the group details as it opens, and
 * that read can finish while MarmotKit's window still withholds the permission to cancel.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class BlockedLeaveNoticeTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var showsChatInfo by mutableStateOf(false)
    private lateinit var controller: ConversationController

    /** Closes the conversation. */
    @After
    fun tearDown() = controller.onCleared()

    /** Both places keep a disabled Cancel leave until the live window arrives, and then the chat cancels once. */
    @Test
    fun chatCancelsOnceAfterTheLiveWindowArrives() = assertWaitsAndCancelsOnce(cancelsFromChatInfo = false)

    /** The same with the one tap in Chat Info. */
    @Test
    fun chatInfoCancelsOnceAfterTheLiveWindowArrives() = assertWaitsAndCancelsOnce(cancelsFromChatInfo = true)

    /** A resumed departure hides both actions even before the window withdraws its permission. */
    @Test
    fun resumedLeaveHidesCancelInChatAndChatInfoBeforeTheWindowChanges() {
        val engine = BlockedLeaveEngine(blocked = true)
        controller = engine.openConversation()
        render()
        settle { controller.canCancelBlockedLeave }
        assertCancelLeave(enabled = true)
        composeRule.runOnIdle { controller.applyGroupStateForTest(engine.group().copy(leaveBlocked = false)) }
        assertNoLeaveNotice()
        composeRule.runOnIdle { showsChatInfo = true }
        settle { controller.managementState != null }
        assertTrue("Chat Info must have read the details", controller.managementState != null)
        assertTrue("Chat Info must keep the resumed leave pending", controller.group.leaveRequestPending)
        assertTrue("The leave must stay unblocked", !controller.group.leaveBlocked)
        assertNoLeaveNotice()
        assertEquals(0, engine.cancellations.size)
    }

    /** A leave that is going ahead offers neither cancellation nor a membership refresh. */
    private fun assertNoLeaveNotice() {
        composeRule.onNodeWithText(app.getString(R.string.group_cancel_leave)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.group_leave_refresh_action)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.group_leave_blocked_hint)).assertDoesNotExist()
    }

    /** Opens the chat, then Chat Info, whose details read succeeds before the live window. */
    private fun assertWaitsAndCancelsOnce(cancelsFromChatInfo: Boolean) {
        val engine = BlockedLeaveEngine(blocked = true).apply { withholdPermissions() }
        controller = engine.openConversation()
        render()
        assertCancelLeave(enabled = false)
        composeRule.runOnIdle { showsChatInfo = true }
        settle { controller.managementState != null }
        assertTrue("Chat Info must have read the details", controller.managementState != null)
        assertCancelLeave(enabled = false)
        cancelButton().performClick()
        composeRule.runOnIdle { showsChatInfo = false }
        assertCancelLeave(enabled = false)
        assertEquals("a disabled button must not cancel", 0, engine.cancellations.size)

        composeRule.runOnIdle { showsChatInfo = cancelsFromChatInfo }
        engine.goLive()
        settle { controller.canCancelBlockedLeave }
        assertCancelLeave(enabled = true)
        cancelButton().performClick()
        settle { !controller.showsBlockedLeave }
        composeRule.onNodeWithText(app.getString(R.string.group_cancel_leave)).assertDoesNotExist()
        assertEquals(1, engine.cancellations.size)
        assertTrue(controller.isSelfMember)
    }

    /** The reason with one Cancel leave, and no Refresh. */
    private fun assertCancelLeave(enabled: Boolean) {
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.group_leave_blocked_hint)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.group_leave_refresh_action)).assertDoesNotExist()
        if (enabled) cancelButton().assertIsEnabled() else cancelButton().assertIsNotEnabled()
    }

    /** The one Cancel leave on screen, scrolled into view where the page scrolls. */
    private fun cancelButton() =
        composeRule.onNodeWithText(app.getString(R.string.group_cancel_leave)).also { button ->
            if (showsChatInfo) button.performScrollTo()
        }

    /** Pumps the main looper, where live windows are batched, until [condition] holds or the time is up. */
    private fun settle(condition: () -> Boolean) {
        val deadline = System.nanoTime() + SETTLE_NANOS
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(WINDOW_BATCH_MS))
            composeRule.waitForIdle()
            Thread.sleep(1)
        }
    }

    /** The notice at the bottom of the chat, under the chat's own condition for it, or Chat Info. */
    private fun render() {
        composeRule.setUiOtherContent(darkTheme = false) {
            Box(Modifier.fillMaxSize()) {
                if (showsChatInfo) {
                    GroupDetailsScreen(
                        appState = controller.appState,
                        controller = controller,
                        onBack = {},
                        onLeft = {},
                    )
                } else if (controller.showsBlockedLeave) {
                    BlockedLeaveComposerNotice(controller, controller.appState)
                }
            }
        }
    }

    private companion object {
        const val SETTLE_NANOS = 5_000_000_000L
        const val WINDOW_BATCH_MS = 10L
    }
}
