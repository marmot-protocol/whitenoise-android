package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The 12-screen tour on a phone-sized display: one path through every screen, a screen list and a way out. */
@Config(qualifiers = "en-rUS-w412dp-h915dp-xhdpi")
class LearnTourScreenshotTest : ShotsComposeTest() {
    private var closed = 0
    private val opened = mutableListOf<SettingsDetail>()
    private val openedUris = mutableListOf<String>()
    private var refuseUri = false

    private fun showTour(
        settingsAvailable: Boolean = true,
        darkTheme: Boolean = true,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalUriHandler provides
                    object : UriHandler {
                        override fun openUri(uri: String) {
                            if (refuseUri) throw IllegalArgumentException("No browser")
                            openedUris += uri
                        }
                    },
            ) {
                ShotsTheme(darkTheme = darkTheme, amoled = darkTheme, rtl = rtl, fontScale = fontScale) {
                    LearnWhiteNoiseScreen(
                        onBack = { closed++ },
                        openSetting = { detail -> if (settingsAvailable) ({ opened += detail }) else null },
                    )
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(600)
    }

    private fun openScreenList() {
        composeRule.onNodeWithTag(LEARN_TOPICS_BUTTON_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
    }

    private fun jumpTo(screen: LearnScreen) {
        openScreenList()
        composeRule.onNodeWithTag(LEARN_TOPICS_LIST_TAG).performScrollToNode(hasTestTag(learnTopicRowTag(screen)))
        composeRule.onNodeWithTag(learnTopicRowTag(screen)).performClick()
        composeRule.mainClock.advanceTimeBy(600)
    }

    private fun next() {
        composeRule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
    }

    private val titles =
        listOf(
            "Private messaging, made simple",
            "Find your people",
            "Talk in groups",
            "Reply, react and more",
            "Send more than text",
            "Speak, listen, translate",
            "Stay organized",
            "Privacy",
            "Your account",
            "Make it yours",
            "Built on Marmot",
            "Keep exploring",
        )

    @Test
    fun nextWalksEveryScreenInOrderAndDoneCloses() {
        assertEquals(LearnScreen.entries.size, titles.size)
        showTour()
        LearnScreen.entries.forEachIndexed { index, screen ->
            composeRule.onNodeWithText(titles[index]).assertIsDisplayed()
            composeRule.onNodeWithText("${index + 1} of ${titles.size}").assertIsDisplayed()
            val number = (index + 1).toString().padStart(2, '0')
            composeRule
                .onRoot()
                .captureRoboImage("src/test/snapshots/learn_screen_${number}_${screen.name.lowercase()}_amoled.png")
            if (index < titles.lastIndex) {
                composeRule.onNodeWithText("Next: ${titles[index + 1]}").assertIsDisplayed()
                next()
            }
        }
        composeRule.onNodeWithText("Done").assertIsDisplayed().performClick()
        assertEquals(1, closed)
    }

    @Test
    fun screenListMarksTheCurrentScreenAndJumps() {
        showTour()
        next()
        next()
        openScreenList()
        composeRule.onNodeWithTag(learnTopicRowTag(LearnScreen.Groups)).assertIsDisplayed().assertIsSelected()
        composeRule.onNodeWithTag(learnTopicRowTag(LearnScreen.People)).assertIsNotSelected()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_screens_amoled.png")
        composeRule.onNodeWithTag(learnTopicRowTag(LearnScreen.Send)).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Send more than text").assertIsDisplayed()
        composeRule.onNodeWithText("5 of 12").assertIsDisplayed()
        // Next continues in order from wherever the reader jumped.
        next()
        composeRule.onNodeWithText("Speak, listen, translate").assertIsDisplayed()
    }

    @Test
    fun rowsOpenTheirSettingsPage() {
        showTour()
        jumpTo(LearnScreen.Voice)
        composeRule.onNodeWithText("speak instead of typing", substring = true).performClick()
        jumpTo(LearnScreen.Privacy)
        composeRule.onNodeWithText("Block someone", substring = true).performClick()
        assertEquals(listOf(SettingsDetail.Composer, SettingsDetail.BlockedUsers), opened)
    }

    @Test
    fun rowsWithoutAnAvailablePageDoNothing() {
        showTour(settingsAvailable = false)
        jumpTo(LearnScreen.Voice)
        composeRule.onNodeWithText("speak instead of typing", substring = true).assertHasNoClickAction()
        composeRule.onNodeWithText("Offline Translator", substring = true).assertHasClickAction()
        assertEquals(emptyList<SettingsDetail>(), opened)
    }

    @Test
    fun linkRowsOpenTheirPageAndSurviveAMissingBrowser() {
        showTour()
        jumpTo(LearnScreen.BuiltOnMarmot)
        val apps = composeRule.onNodeWithText("chat with you from any Marmot app", substring = true)
        apps.performClick()
        assertEquals(listOf(WhiteNoiseUrls.MARMOT_APPS), openedUris)
        refuseUri = true
        apps.performClick()
        composeRule.onNodeWithText("Built on Marmot").assertIsDisplayed()
    }

    @Test
    fun closeLeavesFromAnyScreen() {
        showTour()
        jumpTo(LearnScreen.Account)
        composeRule.onNodeWithTag(LEARN_CLOSE_BUTTON_TAG).performClick()
        assertEquals(1, closed)
    }

    @Test
    fun screenRtlLargeFont() {
        showTour(rtl = true, fontScale = 2f)
        jumpTo(LearnScreen.Account)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_account_rtl_large_font.png")
    }

    @Test
    fun screenLight() {
        showTour(darkTheme = false)
        jumpTo(LearnScreen.Send)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_send_light.png")
    }
}
