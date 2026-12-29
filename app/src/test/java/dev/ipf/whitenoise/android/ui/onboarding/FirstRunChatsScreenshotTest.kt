package dev.ipf.whitenoise.android.ui.onboarding

import android.content.res.Configuration
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppFontScale
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_OVERLAY_FRAME_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_REACTION_TEST_TAG
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.settledPracticeMenu
import dev.ipf.whitenoise.android.ui.settings.LEARN_NEXT_BUTTON_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_PRACTICE_REACT_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_PRACTICE_REPLY_TAG
import dev.ipf.whitenoise.android.ui.settings.LEARN_TOPICS_LIST_TAG
import dev.ipf.whitenoise.android.ui.settings.LearnScreen
import dev.ipf.whitenoise.android.ui.settings.LearnWhiteNoiseScreen
import dev.ipf.whitenoise.android.ui.settings.learnTopicRowTag
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunChatsScreenshotTest : ShotsComposeTest() {
    /** First launch offers an editable public name and a way into Settings before signup. */
    @Test fun light() {
        renderChats("first_run_chats_light", failed = false)
        composeRule
            .onNodeWithText("You’re ready to chat. Yes, already.")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        composeRule.onNodeWithText("Your account is ready", substring = true).assertDoesNotExist()
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "White Noise")).assertExists()
        composeRule
            .onNodeWithTag("first_run.change_name")
            .assertIsEnabled()
            .assertTextEquals("Hello, Apricot Heron")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assert(SemanticsMatcher("rename") { it.config[SemanticsActions.OnClick].label == "Change name" })
        composeRule.onNodeWithTag("first_run.settings").assertIsDisplayed().assertIsEnabled()
        val gear = composeRule.onNodeWithTag("first_run.settings").fetchSemanticsNode().touchBoundsInRoot
        with(composeRule.density) {
            check(gear.center.x == 44.dp.toPx() && gear.width >= 48.dp.toPx() && gear.height >= 48.dp.toPx())
        }
        val rows =
            listOf("find", "share", "group", "agent", "learn", "team", "signin").map {
                composeRule
                    .onNodeWithTag("first_run.$it")
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .fetchSemanticsNode()
                    .boundsInRoot
            }
        check(rows.zipWithNext().all { (a, b) -> a.bottom <= b.top && a.left == b.left && a.right == b.right })
        check(rows[3].top - rows[2].bottom == rows[1].top - rows[0].bottom)
        check(rows[4].top - rows[3].bottom > rows[1].top - rows[0].bottom)
        check(rows[6].top - rows[5].bottom == rows[4].top - rows[3].bottom)
        composeRule.onNodeWithText("New group").assertIsEnabled()
        composeRule.onNodeWithText("Find people").assertIsEnabled()
        composeRule.onNodeWithText("Share your contact").assertIsEnabled()
        composeRule.onNodeWithText("Take a quick tour").assertIsEnabled()
        composeRule.onNodeWithText("Chat with the team").assertIsEnabled()
        composeRule.onNodeWithText("Use an existing account").assertIsEnabled()
    }

    @Test fun amoled() = renderChats("first_run_chats_amoled", failed = false, amoled = true)

    /** The optional tour explains sharing before an account exists, without a shortcut that would create one. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun firstRunTour() {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                // Android ripples can still be fading behind the next menu after the Compose clock settles.
                CompositionLocalProvider(LocalRippleConfiguration provides null) {
                    LearnWhiteNoiseScreen(onBack = {})
                }
            }
        }
        composeRule.onNodeWithText("Private messaging, made simple").assertIsDisplayed()
        nextScreen()
        composeRule.onNodeWithText("Find your people").assertIsDisplayed()
        composeRule.onNodeWithText("Show your QR code", substring = true).assertHasNoClickAction()
        nextScreen()
        composeRule.onNodeWithText("Tap the pencil, then New group", substring = true).assertIsDisplayed()
        nextScreen()
        composeRule.onNodeWithText("Swipe right on a message to reply by default", substring = true).assertIsDisplayed()
        // The practice chat opens from its rows, which work before an account exists.
        composeRule.onNodeWithText("See you tomorrow!").assertDoesNotExist()
        composeRule.onNodeWithTag(LEARN_PRACTICE_REACT_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("See you tomorrow!").performTouchInput { longClick() }
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Reply").assertIsDisplayed()
        composeRule.onNodeWithText("Copy").assertIsDisplayed()
        composeRule.onNodeWithText("Forward").assertIsDisplayed()
        composeRule.onNodeWithText("More actions").assertIsDisplayed()
        composeRule.settledPracticeMenu().captureRoboImage("src/test/snapshots/first_run_learn_menu_amoled.png")
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithTag(FOCUSED_OVERLAY_FRAME_TEST_TAG).assertDoesNotExist()
        composeRule.onNodeWithText("Coffee at ten?").performTouchInput { longClick() }
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Edit").assertIsDisplayed()
        composeRule.settledPracticeMenu().captureRoboImage("src/test/snapshots/first_run_learn_own_menu_amoled.png")
        composeRule.onNodeWithTag("$MESSAGE_ACTION_REACTION_TEST_TAG:👍").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("See you tomorrow!").performTouchInput { longClick() }
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Reply").performClick()
        composeRule.mainClock.advanceTimeBy(900)
        composeRule.onNodeWithText("Demo contact").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Cancel reply").performClick()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        continueToTheLastScreen()
    }

    private fun nextScreen() {
        composeRule.onNodeWithTag(LEARN_NEXT_BUTTON_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
    }

    /** Past the practice chat the tour continues in order, and the screen list reaches the last screen directly. */
    private fun continueToTheLastScreen() {
        composeRule.onNodeWithText("Next: Send more than text").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Send more than text").assertIsDisplayed()
        // Before an account exists the tour offers no Settings shortcut.
        composeRule.onNodeWithText("Touch and hold the mic", substring = true).assertHasNoClickAction()
        composeRule.onNodeWithText("All topics").performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule
            .onNodeWithTag(LEARN_TOPICS_LIST_TAG)
            .performScrollToNode(hasTestTag(learnTopicRowTag(LearnScreen.BuiltOnMarmot)))
        composeRule.onNodeWithTag(learnTopicRowTag(LearnScreen.BuiltOnMarmot)).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("Built on Marmot").assertIsDisplayed()
        composeRule.onNodeWithText("Done").assertIsDisplayed()
    }

    /** In RTL the instruction and the practice gesture both use a left swipe. */
    @Test fun tourReplyRtl() = verifyRtlReply(signedIn = false)

    @Test fun settingsTourReplyRtl() = verifyRtlReply(signedIn = true)

    private fun verifyRtlReply(signedIn: Boolean) {
        composeRule.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    LearnWhiteNoiseScreen(onBack = {}, openSetting = { if (signedIn) ({}) else null })
                }
            }
        }
        repeat(3) { nextScreen() }
        composeRule.onNodeWithText("Swipe left on a message to reply by default", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Settings › Chats › Swipe actions", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag(LEARN_PRACTICE_REPLY_TAG).performClick()
        composeRule.mainClock.advanceTimeBy(600)
        composeRule.onNodeWithText("See you tomorrow!").performScrollTo().performTouchInput { swipeLeft() }
        composeRule.mainClock.advanceTimeBy(900)
        composeRule.onNodeWithText("Demo contact").assertIsDisplayed()
    }

    /** A short split-screen window fits every choice in 48 dp rows without shrinking text or clipping a row. */
    @Config(qualifiers = "en-rUS-w360dp-h500dp-mdpi")
    @Test
    fun shortWindow() {
        renderChats("first_run_chats_short_amoled", failed = false, amoled = true)
        composeRule.onNodeWithTag("first_run.brand").assertWidthIsEqualTo(48.dp)
        everyChoiceFits()
    }

    /** Slightly larger text still fits every choice, with no label cut off. */
    @Config(qualifiers = "en-rUS-w360dp-h500dp-mdpi")
    @Test
    fun shortWindowModerateText() {
        renderChats("first_run_chats_short_115", failed = false, amoled = true, fontScale = 1.15f)
        composeRule.onNodeWithTag("first_run.brand").assertWidthIsEqualTo(48.dp)
        everyChoiceFits()
    }

    /** The light theme parts its rows and rounds to whole pixels; the app's own 115% text still fits every choice. */
    @Config(qualifiers = "en-rUS-w360dp-h500dp-450dpi")
    @Test
    fun shortWindowLargeAppText() {
        renderChats(null, failed = false, appText = AppFontScale.Large)
        everyChoiceFits()
    }

    /** A window too short for the usual spacing takes the compact page, which fits every choice. */
    @Config(qualifiers = "en-rUS-w360dp-h640dp-mdpi")
    @Test
    fun mediumWindowModerateText() {
        renderChats(null, failed = false, amoled = true, fontScale = 1.15f)
        everyChoiceFits()
    }

    /** The shortest window with the usual spacing fits every choice too. */
    @Config(qualifiers = "en-rUS-w360dp-h720dp-mdpi")
    @Test
    fun usualSpacingModerateText() {
        renderChats(null, failed = false, amoled = true, fontScale = 1.15f)
        composeRule.onNodeWithTag("first_run.brand").assertWidthIsEqualTo(96.dp)
        everyChoiceFits()
    }

    /** Space under the status and navigation bars does not count as room for the choices. */
    @Test
    fun systemBarsMakeAWindowShort() {
        var short: List<Boolean>? = null
        composeRule.setContent {
            val withBars = isShortFirstRunWindow(PaddingValues(top = 40.dp, bottom = 48.dp))
            short = listOf(isShortFirstRunWindow(PaddingValues()), withBars)
        }
        composeRule.runOnIdle { assertEquals(listOf(false, true), short) }
    }

    /** Before Android 15 the configured screen height already leaves the bars out, so only the window height counts. */
    @Test
    fun systemBarsCountOnceBeforeAndroid15() {
        var short: Boolean? = null
        composeRule.setContent {
            val withoutBars = Configuration(LocalConfiguration.current).apply { screenHeightDp -= 50 }
            CompositionLocalProvider(LocalConfiguration provides withoutBars) {
                short = isShortFirstRunWindow(PaddingValues(top = 26.dp, bottom = 24.dp))
            }
        }
        composeRule.runOnIdle { assertEquals(false, short) }
    }

    /** Requires every first-start choice to be whole, enabled and at least 48 dp high without scrolling. */
    private fun everyChoiceFits() {
        val settings = composeRule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        val bounds = settings.fetchSemanticsNode().touchBoundsInRoot
        val target = with(composeRule.density) { 48.dp.toPx() }
        check(bounds.height >= target && bounds.width >= target) { "Settings touch area: $bounds" }
        listOf("find", "share", "group", "agent", "learn", "team", "signin").forEach { action ->
            val choice = composeRule.onNodeWithTag("first_run.$action")
            choice.assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
            val row = choice.fetchSemanticsNode()
            val visible = row.boundsInRoot.height
            check(visible == row.size.height.toFloat()) { "Clipped $action row: $visible of ${row.size.height} px" }
            val hasLabel = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
            val inRow = hasAnyAncestor(hasTestTag("first_run.$action"))
            val label = composeRule.onNode(inRow and hasLabel, useUnmergedTree = true).fetchSemanticsNode()
            val top = label.positionInRoot.y - row.positionInRoot.y
            check(top >= 0f && top + label.size.height <= row.size.height) { "Cut off $action label" }
        }
    }

    /** Capture the initial viewport, then check that the final row can always be reached. */
    @Test fun rtlLargeText() {
        renderChats("first_run_chats_rtl_200", failed = false, amoled = true, rtl = true)
        val signIn =
            composeRule
                .onNodeWithTag("first_run.signin")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()
        val row = signIn.fetchSemanticsNode()
        check(row.boundsInRoot.height == row.size.height.toFloat()) { "Clipped sign-in row after scrolling" }
    }

    /** Longer translations may scroll, but every action must remain reachable at 200%. */
    @Config(qualifiers = "de-rDE-w360dp-h780dp-mdpi")
    @Test
    fun germanLargeText() {
        renderChats("first_run_chats_de_200", failed = false, amoled = true, fontScale = 2f)
        composeRule
            .onNodeWithText("Du kannst loschatten. Ja, jetzt schon.", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        val signIn =
            composeRule
                .onNodeWithTag("first_run.signin")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()
        val row = signIn.fetchSemanticsNode()
        check(row.boundsInRoot.height == row.size.height.toFloat()) { "Clipped sign-in row after scrolling" }
    }

    /** Name search stays first even if the contact field needs more room. */
    @Config(qualifiers = "de-rDE-w360dp-h780dp-mdpi")
    @Test
    fun germanFindLargeText() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    FirstRunFindPage(resolve = { null }, onBack = {}, onContact = {}, onSearchByName = {})
                }
            }
        }
        composeRule.onNodeWithTag("first_run.search_by_name").assertIsDisplayed()
        composeRule.onNodeWithTag("first_run.scan").assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/first_run_find_de_200.png")
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun retryKeepsSignInAvailable() {
        renderChats("first_run_chats_retry", failed = true)
        composeRule.onNodeWithText("Couldn’t create your account", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Retry").assertIsEnabled()
        composeRule.onNodeWithTag("first_run.retry").assertTextEquals("Retry", "Chat with the team")
        composeRule.onNodeWithText("Share your contact").assertDoesNotExist()
        composeRule.onNodeWithText("Use an existing account").assertIsEnabled()
    }

    @Test fun settingUpReplacesTheChoices() {
        renderChats("first_run_chats_setting_up", failed = false, connecting = true)
        composeRule.onNodeWithText("Setting up your account…").assertIsDisplayed()
        composeRule.onNodeWithTag("first_run.change_name").assertDoesNotExist()
        composeRule.onNodeWithTag("first_run.settings").assertDoesNotExist()
        composeRule.onNodeWithText("Share your contact").assertDoesNotExist()
    }

    /** Contact entry, scan and search use one column. */
    @Test fun findPage() = renderFind("first_run_find_light", amoled = false)

    /** Check the contact field and option rows against the black background. */
    @Test fun findPageAmoled() = renderFind("first_run_find_amoled", amoled = true)

    /** The name is a local draft, with Save and Close in the standard sheet. */
    @Test fun editSuggestedName() {
        renderChats(null, failed = false, amoled = true)
        composeRule.onNodeWithTag("first_run.change_name").performClick()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNodeWithTag("sheet.surface").captureRoboImage("src/test/snapshots/first_run_edit_name_amoled.png")
    }

    /** Only a filled contact field offers Open profile, outside the input. */
    @Test fun contactDraft() {
        renderFind(null, amoled = true)
        val search = composeRule.onNodeWithTag("first_run.search_by_name")
        val scan = composeRule.onNodeWithTag("first_run.scan")
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        val before = listOf(search, scan).map { it.fetchSemanticsNode().boundsInRoot }
        check(before.first().bottom <= before.last().top)
        check(before.last().bottom <= field.fetchSemanticsNode().boundsInRoot.top)
        field.performTextInput("npub1friend")
        composeRule.onNodeWithText("Open profile").assertIsEnabled()
        check(before == listOf(search, scan).map { it.fetchSemanticsNode().boundsInRoot })
        composeRule.onRoot().captureRoboImage("src/test/snapshots/first_run_contact_draft_amoled.png")
    }

    /** A rejected draft leaves one recovery hint and returns focus to the editable field. */
    @Test fun rejectedContact() {
        renderFind(null, amoled = true)
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        field.performTextInput("Alex")
        composeRule.onNodeWithTag("first_run.open_contact").performClick()
        field.assertIsFocused()
        composeRule.onNodeWithText("Try Search by name.", substring = true).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/first_run_contact_invalid_amoled.png")
    }

    /** A bad QR is explained between its action and the untouched contact field. */
    @Test fun rejectedScan() {
        var deliver: ((String) -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                FirstRunFindPage(
                    resolve = { null },
                    onBack = {},
                    onContact = { error("Opened") },
                    onSearchByName = {},
                    scannerContent = { _, scan -> deliver = scan },
                )
            }
        }
        val scan = composeRule.onNodeWithTag("first_run.scan")
        scan.performClick()
        composeRule.runOnIdle { checkNotNull(deliver)("unknown") }
        val warning = composeRule.onNodeWithText("That QR code doesn’t contain a White Noise profile.")
        val bounds = warning.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        check(scan.fetchSemanticsNode().boundsInRoot.bottom <= bounds.top)
        check(bounds.bottom <= field.fetchSemanticsNode().boundsInRoot.top)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/first_run_scan_invalid_amoled.png")
    }

    /** Capture the same contact entry options in both themes. */
    private fun renderFind(
        name: String?,
        amoled: Boolean,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
                FirstRunFindPage(resolve = { null }, onBack = {}, onContact = {}, onSearchByName = {})
            }
        }
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithText("Scan QR code").assertIsEnabled()
        composeRule.onNodeWithText("Search by name").assertIsEnabled()
        if (name != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Render the first screen with the same suggested name across sizes, themes and setup states. */
    private fun renderChats(
        name: String?,
        failed: Boolean,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = if (rtl) 2f else 1f,
        connecting: Boolean = false,
        appText: AppFontScale = AppFontScale.Default,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = fontScale),
            ) {
                WhiteNoiseTheme(darkTheme = amoled, amoled = amoled, fontScale = appText.factor) {
                    FirstRunChatsContent(
                        nickname = "Apricot Heron",
                        connecting = connecting,
                        failed = failed,
                        retryDestination = if (failed) R.string.first_run_say_hi_team else null,
                        suggestName = { "Cedar Wren" },
                        onRename = {},
                        onSettings = {},
                        onAction = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("first_run.brand").assertIsDisplayed()
        composeRule.onNodeWithText("Apricot Heron", substring = true).assertIsDisplayed()
        if (name != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
