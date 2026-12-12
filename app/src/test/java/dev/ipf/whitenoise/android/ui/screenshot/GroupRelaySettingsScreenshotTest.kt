package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.RelayProbeFfi
import dev.ipf.marmotkit.RelayProbeStatusFfi
import dev.ipf.whitenoise.android.ui.group.GROUP_RELAYS_ADD_FIELD_TAG
import dev.ipf.whitenoise.android.ui.group.GROUP_RELAYS_ADD_TAG
import dev.ipf.whitenoise.android.ui.group.GROUP_RELAYS_EDIT_TAG
import dev.ipf.whitenoise.android.ui.group.GROUP_RELAYS_REMOVE_TAG_PREFIX
import dev.ipf.whitenoise.android.ui.group.GROUP_RELAYS_SAVE_TAG
import dev.ipf.whitenoise.android.ui.group.GroupRelayEditorHooks
import dev.ipf.whitenoise.android.ui.group.GroupRelaySettingsScreen
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Group relays: configured rows with a wrapped long URL, the configuration-only note and the route-control callout,
 * plus the admin editor's view, draft and save-review states.
 */
@Config(qualifiers = "en-w360dp-h900dp-mdpi")
class GroupRelaySettingsScreenshotTest : ShotsComposeTest() {
    @Test fun memberLight() = capture("group_relays_member_light.png", dark = false)

    /** Admin view in the dark theme, explaining that a change moves every member. */
    @Test fun adminDark() = capture("group_relays_admin_dark.png", dark = true, isAdmin = true)

    /** An admin with the editor sees the Edit relays control below the list. */
    @Test fun adminEditorDark() =
        capture("group_relays_admin_editor_dark.png", dark = true, isAdmin = true, editable = true)

    /** The draft: one relay added, one removed, with Cancel and Save. */
    @Test fun adminDraftLight() =
        capture("group_relays_admin_draft_light.png", dark = false, isAdmin = true, draft = true)

    /** The draft at 200% text in right-to-left: remove actions and the add field stay reachable. */
    @Test fun adminDraftRtlLargeFont() =
        capture(
            "group_relays_admin_draft_rtl_large.png",
            dark = false,
            isAdmin = true,
            draft = true,
            largeRtl = true,
        )

    /** The save review lists the change and warns that the added relay limits posting. */
    @Test fun saveReviewDark() {
        render(dark = true, isAdmin = true, editor = editor())
        editDraft()
        composeRule.onNodeWithTag(GROUP_RELAYS_SAVE_TAG).performClick()
        composeRule.waitForIdle()
        captureScreenRoboImage("src/test/snapshots/group_relays_save_review_dark.png")
    }

    @Test fun emptyLight() = capture("group_relays_empty_light.png", dark = false, relays = emptyList())

    /** Right-to-left at 200% text: long URLs wrap and copy actions stay reachable. */
    @Test fun memberRtlLargeFont() = capture("group_relays_member_rtl_large.png", dark = false, largeRtl = true)

    @Suppress("LongParameterList")
    private fun capture(
        name: String,
        dark: Boolean,
        isAdmin: Boolean = false,
        largeRtl: Boolean = false,
        relays: List<String> = RELAYS,
        editable: Boolean = false,
        draft: Boolean = false,
    ) {
        render(dark, isAdmin, largeRtl, relays, if (editable || draft) editor() else null)
        if (draft) editDraft()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name")
    }

    private fun render(
        dark: Boolean,
        isAdmin: Boolean,
        largeRtl: Boolean = false,
        relays: List<String> = RELAYS,
        editor: GroupRelayEditorHooks? = null,
    ) {
        composeRule.setContent {
            ShotsScaledTheme(
                darkTheme = dark,
                fontScale = if (largeRtl) 2f else 1f,
                layoutDirection = if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                GroupRelaySettingsScreen(relays = relays, isDm = false, isAdmin = isAdmin, onBack = {}, editor = editor)
            }
        }
    }

    /** Opens the editor, adds [ADDED] and removes the first relay. */
    private fun editDraft() {
        // The edit bar sits below the list, outside its scroll.
        composeRule.onNodeWithTag(GROUP_RELAYS_EDIT_TAG).performClick()
        reveal(GROUP_RELAYS_ADD_FIELD_TAG).performTextInput(ADDED)
        reveal(GROUP_RELAYS_ADD_TAG).performClick()
        reveal("$GROUP_RELAYS_REMOVE_TAG_PREFIX${RELAYS.first()}").performClick()
        // Captures start from the top of the list, whatever the last interaction scrolled to.
        composeRule.onNodeWithTag(SETTINGS_LIST_TAG).performScrollToIndex(0)
    }

    /** The list control tagged [tag], scrolled into view first, since 200% text pushes controls off screen. */
    private fun reveal(tag: String): SemanticsNodeInteraction {
        composeRule.onNodeWithTag(SETTINGS_LIST_TAG).performScrollToNode(hasTestTag(tag))
        return composeRule.onNodeWithTag(tag)
    }

    /** An editor whose probe reports every candidate as answering but limiting posts. */
    private fun editor() =
        GroupRelayEditorHooks(
            enabled = true,
            saving = false,
            probe = { candidates ->
                candidates.map { RelayProbeFfi(it, RelayProbeStatusFfi.RESTRICTED, null, false, false, true) }
            },
            onSave = { _, _ -> },
        )

    private companion object {
        val RELAYS =
            listOf(
                "wss://relay.us.whitenoise.chat",
                "wss://a-very-long-relay-hostname-that-keeps-going.example-relay-operator.example.com" +
                    "/nostr/v1/group-route?region=eu-central",
                "wss://relay.eu.whitenoise.chat",
            )
        const val ADDED = "wss://relay.example-operator.net"

        // SettingsList's default listTag.
        const val SETTINGS_LIST_TAG = "settings.list"
    }
}
