package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunChatsScreenshotTest : ShotsComposeTest() {
    /** First launch offers an editable public name and a way into Settings before signup. */
    @Test fun light() {
        renderChats("first_run_chats_light", failed = false)
        composeRule
            .onNodeWithText("No phone number or email needed", substring = true)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        composeRule.onNodeWithText("Your account is ready", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Your public name").assertIsDisplayed()
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "White Noise")).assertExists()
        composeRule
            .onNodeWithTag("first_run.change_name")
            .assertIsEnabled()
            .assertTextEquals("Your public name", "Apricot Heron")
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription))
            .assert(SemanticsMatcher("rename") { it.config[SemanticsActions.OnClick].label == "Change name" })
        composeRule.onNodeWithTag("first_run.settings").assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Find people").assertIsEnabled()
        composeRule.onNodeWithText("Share your contact").assertIsEnabled()
        composeRule.onNodeWithText("Message the team").assertIsEnabled()
        composeRule.onNodeWithText("Use an existing account").assertIsEnabled()
    }

    @Test fun amoled() = renderChats("first_run_chats_amoled", failed = false, amoled = true)

    /** A short split-screen window compacts the brand area without shrinking text or tap targets. */
    @Config(qualifiers = "en-rUS-w360dp-h500dp-mdpi")
    @Test
    fun shortWindow() {
        renderChats("first_run_chats_short_amoled", failed = false, amoled = true)
        composeRule.onNodeWithTag("first_run.brand").assertWidthIsEqualTo(48.dp)
        val settings = composeRule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        val bounds = settings.fetchSemanticsNode().touchBoundsInRoot
        check(bounds.height >= 48f && bounds.width >= 48f) { "Settings touch area at mdpi: $bounds" }
        val signIn = composeRule.onNodeWithTag("first_run.signin")
        signIn.assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp)
        val row = signIn.fetchSemanticsNode()
        check(row.boundsInRoot.height == row.size.height.toFloat()) { "Clipped sign-in row at mdpi" }
    }

    /** Capture the initial viewport, then check that the final row can always be reached. */
    @Test fun rtlLargeText() {
        renderChats("first_run_chats_rtl_200", failed = false, amoled = true, rtl = true)
        composeRule
            .onNodeWithTag("first_run.signin")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
    }

    /** Longer translations may scroll, but every action must remain reachable at 200%. */
    @Config(qualifiers = "de-rDE-w360dp-h780dp-mdpi")
    @Test
    fun germanLargeText() {
        renderChats("first_run_chats_de_200", failed = false, amoled = true, large = true)
        composeRule
            .onNodeWithText("Beim Chatten oder Teilen entsteht sofort dein Konto.", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("first_run.settings").assertIsDisplayed()
        composeRule
            .onNodeWithTag("first_run.signin")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsEnabled()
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
        composeRule.onNodeWithTag("first_run.retry").assertTextEquals("Retry", "Message the team")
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

    /** The name is a local draft, with Save and Cancel in the standard dialog. */
    @Test fun editSuggestedName() {
        renderChats(null, failed = false, amoled = true)
        composeRule.onNodeWithTag("first_run.change_name").performClick()
        composeRule.onNodeWithText("Save").assertIsDisplayed()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/first_run_edit_name_amoled.png")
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
        composeRule.onNodeWithText("Opening a contact", substring = true).assertIsDisplayed()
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
        large: Boolean = rtl,
        connecting: Boolean = false,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = if (large) 2f else 1f),
            ) {
                WhiteNoiseTheme(darkTheme = amoled, amoled = amoled) {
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
        composeRule.onNodeWithText("Apricot Heron").assertIsDisplayed()
        if (name != null) composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
