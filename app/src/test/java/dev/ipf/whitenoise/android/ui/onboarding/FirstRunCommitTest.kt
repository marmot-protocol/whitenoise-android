package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** First-run taps that create the account fire only on a deliberate commit, never on a draft. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunCommitTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun aTypedContactWaitsForGo() {
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { raw -> raw.takeIf { it == FRIEND } },
                onBack = {},
                onContact = { opened += it },
                onSearchByName = {},
            )
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        field.performTextInput(FRIEND)
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), opened)
        field.performImeAction()
        assertEquals(listOf(FRIEND), opened)
    }

    /** A user without a keyboard action can open a typed contact from the field. */
    @Test fun aTypedContactHasAnExplicitOpenAction() {
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { raw -> raw.takeIf { it == FRIEND } },
                onBack = {},
                onContact = { opened += it },
                onSearchByName = {},
            )
        }
        composeRule.onNodeWithTag("first_run.open_contact").assertDoesNotExist()
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).performTextInput(FRIEND)
        assertEquals(emptyList<String>(), opened)
        composeRule.onNodeWithContentDescription("Clear").assertExists()
        composeRule.onNodeWithTag("first_run.open_contact").performClick()
        assertEquals(listOf(FRIEND), opened)
    }

    /** Clearing a draft makes Paste available again. Neither operation creates an account. */
    @Test fun pasteWaitsForExplicitOpen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { raw -> raw.takeIf { it == FRIEND } },
                onBack = {},
                onContact = { opened += it },
                onSearchByName = {},
            )
        }
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).performTextInput("invalid")
        composeRule.onNodeWithTag("first_run.open_contact").performClick()
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).assertIsFocused()
        composeRule.onNodeWithContentDescription("Clear").performClick()
        composeRule.onNodeWithTag("first_run.open_contact").assertDoesNotExist()
        clipboard.clearPrimaryClip()
        composeRule.onNodeWithContentDescription("Paste").assertDoesNotExist()
        clipboard.setPrimaryClip(ClipData.newPlainText("contact", FRIEND))
        try {
            composeRule.onNodeWithContentDescription("Paste").assertIsEnabled().performClick()
            composeRule.onNodeWithText("That isn’t a White Noise contact", substring = true).assertDoesNotExist()
            assertEquals(emptyList<String>(), opened)
            composeRule.onNodeWithTag("first_run.open_contact").performClick()
            assertEquals(listOf(FRIEND), opened)
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    /** A rejected scan must not invalidate or submit a contact already in the field. */
    @Test fun invalidScanLeavesTypedContactAvailable() {
        val opened = mutableListOf<String>()
        var deliver: ((String) -> Unit)? = null
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { it.takeIf { value -> value == FRIEND } },
                onBack = {},
                onContact = { opened += it },
                onSearchByName = {},
                scannerContent = { _, scan -> deliver = scan },
            )
        }
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).performTextInput(FRIEND)
        composeRule.onNodeWithTag("first_run.scan").performClick()
        composeRule.runOnIdle { checkNotNull(deliver)("unrelated QR") }
        composeRule.onNodeWithText("That QR code doesn’t contain a White Noise profile.").assertExists()
        composeRule.onNodeWithText("That isn’t a White Noise contact", substring = true).assertDoesNotExist()
        assertEquals(emptyList<String>(), opened)
        composeRule.onNodeWithContentDescription("Clear").performClick()
        composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true).performTextInput(FRIEND)
        composeRule.onNodeWithText("That QR code doesn’t contain a White Noise profile.").assertDoesNotExist()
        composeRule.onNodeWithTag("first_run.open_contact").performClick()
        assertEquals(listOf(FRIEND), opened)
    }

    /** Reopening the scanner clears its error and only the active scan can open a profile. */
    @Test fun scannerRetryIgnoresOldResults() {
        val opened = mutableListOf<String>()
        var deliver: ((String) -> Unit)? = null
        var dismiss: (() -> Unit)? = null
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { raw -> raw.takeIf { it == FRIEND } },
                onBack = {},
                onContact = { opened += it },
                onSearchByName = {},
                scannerContent = { close, scan ->
                    dismiss = close
                    deliver = scan
                },
            )
        }
        val scan = composeRule.onNodeWithTag("first_run.scan")
        val error = composeRule.onNodeWithText("That QR code doesn’t contain a White Noise profile.")
        scan.performClick()
        composeRule.runOnIdle { checkNotNull(deliver)("unrelated QR") }
        error.assertExists()
        scan.performClick()
        error.assertDoesNotExist()
        val previous =
            composeRule.runOnIdle {
                checkNotNull(dismiss)()
                checkNotNull(deliver)
            }
        composeRule.waitForIdle()
        scan.performClick()
        composeRule.runOnIdle {
            previous(FRIEND)
            assertEquals(emptyList<String>(), opened)
            checkNotNull(deliver)(FRIEND)
            checkNotNull(deliver)(FRIEND)
            assertEquals(listOf(FRIEND), opened)
        }
    }

    /** Trying the scanner after a failed lookup must leave the field's own recovery hint intact. */
    @Test fun dismissingASecondScanRetainsTheRejectedDraftHint() {
        var deliver: ((String) -> Unit)? = null
        var dismiss: (() -> Unit)? = null
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { null },
                onBack = {},
                onContact = { error("Opened") },
                onSearchByName = {},
                scannerContent = { close, scan ->
                    dismiss = close
                    deliver = scan
                },
            )
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        field.performTextInput("Alex")
        field.performImeAction()
        val scan = composeRule.onNodeWithTag("first_run.scan")
        scan.performClick()
        composeRule.runOnIdle { checkNotNull(deliver)("unknown") }
        val warning = composeRule.onNodeWithText("That QR code doesn’t contain a White Noise profile.")
        warning.assertExists()
        field.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))
        composeRule.onNodeWithText("Try Search by name.", substring = true).assertExists()
        scan.performClick()
        composeRule.runOnIdle { checkNotNull(dismiss)() }
        warning.assertDoesNotExist()
        composeRule.onNodeWithText("Try Search by name.", substring = true).assertExists()
        composeRule.onNodeWithTag("first_run.open_contact").assertDoesNotExist()
    }

    /** Keyboard activation removes Open profile on failure, so focus must land back on the draft. */
    @Test fun keyboardFocusReturnsFromRejectedOpenAction() {
        lateinit var input: InputModeManager
        composeRule.setUiOtherContent {
            input = LocalInputModeManager.current
            FirstRunFindPage(resolve = { null }, onBack = {}, onContact = { error("Opened") }, onSearchByName = {})
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        field.performTextInput("Alex")
        composeRule.runOnIdle { check(input.requestInputMode(InputMode.Keyboard)) }
        val open = composeRule.onNodeWithTag("first_run.open_contact")
        open.performSemanticsAction(SemanticsActions.RequestFocus) { check(it()) }
        open.assertIsFocused()
        field.assertIsNotFocused()
        open.performSemanticsAction(SemanticsActions.OnClick)
        open.assertDoesNotExist()
        field.assertIsFocused()
    }

    /** An unrecognized draft points to name search and stays rejected until edited. */
    @Test fun anInvalidContactShowsAnErrorAndOpensNothing() {
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            FirstRunFindPage(resolve = { null }, onBack = {}, onContact = { opened += it }, onSearchByName = {})
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        field.performTextInput("Alex")
        field.performImeAction()
        composeRule.onNodeWithText("Try Search by name.", substring = true).assertExists()
        composeRule.onNodeWithTag("first_run.open_contact").assertDoesNotExist()
        composeRule.onNodeWithTag("first_run.search_by_name").assertIsEnabled()
        field.performTextReplacement("nsec1example")
        composeRule.onNodeWithText("Keep sign-in details private.", substring = true).assertExists()
        composeRule.onNodeWithTag("first_run.open_contact").assertDoesNotExist()
        assertEquals(emptyList<String>(), opened)
    }

    @Test fun signInMaterialNeverEntersTheContactDraft() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        composeRule.setUiOtherContent {
            FirstRunFindPage(resolve = { null }, onBack = {}, onContact = { error("Opened") }, onSearchByName = {})
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        val warning = composeRule.onNodeWithText("Keep sign-in details private.", substring = true)
        clipboard.setPrimaryClip(ClipData.newPlainText("sample", "nsec1example"))
        try {
            composeRule.onNodeWithContentDescription("Paste").assertIsEnabled().performClick()
            warning.assertExists()
            composeRule.onNodeWithTag("first_run.open_contact").assertDoesNotExist()
            field.performTextInput(FRIEND)
            warning.assertDoesNotExist()
            field.performTextReplacement("nsec1example")
            warning.assertExists()
            composeRule.onNodeWithText(FRIEND, useUnmergedTree = true).assertExists()
        } finally {
            clipboard.clearPrimaryClip()
        }
    }

    /** One warning at a time, and rejected input never invalidates an unchanged contact. */
    @Test fun scanReplacesBlockedPasteNoticeAndLeavesDraftUsable() {
        var deliver: ((String) -> Unit)? = null
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            FirstRunFindPage(
                resolve = { it.takeIf { value -> value == FRIEND } },
                onBack = {},
                onContact = { opened += it },
                onSearchByName = {},
                scannerContent = { _, scan -> deliver = scan },
            )
        }
        val field = composeRule.onNodeWithTag("first_run.contact", useUnmergedTree = true)
        val warning = composeRule.onNodeWithText("Keep sign-in details private.", substring = true)
        field.performTextReplacement("nsec1example")
        warning.assertExists()
        composeRule.onNodeWithTag("first_run.scan").performClick()
        composeRule.runOnIdle { checkNotNull(deliver)("unknown") }
        warning.assertDoesNotExist()
        val qr = composeRule.onNodeWithText("That QR code doesn’t contain a White Noise profile.")
        qr.assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        field.performTextInput(FRIEND)
        qr.assertDoesNotExist()
        field.performTextReplacement("nsec1example")
        warning.assertExists()
        field.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        composeRule.onNodeWithTag("first_run.open_contact").performClick()
        warning.assertDoesNotExist()
        assertEquals(listOf(FRIEND), opened)
    }

    /** The editor selects the suggestion and enables Save after the user replaces it. */
    @Test fun onlyANewNameCanBeSaved() {
        val saved = mutableListOf<String>()
        composeRule.setUiOtherContent {
            FirstRunChatsContent(
                nickname = "Apricot Heron",
                connecting = false,
                failed = false,
                suggestName = { "Cedar Wren" },
                onRename = { saved += it },
                onSettings = {},
                onAction = {},
            )
        }
        composeRule.onNodeWithTag("first_run.change_name").performClick()
        val name = composeRule.onNodeWithTag("first_run.name", useUnmergedTree = true)
        name.assertIsFocused()
        composeRule.onNodeWithText("Save").assertIsNotEnabled()
        name.performImeAction()
        assertEquals(emptyList<String>(), saved)
        name.performTextInput("Ash")
        composeRule.onNodeWithText("Ash", useUnmergedTree = true).assertExists()
        val randomize = composeRule.onNodeWithContentDescription("Suggest name")
        randomize.assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        randomize.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        randomize.performClick()
        randomize.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Cedar Wren"))
        randomize.assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        name.performTextReplacement("Cedar Wrenx")
        randomize.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        name.performTextReplacement("Cedar Wren")
        randomize.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        name.performTextReplacement("Maple Owl")
        randomize.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        composeRule.onNodeWithText("Save").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Maple Owl"), saved)
    }

    private companion object {
        const val FRIEND = "npub1friend"
    }
}
