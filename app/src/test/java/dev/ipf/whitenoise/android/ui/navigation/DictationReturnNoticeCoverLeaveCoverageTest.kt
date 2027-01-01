package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for dictation return notices when someone leaves a covered or briefly glanced chat for another
 * screen without ever seeing the Retry/Discard recovery card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class DictationReturnNoticeCoverLeaveCoverageTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /** Someone who goes on to another chat from there never saw the recording, so it is said there once. */
    @Test
    fun leavingWhatCoversItsChatForAnotherOneMentionsTheRecordingOnce() {
        for (cover in DictationReturnCover.entries) {
            composeRule.dictationReturnVisit(
                "$cover, then another chat",
                DictationReturnLanding.OriginChat,
                cover = cover,
            ) { visit ->
                visit.comeBack()
                visit.follow(visit.tapOn(DictationReturnLanding.OtherChat))
                visit.assertMentioned(DictationReturnLanding.OtherChat)
            }
        }
    }

    /** A menu leaves the focus where it is, and still nobody sees what lies underneath it. */
    @Test
    fun aMenuOverItsChatKeepsTheNoticeForTheNextScreen() {
        composeRule.dictationReturnVisit("a message menu", DictationReturnLanding.OriginChat) { visit ->
            visit.comeBack(look = 0L)
            visit.openMessageMenu()
            visit.follow(visit.tapOn(DictationReturnLanding.OtherChat))
            visit.assertMentioned(DictationReturnLanding.OtherChat)
        }
    }

    /** Its chat was open long before the dictation failed, but someone who only glances at it may miss the card. */
    @Test
    fun aGlanceAtItsChatKeepsTheNoticeForTheNextScreen() {
        composeRule.dictationReturnVisit("a glance", DictationReturnLanding.OriginChat) { visit ->
            repeat(2) {
                visit.comeBack(look = DICTATION_RETURN_GLANCE_MILLIS)
                visit.leave()
            }
            visit.comeBack(look = DICTATION_RETURN_GLANCE_MILLIS)
            visit.follow(visit.tapOn(DictationReturnLanding.OtherChat))
            visit.assertMentioned(DictationReturnLanding.OtherChat)
        }
    }
}
