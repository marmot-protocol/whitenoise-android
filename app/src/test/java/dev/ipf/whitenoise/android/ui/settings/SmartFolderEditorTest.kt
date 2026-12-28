package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1100dp-mdpi")
class SmartFolderEditorTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Even after removing the last filter, the open group controls can be dismissed. */
    @Test fun emptyGroupOptionsCanStillBeClosed() {
        val root = render(SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD))))
        composeRule.onNodeWithTag("folder.options.").performClick()
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_ignore)).performClick()
        composeRule.onNodeWithTag("folder.not.").assertExists()
        composeRule.onNodeWithTag("folder.options.").performClick()
        composeRule.onNodeWithTag("folder.not.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.options.").assertDoesNotExist()
        assertTrue(root.value.children.isEmpty())
    }

    /** Two equal groups must retain independent disclosure state across an index change. */
    @Test fun deletingFirstGroupKeepsSecondGroupOptionsOpen() {
        val child = SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD)))
        val root = render(SmartFolderFilter.Group(children = listOf(child, child)))
        composeRule.onNodeWithTag("folder.subgroup.1").performClick()
        composeRule.onNodeWithTag("folder.options.1").performClick()
        composeRule.onNodeWithTag("folder.subgroup.0").performClick()
        composeRule.onNodeWithTag("folder.not.0").assertDoesNotExist()
        composeRule.onAllNodesWithText(context.getString(R.string.smart_folder_remove_group))[0].performClick()
        composeRule.onNodeWithTag("folder.not.0").assertExists()
        composeRule.onNodeWithTag("folder.subgroup.1").assertDoesNotExist()
        assertEquals(listOf(child), root.value.children)
    }

    /** Unsupported rules can go straight to a preset without first saving an intermediate default. */
    @Test fun unreadableRulesCanBeReplacedDirectlyAfterConfirmation() {
        val root = renderPanel(null, unreadable = true)
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_start)).assertExists()
        choosePreset(R.string.smart_folder_pending)
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_invalid)).assertExists()
        assertNull(root.value)
        choosePreset(R.string.smart_folder_pending)
        composeRule.onNodeWithTag("folder.confirmPreset").performClick()
        composeRule.waitForIdle()
        assertEquals(firstFolderRule(SmartFolderFilter.Condition(FolderField.PENDING_SEND)), root.value)
    }

    /** Reset removes flat predicates together, keeping an explicit exclusion of accepted chats. */
    @Test fun confirmedResetPreservesAcceptanceAndCancellingLeavesAllFilters() {
        val accepted = SmartFolderFilter.Condition(FolderField.ACCEPTED, FolderMode.NONE)
        val unread = SmartFolderFilter.Condition(FolderField.UNREAD)
        val pinned = SmartFolderFilter.Condition(FolderField.PINNED)
        val unarchived = SmartFolderFilter.Condition(FolderField.ARCHIVED, FolderMode.NONE)
        val original = SmartFolderFilter.Group(children = listOf(accepted, unarchived, unread, pinned))
        val root = renderPanel(original)
        choosePreset(R.string.smart_folder_clear)
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(original, root.value)
        choosePreset(R.string.smart_folder_clear)
        composeRule.onNodeWithTag("folder.confirmPreset").performClick()
        composeRule.waitForIdle()
        assertEquals(original.copy(children = listOf(accepted)), root.value)
    }

    /** A negative condition stays in the draft until explicitly removed. */
    @Test fun absenceAndIgnoreAreDifferentDraftEdits() {
        val root = render(SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD))))
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_no_unread)).performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        assertEquals(FolderMode.NONE, (root.value.children.single() as SmartFolderFilter.Condition).mode)
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_ignore)).performClick()
        assertTrue(root.value.children.isEmpty())
    }

    /** The outer match mode and a subgroup exclusion can change independently. */
    @Test fun matchAnyAndNestedNotRemainIndependent() {
        val child = SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.MENTIONS)))
        val second = SmartFolderFilter.Condition(FolderField.UNREAD)
        val root = render(SmartFolderFilter.Group(children = listOf(child, second)))
        composeRule.onNodeWithTag("folder.match.").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_any)).performClick()
        composeRule.waitForIdle()
        assertFalse(root.value.all)
        composeRule
            .onNodeWithText(
                context.getString(R.string.smart_folder_all) + " · " +
                    context.resources.getQuantityString(R.plurals.smart_folder_group_items, 1, 1),
            ).performClick()
        composeRule.onNodeWithTag("folder.options.0").performClick()
        composeRule.onNodeWithTag("folder.not.0").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_not_hint)).performClick()
        composeRule.waitForIdle()
        assertTrue((root.value.children.first() as SmartFolderFilter.Group).not)
        assertFalse(root.value.not)
    }

    /** The People filter opens one page that lists people inline, so Save needs a selection and no picker chains. */
    @Test fun participantConditionRequiresSelectionBeforeSaveAndPickerPreservesChoices() {
        val root = render(SmartFolderFilter.Group())
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.addField.PARTICIPANTS").performClick()
        composeRule.onNodeWithTag(SMART_FOLDER_PEOPLE_PAGE_TAG).assertExists()
        composeRule.onNodeWithTag("folder.conditionDone").assertIsNotEnabled()
        composeRule.onNodeWithText("Agent").performClick()
        composeRule.onNodeWithTag("folder.conditionDone").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(setOf("a".repeat(64)), (root.value.children.single() as SmartFolderFilter.Condition).values)
    }

    /** Collapsing More options does not undo the exclusion or save it early in either editor. */
    @Test fun conditionEditorsKeepExclusionUntilSave() {
        val initial = SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD)))
        val root = render(initial)
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        excludeAndCollapse()
        assertEquals(initial, root.value)
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.waitForIdle()
        assertTrue((root.value.children.single() as SmartFolderFilter.Condition).not)
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.addField.PARTICIPANTS").performClick()
        composeRule.onNodeWithText("Agent").performClick()
        excludeAndCollapse()
        assertEquals(1, root.value.children.size)
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.waitForIdle()
        val people =
            root.value.children
                .filterIsInstance<SmartFolderFilter.Condition>()
                .single { it.field == FolderField.PARTICIPANTS }
        assertTrue(people.not)
        assertEquals(setOf("a".repeat(64)), people.values)
    }

    private fun excludeAndCollapse() {
        val options = composeRule.onNodeWithTag("folder.conditionOptions")
        options.performClick()
        composeRule.onNodeWithTag("folder.conditionNot").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_negate_condition)).performClick()
        options.performClick()
        composeRule.onNodeWithTag("folder.conditionNot").assertDoesNotExist()
    }

    /** Back from an unchanged People page just closes it and leaves the rule untouched. */
    @Test fun peoplePageBackWithoutChangesClosesAndKeepsTheRule() {
        val initial = SmartFolderFilter.Group()
        val root = render(initial)
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.addField.PARTICIPANTS").performClick()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithTag(SMART_FOLDER_PEOPLE_PAGE_TAG).assertDoesNotExist()
        assertEquals(initial, root.value)
    }

    /** Back after choosing people asks first, and Discard closes the page without changing the rule. */
    @Test fun peoplePageBackWithChangesConfirmsDiscard() {
        val initial = SmartFolderFilter.Group()
        val root = render(initial)
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.addField.PARTICIPANTS").performClick()
        composeRule.onNodeWithText("Agent").performClick()
        composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        composeRule.onNodeWithText(context.getString(R.string.folder_discard)).assertExists().performClick()
        composeRule.onNodeWithTag(SMART_FOLDER_PEOPLE_PAGE_TAG).assertDoesNotExist()
        assertEquals(initial, root.value)
    }

    /** Cancelling a condition leaves the draft and sibling groups intact. */
    @Test fun cancelDoesNotChangeTheRuleAndTreeEditsDoNotMutateSiblingGroups() {
        val initial = defaultSmartFolder()
        val root = render(initial)
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        composeRule.onNodeWithText(context.getString(R.string.yes)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(initial, root.value)
        val child = SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD)))
        val tree = SmartFolderFilter.Group(children = listOf(child, child))
        val changed = tree.updateAt(listOf(0, 0), SmartFolderFilter.Condition(FolderField.MENTIONS))
        assertEquals(child, changed.children[1])
        assertNotEquals(child, changed.children[0])
    }

    /** All read keeps the archive and acceptance constraints and checks for no unread messages. */
    @Test fun allReadPresetIncludesActiveAcceptedScopeAndManualUnreadPredicate() {
        val root = renderPanel(SmartFolderFilter.Group())
        choosePreset(R.string.smart_folder_preset_read)
        composeRule.onNodeWithTag("folder.confirmPreset").performClick()
        composeRule.waitForIdle()
        val selected = requireNotNull(root.value)
        assertTrue(selected.all)
        val conditions =
            selected.children
                .filterIsInstance<SmartFolderFilter.Condition>()
                .associateBy { it.field }
        assertEquals(setOf(FolderField.ARCHIVED, FolderField.ACCEPTED, FolderField.UNREAD), conditions.keys)
        assertEquals(FolderMode.NONE, conditions.getValue(FolderField.UNREAD).mode)
        assertEquals(FolderMode.NONE, conditions.getValue(FolderField.ARCHIVED).mode)
        assertEquals(FolderMode.PRESENT, conditions.getValue(FolderField.ACCEPTED).mode)
        assertFalse(conditions.containsKey(FolderField.MUTED))
    }

    /** More options in a rule says whether it is open, which its chevron alone tells only by sight. */
    @Test fun ruleOptionsReportTheirExpandedState() {
        render(SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD))))
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        val options = composeRule.onNodeWithTag("folder.conditionOptions").performScrollTo()
        val expanded = context.getString(R.string.smart_folder_quick_expanded)
        val collapsed = context.getString(R.string.smart_folder_quick_collapsed)
        options.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, collapsed)).performClick()
        options.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expanded))
    }

    /** Existing exclusions remain discoverable when group options are collapsed. */
    @Test fun extraLogicIsOptionalButAnExistingExclusionStaysVisible() {
        render(SmartFolderFilter.Group(not = true, children = listOf(SmartFolderFilter.Condition(FolderField.UNREAD))))
        composeRule.onNodeWithTag("folder.not.").assertExists()
        val options = composeRule.onNodeWithTag("folder.options.")
        val expanded = context.getString(R.string.smart_folder_quick_expanded)
        val collapsed = context.getString(R.string.smart_folder_quick_collapsed)
        options.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, expanded)).performClick()
        options.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, collapsed))
        composeRule.onNodeWithTag("folder.not.").assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_not_hint)).assertExists()
        composeRule.onNodeWithTag("folder.condition.0").performClick()
        composeRule.onNodeWithTag("folder.conditionNot").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.conditionOptions").performClick()
        composeRule.onNodeWithTag("folder.conditionNot").assertExists()
    }

    /** Checks that picking a field cannot change membership until the condition is saved. */
    @Test fun manualFolderAddsDefaultScopeOnlyWhenTheFirstConditionIsSaved() {
        val root = renderPanel(null)
        composeRule.onNodeWithTag("folder.presets").assertIsDisplayed()
        composeRule.onNodeWithTag("folder.group.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.addField.UNREAD").performClick()
        assertNull(root.value)
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        val defaults = defaultSmartFolder()
        assertEquals(
            defaults.copy(children = defaults.children + SmartFolderFilter.Condition(FolderField.UNREAD)),
            root.value,
        )
        composeRule
            .onNodeWithTag("folder.condition.0")
            .assertTextContains(context.getString(R.string.smart_folder_quick_not_archived))
        composeRule
            .onNodeWithTag("folder.condition.1")
            .assertTextContains(context.getString(R.string.smart_folder_accepted))
        composeRule
            .onNodeWithTag("folder.condition.2")
            .assertTextContains(context.getString(R.string.smart_folder_has_unread))
            .assertHasClickAction()
        composeRule.onNodeWithTag("folder.condition.3").assertDoesNotExist()
    }

    /** Checks that the pending preset shows the hint before hydration and hides it once hydrated. */
    @Test fun pendingPresetRequiresAPendingSendInTheDefaultScope() {
        val hydrated = mutableStateOf(false)
        val root = renderPanel(null, pendingSendsHydrated = hydrated)
        choosePreset(R.string.smart_folder_pending)
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_pending_hint)).assertExists()
        composeRule.onNodeWithTag("folder.group.").assertExists()
        val defaults = defaultSmartFolder()
        val pending = SmartFolderFilter.Condition(FolderField.PENDING_SEND, FolderMode.PRESENT)
        assertEquals(defaults.copy(children = defaults.children + pending), root.value)
        hydrated.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_pending_hint)).assertDoesNotExist()
    }

    /** Only replacement of existing rules requires confirmation. */
    @Test fun presetStartsDirectlyFromManualModeAndReplacementCanBeCancelled() {
        val root = renderPanel(null)
        choosePreset(R.string.smart_folder_preset_read)
        val read = root.value
        assertEquals(FolderMode.NONE, (read!!.children.last() as SmartFolderFilter.Condition).mode)
        choosePreset(R.string.smart_folder_preset_mentions)
        assertEquals(read, root.value)
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(read, root.value)
        choosePreset(R.string.smart_folder_preset_mentions)
        composeRule.onNodeWithTag("folder.confirmPreset").performClick()
        composeRule.waitForIdle()
        assertEquals(FolderField.MENTIONS, (root.value!!.children.last() as SmartFolderFilter.Condition).field)
    }

    /** A saved rule survives a cancelled replacement and changes only after confirmation. */
    @Test fun replacingSavedFiltersRequiresConfirmationAndCancelKeepsTheOriginal() {
        val root = renderPanel(null, legacy = true)
        choosePreset(R.string.smart_folder_preset_read)
        assertEquals(null, root.value)
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithTag("folder.add.").performScrollTo().performClick()
        composeRule.onNodeWithTag("folder.addField.UNREAD").performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        assertEquals(null, root.value)
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(null, root.value)
        composeRule.onNodeWithTag("folder.add.").performScrollTo().performClick()
        composeRule.onNodeWithTag("folder.addField.MENTIONS").performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.onNodeWithTag("folder.confirmPreset").performClick()
        composeRule.waitForIdle()
        assertEquals(FolderField.MENTIONS, (root.value!!.children.last() as SmartFolderFilter.Condition).field)
    }

    /** New conditions can be cancelled without inserting a placeholder. */
    @Test fun addingFilterCancellationDoesNotCreateAnEmptyRuleOrOfferRemoval() {
        val root = render(SmartFolderFilter.Group())
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.moreFilters").assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(1000L)
        composeRule.onNodeWithTag("folder.addField.DRAFT").assertIsDisplayed()
        composeRule.onNodeWithTag("folder.addField.DRAFT").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_ignore)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertTrue(root.value.children.isEmpty())
    }

    /** The chooser shows each field on a compact phone without a second disclosure. */
    @Test fun filterSheetShowsAllChoicesWithoutExpandingAndKeepsCompactTouchTargets() {
        render(SmartFolderFilter.Group())
        composeRule
            .onNodeWithTag("folder.add.")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.mainClock.advanceTimeBy(1000L)
        FolderField.entries.forEach { composeRule.onNodeWithTag("folder.addField.${it.name}").assertIsDisplayed() }
        val first = composeRule.onNodeWithTag("folder.addField.PARTICIPANTS").fetchSemanticsNode().boundsInRoot
        val next = composeRule.onNodeWithTag("folder.addField.UNREAD").fetchSemanticsNode().boundsInRoot
        assertTrue(first.height >= 48f)
        assertTrue(next.top - first.top <= 56f)
        composeRule.onNodeWithTag("folder.moreFilters").assertDoesNotExist()
    }

    /** A hidden match mode returns unchanged when a second condition is added. */
    @Test fun singleFilterHidesMatchChoiceWithoutChangingItsStoredMode() {
        val unread = SmartFolderFilter.Condition(FolderField.UNREAD)
        val root = render(SmartFolderFilter.Group(all = false, children = listOf(unread)))
        composeRule.onNodeWithTag("folder.match.").assertDoesNotExist()
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.onNodeWithTag("folder.addField.MENTIONS").performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        composeRule.onNodeWithTag("folder.match.").assertExists()
        assertFalse(root.value.all)
    }

    /** Large text in landscape still allows scrolling to the last field. */
    @Test
    @Config(qualifiers = "en-w640dp-h360dp-mdpi")
    fun shortLandscapeAtDoubleTextSizeCanReachTheLastFilter() {
        render(SmartFolderFilter.Group(), fontScale = 2f)
        composeRule.onNodeWithTag("folder.add.").performClick()
        composeRule.mainClock.advanceTimeBy(1000L)
        composeRule
            .onNodeWithTag("folder.addField.PINNED")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithTag("folder.conditionDone").assertExists()
    }

    /** A nested sibling must keep its position when a later row changes. */
    @Test fun editingAndRemovingAConditionAfterASubgroupKeepsTheOtherRowsIntact() {
        val siblings = listOf(SmartFolderFilter.Condition(FolderField.PINNED), defaultSmartFolder())
        val unread = SmartFolderFilter.Condition(FolderField.UNREAD)
        val root = renderPanel(SmartFolderFilter.Group(children = siblings + unread))
        val row = composeRule.onNodeWithTag("folder.condition.2")
        row.assertTextContains(context.getString(R.string.smart_folder_has_unread)).performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        val noUnread = context.getString(R.string.smart_folder_no_unread)
        composeRule.onNodeWithText(noUnread).performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        row.assertTextContains(noUnread)
        assertEquals(siblings + unread.copy(mode = FolderMode.NONE), root.value!!.children)
        row.performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_ignore)).performClick()
        row.assertDoesNotExist()
        assertEquals(siblings, root.value!!.children)
    }

    /** Cancelling a changed selection keeps the original condition and its position. */
    @Test fun cancellingAnActiveConditionEditPreservesTheExactDraft() {
        val defaults = defaultSmartFolder()
        val draft = SmartFolderFilter.Condition(FolderField.DRAFT, FolderMode.NONE)
        val initial = defaults.copy(children = defaults.children + draft)
        val root = renderPanel(initial)
        composeRule.onNodeWithTag("folder.condition.2").performScrollTo().performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_has_draft)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule
            .onNodeWithTag("folder.condition.2")
            .assertTextContains(context.getString(R.string.smart_folder_no_draft))
        assertEquals(initial, root.value)
    }

    /** Expanding a subgroup must preserve the enclosing negation. */
    @Test fun nestedNegatedRulesRemainCollapsedAndUnchangedUntilEdited() {
        val nested = SmartFolderFilter.Group(children = listOf(defaultSmartFolder()), not = true)
        val root = renderPanel(nested)
        composeRule.onNodeWithTag("folder.group.0").assertIsDisplayed()
        composeRule.onNodeWithTag("folder.condition.0.0").assertDoesNotExist()
        val count = context.resources.getQuantityString(R.plurals.smart_folder_group_items, 2, 2)
        composeRule.onNodeWithText(count, substring = true).performClick()
        composeRule.onNodeWithTag("folder.condition.0.0").assertHasClickAction()
        assertEquals(nested, root.value)
    }

    /** Restoring the editor keeps the newly added condition editable. */
    @Test fun activeConditionsSurviveSavedStateRestoration() {
        val restoration = StateRestorationTester(composeRule)
        var current: SmartFolderFilter.Group? = null
        restoration.setContent {
            var payload by androidx.compose.runtime.saveable.rememberSaveable {
                mutableStateOf(
                    dev.ipf.whitenoise.android.state.SmartFolderCodec
                        .encode(defaultSmartFolder()),
                )
            }
            val tree =
                dev.ipf.whitenoise.android.state.SmartFolderCodec
                    .decode(payload)!!
            current = tree
            WhiteNoiseTheme {
                Surface {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SmartFolderRulePanel(
                            SmartFolderPanelState(true, tree),
                            FolderPeople(emptyList()) { null },
                            onChange = {
                                payload =
                                    dev.ipf.whitenoise.android.state.SmartFolderCodec
                                        .encode(it)
                            },
                            legacyControls = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("folder.add.").performScrollTo().performClick()
        composeRule.onNodeWithTag("folder.addField.UNREAD").performClick()
        composeRule.onNodeWithTag("folder.mode").performClick()
        val noUnread = context.getString(R.string.smart_folder_no_unread)
        composeRule.onNodeWithText(noUnread).performClick()
        composeRule.onNodeWithTag("folder.conditionDone").performClick()
        val defaults = defaultSmartFolder()
        val edited =
            defaults.copy(
                children = defaults.children + SmartFolderFilter.Condition(FolderField.UNREAD, FolderMode.NONE),
            )
        composeRule.runOnIdle { assertEquals(edited, current) }
        restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle { assertEquals(edited, current) }
        composeRule.onNodeWithTag("folder.group.").assertExists()
        composeRule.onNodeWithTag("folder.condition.2").assertTextContains(noUnread).assertHasClickAction()
    }

    /** Switching to Match any changes only the group operator. */
    @Test fun changingMatchModePreservesBothConditionsAndTheirOrder() {
        val defaults = defaultSmartFolder()
        val root = renderPanel(defaults)
        composeRule.onNodeWithTag("folder.match.").performScrollTo().performClick()
        composeRule.onNodeWithText(context.getString(R.string.smart_folder_any)).performClick()
        composeRule.waitForIdle()
        assertEquals(defaults.copy(all = false), root.value)
        composeRule.onNodeWithTag("folder.condition.0").assertHasClickAction()
        composeRule.onNodeWithTag("folder.condition.1").assertHasClickAction()
    }

    /** Rotating during replacement keeps the confirmation open and cancellation safe. */
    @Test fun pendingLegacyReplacementSurvivesRotationAndCanStillBeCancelled() {
        val restoration = StateRestorationTester(composeRule)
        var changes = 0
        restoration.setContent {
            WhiteNoiseTheme {
                Surface {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SmartFolderRulePanel(
                            SmartFolderPanelState(false, null, true),
                            FolderPeople(emptyList()) { null },
                            onChange = { changes++ },
                            legacyControls = {},
                        )
                    }
                }
            }
        }
        choosePreset(R.string.smart_folder_preset_read)
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("folder.confirmPreset").assertExists()
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        assertEquals(0, changes)
        composeRule.onNodeWithTag("folder.confirmPreset").assertDoesNotExist()
    }

    /** Scrolls to the preset menu and chooses a localized entry. */
    private fun choosePreset(label: Int) {
        composeRule.onNodeWithTag("folder.presets").performScrollTo().performClick()
        composeRule.onNodeWithText(context.getString(label)).performClick()
    }

    /** Renders the rule panel for [initial] and returns the draft root its edits write to. */
    private fun renderPanel(
        initial: SmartFolderFilter.Group?,
        legacy: Boolean = false,
        unreadable: Boolean = false,
        pendingSendsHydrated: MutableState<Boolean> = mutableStateOf(false),
    ): MutableState<SmartFolderFilter.Group?> {
        val state = mutableStateOf(initial)
        composeRule.setUiOtherContent {
            Surface {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SmartFolderRulePanel(
                        SmartFolderPanelState(
                            unreadable || state.value != null,
                            state.value,
                            legacy,
                            pendingSendsHydrated.value,
                        ),
                        FolderPeople(emptyList()) { null },
                        onChange = { state.value = it },
                        legacyControls = {},
                    )
                }
            }
        }
        return state
    }

    /** Renders an editable tree and returns its current draft. */
    private fun render(
        initial: SmartFolderFilter.Group,
        fontScale: Float = 1f,
    ): MutableState<SmartFolderFilter.Group> {
        val state = mutableStateOf(initial)
        composeRule.setUiOtherContent(fontScale = fontScale) {
            Surface {
                SmartFolderEditor(
                    state.value,
                    FolderPeople(listOf(WhiteNoisePickerItem("a".repeat(64), "Agent", "agent"))) { null },
                    onChange = {
                        state.value =
                            it
                    },
                )
            }
        }
        return state
    }
}
