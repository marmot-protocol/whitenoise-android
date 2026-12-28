package dev.ipf.whitenoise.android.ui.group

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpRect
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

/** Selecting several people on the real Members page, up to the one native call that removes them. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GroupMemberSelectionTest : GroupMemberSelectionPageTest() {
    /** Holding a row ticks that person and marks everyone else who can be removed, but never the admin's own row. */
    @Test fun holdingARowStartsSelectionWithThatPersonTicked() {
        open(listOf(ANA, BEN))
        row(ANA).performTouchInput { longClick() }
        count("1 selected")
        row(ANA).assertIsSelected()
        row(BEN).assertIsNotSelected().performClick()
        count("2 selected")
        row(ANA).performClick()
        count("1 selected")
        row(ANA).assertIsNotSelected()
        composeRule.onNode(ownRow and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)).assertDoesNotExist()
        composeRule.onNode(ownRow and hasClickAction()).assertDoesNotExist()
    }

    /** Select is a button in the header and an action on every row, and the count is a polite announcement. */
    @Test fun selectIsOfferedWithoutALongPressAndTheCountIsAnnounced() {
        open(listOf(ANA, BEN))
        composeRule.onNodeWithTag(START).performClick()
        count("0 selected")
        composeRule
            .onNodeWithTag(COUNT)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        val actions = rowActions(BEN)
        assertEquals("a member with a name has no key to copy", setOf("Select"), actions.keys)
        composeRule.runOnIdle { assertTrue(actions.getValue("Select")()) }
        count("1 selected")
        row(BEN).assertIsSelected()
    }

    /** A row titled by its public key keeps the title's copy action beside Select, and both of them work. */
    @Test fun aMemberShownByTheirKeyOffersBothCopyAndSelect() {
        open(listOf(NAMELESS, BEN))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val copy = context.getString(R.string.public_key_copy_action_with_value, NAMELESS_NPUB)
        val actions = rowActions(NAMELESS)
        assertEquals(setOf("Select", copy), actions.keys)
        composeRule.runOnIdle { assertTrue(actions.getValue(copy)()) }
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        assertEquals(NAMELESS_NPUB, clip?.getItemAt(0)?.text?.toString())
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(actions.getValue("Select")()) }
        count("1 selected")
        row(NAMELESS).assertIsSelected()
    }

    /** At double text size on a narrow screen the heading still fits beside Select, the filter and search. */
    @Config(qualifiers = "en-w320dp-h600dp-mdpi")
    @Test
    fun theHeadingStaysWholeBesideTheControlsOnANarrowScreen() {
        openAtDoubleTextSize()
        val heading = headingWithWholeWords()
        val select = composeRule.onNodeWithContentDescription("Select").getUnclippedBoundsInRoot()
        assertTrue("the controls stay on the heading's line", select.top < heading.bottom)
    }

    /** Russian has the longest heading. It stays whole too, with every control still on the screen. */
    @Config(qualifiers = "ru-w320dp-h600dp-mdpi")
    @Test
    fun theLongestHeadingStaysWholeOnANarrowScreen() {
        openAtDoubleTextSize()
        headingWithWholeWords()
        composeRule.onNodeWithTag(MEMBER_SELECTION_START_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(MEMBER_LIST_VIEW_BUTTON_TAG).assertIsDisplayed()
    }

    /** Someone who is not an admin sees the ordinary Members page. */
    @Test fun aNonAdminNeverSeesSelection() {
        open(listOf(ANA, BEN), admins = listOf(ANA))
        composeRule.onNodeWithTag(START).assertDoesNotExist()
        val config = row(BEN).fetchSemanticsNode().config
        assertFalse(SemanticsActions.OnLongClick in config)
        assertFalse(SemanticsActions.CustomActions in config)
        row(BEN).performTouchInput { longClick() }
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
    }

    /** Searching leaves the ticks alone, and someone the search hides stays in the confirmation. */
    @Test fun searchKeepsTheSelection() {
        open(listOf(ANA, BEN, CLEO))
        hold(ANA)
        composeRule.onNodeWithContentDescription("Search members").performClick()
        composeRule.onNodeWithTag("chat_info.member_search").performTextReplacement("ben")
        row(ANA).assertDoesNotExist()
        count("1 selected")
        row(BEN).performClick()
        count("2 selected")
        openReview()
        composeRule.onNodeWithText("Remove 2 members?").assertExists()
        inReview("Ana").assertExists()
        inReview("Ben").assertExists()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.onNodeWithContentDescription("Search members").performClick()
        row(ANA).assertIsSelected()
        row(BEN).assertIsSelected()
        row(CLEO).assertIsNotSelected()
    }

    /** A role filter and another sort leave the ticks alone, and someone the filter hides stays in the confirmation. */
    @Test fun aRoleFilterAndSortKeepTheSelection() {
        open(listOf(ANA, BEN, CLEO), admins = listOf(SELF, BEN))
        hold(ANA)
        chooseView(GroupMemberRoleFilter.Admins, GroupMemberSort.NameDescending)
        composeRule.onNodeWithTag(rowTag(ANA)).assertDoesNotExist()
        composeRule.onNodeWithTag(rowTag(CLEO)).assertDoesNotExist()
        count("1 selected")
        row(BEN).performClick()
        count("2 selected")
        openReview()
        composeRule.onNodeWithText("Remove 2 members?").assertExists()
        inReview("Ana").assertExists()
        inReview("Ben", "Admin").assertExists()
        inReview("Cleo").assertDoesNotExist()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        chooseView(GroupMemberRoleFilter.All)
        row(ANA).assertIsSelected()
        row(BEN).assertIsSelected()
        row(CLEO).assertIsNotSelected()
    }

    /** One confirmation names everyone, points out admins and reaches native once, even when it is tapped twice. */
    @Test fun oneConfirmationSendsOneCallWithExactlyTheSelectedPeople() {
        open(listOf(ANA, BEN, CLEO), admins = listOf(SELF, BEN))
        hold(ANA)
        row(BEN).performClick()
        openReview()
        composeRule.onNodeWithText("Remove 2 members?").assertExists()
        inReview("Ben", "Admin").assertExists()
        inReview("Ana").assert(hasText("Admin").not())
        inReview("Cleo").assertDoesNotExist()
        val confirm = composeRule.onNodeWithTag(CONFIRM).fetchSemanticsNode().config[SemanticsActions.OnClick]
        composeRule.runOnIdle {
            confirm.action?.invoke()
            confirm.action?.invoke()
        }
        settle { controller.appState.transientNotice != null }
        assertEquals(listOf(listOf(BEN, ANA)), native.calls.toList())
        val removed = AppText.Plural(R.plurals.toast_members_removed, 2)
        assertEquals(removed, controller.appState.transientNotice?.title)
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        composeRule.onNodeWithTag(rowTag(ANA)).assertDoesNotExist()
        composeRule.onNodeWithTag(rowTag(CLEO)).assertExists()
    }

    /** The rows go at once and the page is usable again while native still works. */
    @Test fun rowsLeaveAtOnceAndPeopleBeingRemovedCannotBeSelectedAgain() {
        open(listOf(ANA, BEN, CLEO))
        val release = CompletableDeferred<Unit>()
        native.onRemove = { ids ->
            release.await()
            native.remove(ids)
        }
        hold(ANA)
        row(BEN).performClick()
        confirm()
        settle { native.calls.isNotEmpty() }
        composeRule.onNodeWithTag(rowTag(ANA)).assertDoesNotExist()
        composeRule.onNodeWithTag(rowTag(BEN)).assertDoesNotExist()
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        hold(CLEO)
        count("1 selected")
        release.complete(Unit)
        settle { controller.appState.transientNotice != null }
        row(CLEO).assertIsSelected()
    }

    /** Someone who leaves drops out of the count, the open confirmation and the call, and is not ticked on return. */
    @Test fun someoneWhoLeavesBeforeTheConfirmationDropsOut() {
        open(listOf(ANA, BEN))
        hold(ANA)
        row(BEN).performClick()
        openReview()
        rosterBecomes(listOf(SELF, BEN))
        composeRule.onNodeWithText("Remove 1 member?").assertExists()
        inReview("Ana").assertDoesNotExist()
        rosterBecomes(listOf(SELF, ANA, BEN))
        composeRule.onNodeWithText("Remove 1 member?").assertExists()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        count("1 selected")
        row(ANA).assertIsNotSelected()
        confirm()
        settle { native.calls.isNotEmpty() }
        assertEquals(listOf(listOf(BEN)), native.calls.toList())
    }

    /** Losing admin rights closes the confirmation and the selection, and getting them back restores neither. */
    @Test fun losingAdminRightsEndsSelectionAndRemovesNobody() {
        open(listOf(ANA, BEN))
        hold(ANA)
        openReview()
        administersNow(false)
        composeRule.onNodeWithTag(CONFIRM).assertDoesNotExist()
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        composeRule.onNodeWithTag(START).assertDoesNotExist()
        administersNow(true)
        composeRule.onNodeWithTag(START).assertExists()
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        assertTrue(native.calls.isEmpty())
    }

    /** Switching account closes the confirmation and the selection, and switching back restores neither. */
    @Test fun switchingAccountEndsSelectionAndRemovesNobody() {
        open(listOf(ANA, BEN))
        hold(ANA)
        openReview()
        composeRule.runOnIdle { controller.appState.replaceActiveAccountForTest("account-b") }
        composeRule.onNodeWithTag(CONFIRM).assertDoesNotExist()
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        composeRule.runOnIdle { controller.appState.replaceActiveAccountForTest(ACCOUNT_REF) }
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        composeRule.onNodeWithTag(CONFIRM).assertDoesNotExist()
        assertTrue(native.calls.isEmpty())
    }

    /** Recreation keeps the ticks in a long list, also for someone who is scrolled out of view. */
    @Test fun rotationAndScrollingKeepTheSelectionInALargeGroup() {
        val crowd = List(120) { "%064x".format(it + 0x1000) }
        val restoration = StateRestorationTester(composeRule)
        prepare(listOf(ANA, BEN) + crowd, admins = listOf(SELF))
        restoration.setContent { WhiteNoiseTheme(darkTheme = false) { Page() } }
        composeRule.waitForIdle()
        hold(ANA)
        val last = crowd.maxBy(::nameOf)
        tick(last)
        count("2 selected")
        restoration.emulateSavedInstanceStateRestore()
        count("2 selected")
        composeRule.onNodeWithTag(LIST).performScrollToKey(last)
        row(last).assertIsSelected()
        composeRule.onNodeWithTag(LIST).performScrollToKey(ANA)
        row(ANA).assertIsSelected()
    }

    /** Back ends selection first and leaves the page only on the next press. */
    @Test fun backEndsSelectionBeforeItLeavesThePage() {
        open(listOf(ANA, BEN))
        hold(ANA)
        Espresso.pressBack()
        composeRule.onNodeWithTag(COUNT).assertDoesNotExist()
        composeRule.onNodeWithTag("chat_info.members_screen").assertExists()
        assertEquals(0, backs)
        Espresso.pressBack()
        composeRule.runOnIdle { assertEquals(1, backs) }
    }

    /** Nobody ticked means nothing to remove. */
    @Test fun removeWaitsForSomeoneToBeTicked() {
        open(listOf(ANA, BEN))
        composeRule.onNodeWithTag(START).performClick()
        composeRule.onNodeWithTag(REMOVE).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
        row(ANA).performClick()
        composeRule.onNodeWithTag(REMOVE).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Disabled))
    }

    /** Opens the page with text at 200%, where three controls leave the heading the least room. */
    private fun openAtDoubleTextSize() = open(listOf(ANA, BEN), look = ShotsLook.DarkLargeRtl)

    /** Asserts that the list's own heading is one line, so no word in it is broken, and returns its bounds. */
    private fun headingWithWholeWords(): DpRect {
        val members = ApplicationProvider.getApplicationContext<Context>().getString(R.string.members)
        val inList = hasAnyAncestor(hasTestTag("chat_info.members_list"))
        val heading = composeRule.onNode(hasText(members) and isHeading() and inList, useUnmergedTree = true)
        val layouts = mutableListOf<TextLayoutResult>()
        heading.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("the heading breaks inside a word", 1, layouts.single().lineCount)
        return heading.getUnclippedBoundsInRoot()
    }
}
