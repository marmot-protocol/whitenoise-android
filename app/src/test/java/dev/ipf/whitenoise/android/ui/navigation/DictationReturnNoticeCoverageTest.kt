package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import dev.ipf.whitenoise.android.state.AppLockDelay
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for the notice about a dictation recording that waits in a chat.
 *
 * Covers plain returns, App Lock returns, and a lost other chat; notification routing, configuration changes, and
 * surfaces covering the chat live in the sibling `DictationReturnNotice*CoverageTest` classes so the suite parallelizes
 * across unit-test shards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class DictationReturnNoticeCoverageTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /** Coming back from another app shows the screen that was left. */
    @Test
    fun aPlainReturnMentionsTheRecordingUnlessItsChatIsOpen() {
        composeRule.everyDictationReturnLanding { it.comeBack() }
    }

    /** The lock screen replaces the shell, so the chat is only back some frames after the unlock. */
    @Test
    fun clearingAppLockMentionsTheRecordingUnlessItsChatIsOpen() =
        composeRule.everyDictationReturnLanding(lockDelay = AppLockDelay.Immediately) { visit ->
            visit.comeBack()
            visit.awaitLock(true)
            composeRule.runOnIdle { visit.app.appLock.markUnlockSucceeded() }
            visit.awaitLock(false)
        }

    /** Within its delay App Lock covers the app only until it has read the clock, without a prompt. */
    @Test
    fun anAppLockThatDecidesNotToLockMentionsTheRecordingUnlessItsChatIsOpen() =
        composeRule.everyDictationReturnLanding(lockDelay = AppLockDelay.FiveMinutes) { visit ->
            visit.comeBack()
            visit.awaitLock(false)
        }

    /** Words of a chat that is gone wait in the shell. The recording of another chat can still be finished there. */
    @Test
    fun aRecordingIsNotCalledLostBecauseAnotherChatIsGone() {
        composeRule.dictationReturnVisit("the other chat is gone", DictationReturnLanding.ChatList) { visit ->
            visit.loseTheOtherChat()
            visit.comeBack()
            visit.assertMentioned(DictationReturnLanding.ChatList)
        }
    }
}
