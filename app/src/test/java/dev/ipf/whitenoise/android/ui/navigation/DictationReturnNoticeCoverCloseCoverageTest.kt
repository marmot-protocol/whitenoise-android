package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for dictation return notices when a covering surface closes over the recording's chat or a covering
 * window holds off a notice on another screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class DictationReturnNoticeCoverCloseCoverageTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /**
     * What covers the chat hides its Retry and Discard. Closing it shows them, so nothing has to be said over them, and
     * nothing about them anywhere else later.
     */
    @Test
    fun closingWhatCoversItsChatShowsTheRecordingWithoutANotice() {
        for (cover in DictationReturnCover.entries) {
            composeRule.dictationReturnVisit(
                "$cover closes",
                DictationReturnLanding.OriginChat,
                cover = cover,
            ) { visit ->
                visit.comeBack()
                visit.uncover(cover)
                visit.assertMentioned(DictationReturnLanding.OriginChat)
                visit.follow(visit.tapOn(DictationReturnLanding.OtherChat))
                visit.assertMentioned(times = 0)
            }
        }
    }

    /** A notice lasts two seconds, so one that starts underneath a window would be over before that window closes. */
    @Test
    fun aNoticeWaitsForTheWindowThatCoversTheScreen() {
        for (landing in listOf(DictationReturnLanding.OtherChat, DictationReturnLanding.ChatList)) {
            composeRule.dictationReturnVisit(
                "$landing underneath a profile",
                landing,
                cover = DictationReturnCover.Profile,
            ) { visit ->
                visit.comeBack()
                visit.assertNothingSaidYet()
                visit.uncover(DictationReturnCover.Profile)
                visit.assertMentioned(landing)
            }
        }
    }
}
