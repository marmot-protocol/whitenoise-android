package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Registered gate for dictation return notices across notification taps (same profile and another profile) and
 * Activity configuration changes or recreation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class DictationReturnNoticeRoutingCoverageTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /** A notification for a chat of this profile replaces whatever was open before. */
    @Test
    fun aNotificationTapMentionsTheRecordingUnlessItOpensItsChat() {
        for ((before, tapped) in listOf(
            DictationReturnLanding.OriginChat to DictationReturnLanding.OtherChat,
            DictationReturnLanding.OtherChat to DictationReturnLanding.OriginChat,
            DictationReturnLanding.ChatList to DictationReturnLanding.OriginChat,
            DictationReturnLanding.ChatList to DictationReturnLanding.OtherChat,
        )) {
            composeRule.dictationReturnVisit("$before, tap opens $tapped", before) { visit ->
                visit.comeBack(tap = visit.tapOn(tapped))
                visit.assertMentioned(landing = tapped)
            }
        }
    }

    /** The same group in another profile is another chat, which does not show the recording. */
    @Test
    fun aNotificationForAnotherProfileMentionsTheRecordingOnce() {
        composeRule.dictationReturnVisit("tap for another profile", DictationReturnLanding.OriginChat) { visit ->
            visit.comeBack(tap = visit.tapOn(DictationReturnLanding.OriginChat, DICTATION_RETURN_OTHER_ACCOUNT.label))
            visit.awaitCondition("the profile never changed") {
                visit.app.activeAccountRef == DICTATION_RETURN_OTHER_ACCOUNT.label
            }
            visit.assertMentioned(times = 1)
        }
    }

    /** Turning the phone keeps the Activity and a new font size replaces it, and neither is another way back. */
    @Test
    fun turningThePhoneNeitherRepeatsNorLosesTheNotice() {
        for (change in DictationReturnChange.entries) {
            composeRule.dictationReturnVisit(
                "$change where the notice was shown",
                DictationReturnLanding.OtherChat,
            ) { visit ->
                visit.comeBack(look = DICTATION_RETURN_GLANCE_MILLIS)
                visit.apply(change)
                visit.assertMentioned(DictationReturnLanding.OtherChat)
            }
            composeRule.dictationReturnVisit("$change over the recording", DictationReturnLanding.OriginChat) { visit ->
                visit.comeBack(look = DICTATION_RETURN_GLANCE_MILLIS)
                visit.apply(change)
                visit.assertMentioned(DictationReturnLanding.OriginChat)
                visit.follow(visit.tapOn(DictationReturnLanding.OtherChat))
                visit.assertMentioned(times = 0)
            }
        }
    }
}
