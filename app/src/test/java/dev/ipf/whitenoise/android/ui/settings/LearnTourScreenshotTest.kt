package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.robolectric.annotation.Config

/** The 12-screen tour on a phone-sized display: one path through every screen, a screen list and a way out. */
@Config(qualifiers = "en-rUS-w412dp-h915dp-xhdpi")
class LearnTourScreenshotTest : ShotsComposeTest() {
    private var closed = 0
    private val opened = mutableListOf<SettingsDetail>()
    private val openedUris = mutableListOf<String>()
    private val notices = mutableListOf<Pair<Int, TransientNoticeKind>>()
    private var refuseUri = false

    private fun showTour(
        settingsAvailable: Boolean = true,
        darkTheme: Boolean = true,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        val noticeHost =
            TopNoticeHost(SnackbarHostState(), notice = { null }, present = { res, kind -> notices += res to kind })
        composeRule.setContent {
            CompositionLocalProvider(
                LocalTopNoticeHost provides noticeHost,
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

    /**
     * Clicks through semantics so no press ripple is left on the captured screen. Platform ripples run outside the
     * test clock, so a touch would leave a half-faded highlight that varies between runs.
     */
    private fun tap(tag: String) {
        composeRule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    }

    /** Opens the All topics sheet. */
    private fun openScreenList() {
        tap(LEARN_TOPICS_BUTTON_TAG)
        composeRule.mainClock.advanceTimeBy(600)
    }

    /** Jumps to [screen] through the All topics sheet. */
    private fun jumpTo(screen: LearnScreen) {
        openScreenList()
        composeRule.onNodeWithTag(LEARN_TOPICS_LIST_TAG).performScrollToNode(hasTestTag(learnTopicRowTag(screen)))
        tap(learnTopicRowTag(screen))
        composeRule.mainClock.advanceTimeBy(600)
    }

    /** Moves to the next screen with the Next button. */
    private fun next() {
        tap(LEARN_NEXT_BUTTON_TAG)
        composeRule.mainClock.advanceTimeBy(600)
    }

    private val titles =
        listOf(
            "Private messaging, made simple",
            "Find your people",
            "Talk in groups",
            "Reply, react and more",
            "Send more than text",
            "Voice and language",
            "Stay organized",
            "Privacy",
            "Your account",
            "Make it yours",
            "Chat with AI agents",
            "Built on Marmot",
        )

    /** Walks every lesson and records its AMOLED layout. */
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

    /** The fill remains distinguishable from the track in light, dark and AMOLED themes. */
    @Test
    fun progressShowsASeparateTrackInEveryTheme() {
        val theme = mutableStateOf(false to false)
        composeRule.setContent {
            val (dark, amoled) = theme.value
            ShotsTheme(darkTheme = dark, amoled = amoled) { LearnWhiteNoiseScreen(onBack = {}) }
        }
        listOf(false to false, true to false, true to true).forEach { (dark, amoled) ->
            composeRule.runOnIdle { theme.value = dark to amoled }
            composeRule.mainClock.advanceTimeBy(600)
            val pixels = composeRule.onNodeWithTag(LEARN_PROGRESS_TAG).captureToImage().toPixelMap()
            val fill = pixels[pixels.width / 28, pixels.height / 2]
            val track = pixels[pixels.width / 2, pixels.height / 2]
            assertNotEquals("dark=$dark amoled=$amoled", fill, track)
        }
    }

    /** The list opens at the current lesson and identifies lessons already visited before jumping. */
    @Test
    fun screenListMarksTheCurrentScreenAndJumps() {
        showTour()
        next()
        next()
        openScreenList()
        composeRule.onNodeWithTag(learnTopicRowTag(LearnScreen.Groups)).assertIsDisplayed().assertIsSelected()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_screens_amoled.png")
        val people = learnTopicRowTag(LearnScreen.People)
        composeRule.onNodeWithTag(LEARN_TOPICS_LIST_TAG).performScrollToNode(hasTestTag(people))
        val seen = composeRule.onNodeWithTag(people).assertIsNotSelected().fetchSemanticsNode()
        assertEquals("Seen", seen.config[SemanticsProperties.StateDescription])
        val send = learnTopicRowTag(LearnScreen.Send)
        composeRule.onNodeWithTag(LEARN_TOPICS_LIST_TAG).performScrollToNode(hasTestTag(send))
        composeRule.onNodeWithTag(send).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Send more than text").assertIsDisplayed()
        composeRule.onNodeWithText("5 of 12").assertIsDisplayed()
        // Next continues in order from wherever the reader jumped.
        next()
        composeRule.onNodeWithText("Voice and language").assertIsDisplayed()
    }

    /** Rows with a settings page open that page through the host. */
    @Test
    fun rowsOpenTheirSettingsPage() {
        showTour()
        jumpTo(LearnScreen.Voice)
        composeRule.onNodeWithText("speak instead of typing", substring = true).performClick()
        composeRule.onNodeWithText("Translate messages on your device", substring = true).performClick()
        jumpTo(LearnScreen.Privacy)
        composeRule.onNodeWithText("Block someone", substring = true).performClick()
        jumpTo(LearnScreen.Agents)
        composeRule.onNodeWithText("Connect your AI agent", substring = true).performClick()
        assertEquals(
            listOf(
                SettingsDetail.Composer,
                SettingsDetail.Translation,
                SettingsDetail.BlockedUsers,
                SettingsDetail.AiAgents,
            ),
            opened,
        )
    }

    /** Before setup, settings rows are plain text while link rows still open. */
    @Test
    fun rowsWithoutAnAvailablePageDoNothing() {
        showTour(settingsAvailable = false)
        jumpTo(LearnScreen.Voice)
        composeRule.onNodeWithText("speak instead of typing", substring = true).assertHasNoClickAction()
        composeRule.onNodeWithText("Translate messages on your device", substring = true).assertHasNoClickAction()
        composeRule.onNodeWithText("Offline Speech to Text", substring = true).assertHasClickAction()
        assertEquals(emptyList<SettingsDetail>(), opened)
    }

    /** A browser refusal leaves the tour in place and shows a notice. */
    @Test
    fun linkRowsOpenTheirPageAndSurviveAMissingBrowser() {
        showTour()
        jumpTo(LearnScreen.BuiltOnMarmot)
        val apps = composeRule.onNodeWithText("compatible Marmot apps", substring = true)
        apps.performClick()
        assertEquals(listOf(WhiteNoiseUrls.MARMOT_APPS), openedUris)
        refuseUri = true
        apps.performClick()
        composeRule.onNodeWithText("Built on Marmot").assertIsDisplayed()
        assertEquals(listOf(R.string.learn_open_link_failed to TransientNoticeKind.Information), notices)
    }

    /** The practice chat stays out of the page until a gesture row asks for it, even before setup. */
    @Test
    fun practiceRowsOpenThePracticeChatInASheet() {
        showTour(settingsAvailable = false)
        jumpTo(LearnScreen.Reply)
        composeRule.onNodeWithText("See you tomorrow!").assertDoesNotExist()
        listOf(LEARN_PRACTICE_REPLY_TAG, LEARN_PRACTICE_REACT_TAG).forEach { tag ->
            val row = composeRule.onNodeWithTag(tag)
            assertEquals("Try it", row.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            row.performClick()
            composeRule.mainClock.advanceTimeBy(600)
            composeRule.onNodeWithTag(LEARN_PRACTICE_SHEET_TAG).assertIsDisplayed()
            composeRule.onNodeWithText("Practice chat · nothing is sent").assertIsDisplayed()
            composeRule.onNodeWithText("See you tomorrow!").assertIsDisplayed()
            if (tag == LEARN_PRACTICE_REACT_TAG) {
                composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_practice_sheet_amoled.png")
            }
            composeRule.onNodeWithContentDescription("Close").performClick()
            composeRule.mainClock.advanceTimeBy(600)
            composeRule.onNodeWithTag(LEARN_PRACTICE_SHEET_TAG).assertDoesNotExist()
        }
        composeRule
            .onNodeWithText(
                "Swipe right on a message to reply by default, " +
                    "or change the gesture in Settings › Chats › Swipe actions.",
            ).assertIsDisplayed()
        assertEquals(emptyList<SettingsDetail>(), opened)
    }

    /** With the practice chat in a sheet, the reply screen swipes like every other page. */
    @Test
    fun replyScreenSwipesToTheNextScreen() {
        showTour()
        jumpTo(LearnScreen.Reply)
        composeRule.onNodeWithTag(learnPageTag(LearnScreen.Reply)).performTouchInput { swipeLeft() }
        composeRule.mainClock.advanceTimeBy(900)
        composeRule.onNodeWithText("Send more than text").assertIsDisplayed()
        composeRule.onNodeWithText("5 of 12").assertIsDisplayed()
    }

    /** Close leaves the tour from any screen. */
    @Test
    fun closeLeavesFromAnyScreen() {
        showTour()
        jumpTo(LearnScreen.Account)
        composeRule.onNodeWithTag(LEARN_CLOSE_BUTTON_TAG).performClick()
        assertEquals(1, closed)
    }

    /** At the default font size every screen fits on a large phone without a scroll or its edge fade. */
    @Test
    fun noScreenScrollsOnALargePhone() = assertNoScreenScrolls()

    /** The same holds on a small phone, where the hero shrinks first. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun noScreenScrollsOnASmallPhone() = assertNoScreenScrolls()

    /** Every lesson fits the current viewport at the default font scale. */
    private fun assertNoScreenScrolls() {
        showTour()
        LearnScreen.entries.forEach { screen ->
            if (screen != LearnScreen.Welcome) jumpTo(screen)
            val page = composeRule.onNodeWithTag(learnPageTag(screen)).fetchSemanticsNode()
            val range = page.config[SemanticsProperties.VerticalScrollAxisRange]
            assertEquals("${screen.name} scrolls", 0f, range.maxValue(), 0f)
        }
    }

    /** The densest screens on a small phone, where the hero gives up the most room. */
    @Test
    @Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
    fun denseScreensOnASmallPhone() {
        showTour()
        listOf(LearnScreen.Send, LearnScreen.Privacy, LearnScreen.Account, LearnScreen.Yours).forEach { screen ->
            jumpTo(screen)
            composeRule
                .onRoot()
                .captureRoboImage("src/test/snapshots/learn_tour_${screen.name.lowercase()}_small_amoled.png")
        }
    }

    /** A dense screen in right-to-left layout at double font size. */
    @Test
    fun screenRtlLargeFont() {
        showTour(rtl = true, fontScale = 2f)
        jumpTo(LearnScreen.Account)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_account_rtl_large_font.png")
    }

    /** A screen in the light theme. */
    @Test
    fun screenLight() {
        showTour(darkTheme = false)
        jumpTo(LearnScreen.Send)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/learn_tour_send_light.png")
    }
}
