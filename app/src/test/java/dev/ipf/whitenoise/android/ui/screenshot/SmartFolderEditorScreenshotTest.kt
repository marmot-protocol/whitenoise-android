package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.settings.CHAT_FOLDER_EDIT_CONTENT_TAG
import dev.ipf.whitenoise.android.ui.settings.ChatFolderEditContent
import dev.ipf.whitenoise.android.ui.settings.ChatFolderEditFormState
import dev.ipf.whitenoise.android.ui.settings.FolderPeople
import dev.ipf.whitenoise.android.ui.settings.defaultSmartFolder
import dev.ipf.whitenoise.android.ui.settings.firstFolderRule
import dev.ipf.whitenoise.android.ui.settings.resetQuickFilters
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h1100dp-mdpi")
class SmartFolderEditorScreenshotTest : ShotsComposeTest() {
    /** A saved combination of active conditions in the light theme. */
    @Test fun quickMixedLight() = capture("smart_folder_quick_mixed_light", quick = true, mixed = true)

    /** Checks the seams between active condition rows on pure black. */
    @Test fun quickAmoled() = capture("smart_folder_quick_amoled", quick = true, mixed = true)

    @Test fun light() = capture("smart_folder_light")

    /** Shows an unmuted chat rule with a nested choice of unread messages or a draft. */
    @Test fun expandedGroup() = capture("smart_folder_active_group_amoled")

    @Test fun nested() = capture("smart_folder_nested", nested = true)

    @Test fun absenceDialog() = capture("smart_folder_absence_dialog", dialog = true)

    @Test fun moreOptions() = capture("smart_folder_options", options = true)

    @Test fun presetReplacement() = capture("smart_folder_replace", replace = true)

    @Test fun manualFolder() = capture("smart_folder_manual")

    /** Checks that a manual folder starts with the add action and no conditions. */
    @Test fun manualChoices() = capture("smart_folder_first_filter_light")

    /** Keeps the delivery limitation visible beside the pending preset. */
    @Test fun pendingMessages() = capture("smart_folder_pending_amoled")

    @Test fun singleMatch() = capture("smart_folder_single_match")

    @Test fun simpleExpanded() = capture("smart_folder_simple_expanded")

    @Test fun empty() = capture("smart_folder_empty", empty = true)

    @Test fun addFilterSheet() = capture("smart_folder_add_filter", add = true)

    /** The last filter choice stays reachable in the add-filter sheet in short landscape with large text. */
    @Test
    @Config(qualifiers = "en-w640dp-h360dp-mdpi")
    fun filterChoicesLandscapeLarge() =
        capture(
            "smart_folder_filters_landscape_large",
            add = true,
            scrollToLastFilter = true,
            largeText = true,
            record = false,
        )

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1100dp-mdpi")
    fun addFilterRtlLarge() = capture("smart_folder_add_filter_rtl_large", add = true, rtl = true)

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h1100dp-mdpi")
    fun rtlLarge() = capture("smart_folder_rtl_large", rtl = true)

    /** Renders the requested editor state and records the relevant screen, dialog or sheet. */
    @Suppress("LongMethod") // Render one fixed full form consistently across visual configurations.
    private fun capture(
        name: String,
        quick: Boolean = false,
        mixed: Boolean = false,
        nested: Boolean = false,
        dialog: Boolean = false,
        empty: Boolean = false,
        rtl: Boolean = false,
        options: Boolean = false,
        replace: Boolean = false,
        add: Boolean = false,
        scrollToLastFilter: Boolean = false,
        largeText: Boolean = false,
        record: Boolean = true,
    ) {
        var mentionLabel = ""
        val simpleExpanded = name.startsWith("smart_folder_simple_")
        val form = screenshotForm(name, quick, mixed, empty, nested)
        composeRule.setContent {
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            ShotsTheme(
                darkTheme = name.endsWith("_amoled"),
                amoled = name.endsWith("_amoled"),
                fontScale = if (rtl || largeText) 2f else 1f,
                rtl = direction == LayoutDirection.Rtl,
            ) {
                mentionLabel = stringResource(R.string.smart_folder_preset_mentions)
                ChatFolderEditContent(
                    state = form,
                    onUnreadOnlyChange = {},
                    onIncludeMutedChange = {},
                    onGroupsOnlyChange = {},
                    onArchivedOnlyChange = {},
                    onUnreadMentionsOnlyChange = {},
                    onDirectChatsOnlyChange = {},
                    onPinnedOnlyChange = {},
                    onOpenManualChats = {},
                    onOpenPeople = {},
                    onOpenPreview = {},
                    onSave = {},
                    onDelete = {},
                    onBack = {},
                    people = FolderPeople(listOf(WhiteNoisePickerItem("a".repeat(64), "Agent", "agent"))) { null },
                    onRulesChange = {},
                )
            }
        }
        if (name != "smart_folder_manual" && name != "smart_folder_single_match") {
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.filters"))
            composeRule.onNodeWithTag("folder.filters").performClick()
        }
        if (name == "smart_folder_active_group_amoled") {
            composeRule.onNodeWithTag("folder.subgroup.1").performClick()
        }
        if (quick) {
            val target = "folder.condition.2"
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag(target))
        }
        prepareCapture(
            CaptureActions(simpleExpanded, rtl, add, scrollToLastFilter, options, replace, dialog),
            mentionLabel,
        )
        val target =
            when {
                add -> composeRule.onNodeWithTag("sheet.surface")
                dialog || replace -> composeRule.onNode(isDialog())
                else -> composeRule.onRoot()
            }
        if (record) target.captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Builds a draft for one capture without changing it as the test opens the editor. */
    private fun screenshotForm(
        name: String,
        quick: Boolean,
        mixed: Boolean,
        empty: Boolean,
        nested: Boolean,
    ): ChatFolderEditFormState {
        val simpleExpanded = name.startsWith("smart_folder_simple_")
        val manual =
            simpleExpanded ||
                name in setOf("smart_folder_manual", "smart_folder_first_filter_light", "smart_folder_add_filter")
        val pending = name == "smart_folder_pending_amoled"
        val root =
            when {
                pending -> firstFolderRule(SmartFolderFilter.Condition(FolderField.PENDING_SEND))
                name == "smart_folder_active_group_amoled" -> groupedRules()
                else -> screenshotRules(quick, mixed, empty, nested)
            }
        return formState(manual, root.children.isEmpty(), name == "smart_folder_single_match", pending).copy(
            smartRoot = root.takeUnless { manual },
            includeMuted = simpleExpanded,
        )
    }

    /** Combines an outer mute restriction with an inner alternative. */
    private fun groupedRules(): SmartFolderFilter.Group {
        val either =
            SmartFolderFilter.Group(
                all = false,
                children =
                    listOf(
                        SmartFolderFilter.Condition(FolderField.UNREAD),
                        SmartFolderFilter.Condition(FolderField.DRAFT),
                    ),
            )
        return SmartFolderFilter.Group(
            children = listOf(SmartFolderFilter.Condition(FolderField.MUTED, FolderMode.NONE), either),
        )
    }

    /** Supplies flat, nested and empty rules in a predictable order. */
    private fun screenshotRules(
        quick: Boolean,
        mixed: Boolean,
        empty: Boolean,
        nested: Boolean,
    ): SmartFolderFilter.Group {
        val conditions =
            listOf(
                SmartFolderFilter.Condition(
                    FolderField.PARTICIPANTS,
                    FolderMode.ANY_OF,
                    setOf("a".repeat(64)),
                ),
                SmartFolderFilter.Condition(FolderField.UNREAD, FolderMode.NONE),
            )
        return when {
            quick && mixed ->
                defaultSmartFolder().copy(
                    children =
                        defaultSmartFolder().children +
                            listOf(
                                SmartFolderFilter.Condition(FolderField.UNREAD),
                                SmartFolderFilter.Condition(FolderField.DRAFT, FolderMode.NONE),
                                SmartFolderFilter.Condition(FolderField.MUTED),
                                SmartFolderFilter.Condition(FolderField.TYPE, FolderMode.GROUP),
                            ),
                )
            quick -> defaultSmartFolder().resetQuickFilters()
            empty -> SmartFolderFilter.Group()
            nested ->
                SmartFolderFilter.Group(
                    children =
                        conditions +
                            SmartFolderFilter.Group(
                                all = false,
                                not = true,
                                children =
                                    listOf(
                                        SmartFolderFilter.Condition(FolderField.DRAFT),
                                        SmartFolderFilter.Condition(FolderField.MENTIONS),
                                    ),
                            ),
                )
            else -> SmartFolderFilter.Group(children = conditions)
        }
    }

    /** Opens the requested control before recording its visible state. */
    private fun prepareCapture(
        actions: CaptureActions,
        mentionLabel: String,
    ) {
        if (actions.simple) expandSimple(actions.rtl)
        if (actions.add) {
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.add."))
            composeRule.onNodeWithTag("folder.add.").performClick()
            settleSheet()
            if (actions.scrollToLastFilter) {
                composeRule.onNodeWithTag("folder.addField.PINNED").performScrollTo()
                settleSheet()
                composeRule.onNodeWithTag("folder.addField.PINNED").assertExists()
            }
        }
        if (actions.options) composeRule.onNodeWithTag("folder.options.").performClick()
        if (actions.replace) {
            composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG).performScrollToNode(hasTestTag("folder.presets"))
            composeRule.onNodeWithTag("folder.presets").performClick()
            composeRule.onNodeWithText(mentionLabel).performClick()
            composeRule.mainClock.advanceTimeBy(PRESET_MENU_SETTLE_MILLIS)
            composeRule.onNodeWithTag("folder.confirmPreset").assertExists()
        }
        if (actions.dialog) composeRule.onNodeWithTag("folder.condition.1").performClick()
    }

    private fun settleSheet() {
        composeRule.mainClock.advanceTimeBy(SHEET_SETTLE_MILLIS)
        composeRule.waitForIdle()
    }

    /** Supplies deterministic preview counts without accessing an account. */
    private fun formState(
        manual: Boolean,
        empty: Boolean,
        single: Boolean,
        pending: Boolean,
    ): ChatFolderEditFormState =
        ChatFolderEditFormState(
            isNew = true,
            name =
                TextFieldState(
                    when {
                        manual -> "Personal"
                        pending -> "Outbox"
                        else -> "Work"
                    },
                ),
            description = TextFieldState(),
            keyword = TextFieldState(),
            unreadOnly = false,
            includeMuted = false,
            groupsOnly = false,
            archivedOnly = false,
            manualChatCount = 0,
            peopleCount = 0,
            previewCount =
                if (empty || manual) {
                    0
                } else if (single) {
                    1
                } else {
                    8
                },
            advancedRules = !manual,
            canSave = true,
        )

    /** Reveals saved switches and scrolls the target into view for capture. */
    private fun expandSimple(rtl: Boolean) {
        composeRule.onNodeWithTag("folder.legacy").performClick()
        val content = composeRule.onNodeWithTag(CHAT_FOLDER_EDIT_CONTENT_TAG)
        content.performScrollToNode(hasTestTag("folder.keyword"))
        if (rtl) content.performScrollToNode(hasTestTag("folder.includeAll"))
    }
}

private const val PRESET_MENU_SETTLE_MILLIS = 300L

private data class CaptureActions(
    val simple: Boolean,
    val rtl: Boolean,
    val add: Boolean,
    val scrollToLastFilter: Boolean,
    val options: Boolean,
    val replace: Boolean,
    val dialog: Boolean,
)

private const val SHEET_SETTLE_MILLIS = 1000L
