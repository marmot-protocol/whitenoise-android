package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h1200dp-mdpi")
class GroupMediaServersScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()

    /** Members see configured servers, tap-to-load disclosure, admin callout, and no edit action. */
    @Test
    fun memberSeesReadOnlyListTapToLoadNoteAndAdminCallout() {
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom(PRIMARY), blossom(SECONDARY)),
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = false,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        composeRule.onNodeWithText(formatLtrUrl(PRIMARY)).assertIsDisplayed()
        composeRule.onNodeWithText(formatLtrUrl(SECONDARY)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.group_media_servers_tap_to_load)).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_MEMBER_TAG).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).assertDoesNotExist()
    }

    /** Unready roster shows the loading indicator and hides fabricated seed URLs and edit controls. */
    @Test
    fun loadingStateHidesSeedUrlsAndEditControls() {
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom("https://blossom.primal.net")),
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.LOADING,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_LOADING_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(formatLtrUrl("https://blossom.primal.net")).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).assertDoesNotExist()
    }

    /** Failed and inconsistent roster states show the shared roster error + Retry and keep drafts across retry. */
    @Test
    fun failedAndInconsistentRosterShowsSharedRetryAndPreservesDraftAcrossRetry() {
        val rosterState = mutableStateOf(GroupRosterLoadState.FAILED)
        var retryCalls = 0
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom(PRIMARY)),
                mediaEnabled = true,
                rosterState = rosterState.value,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onRetryRoster = {
                    retryCalls++
                    rosterState.value = GroupRosterLoadState.LOADING
                },
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        // FAILED in read mode shows shared error + Retry instead of the loading indicator.
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_LOADING_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.couldnt_load_conversation)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.retry)).performClick()
        assertEquals(1, retryCalls)
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_LOADING_TAG).assertIsDisplayed()

        // INCONSISTENT also shows shared error + Retry, then recovers to READY.
        rosterState.value = GroupRosterLoadState.INCONSISTENT
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_LOADING_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.retry)).performClick()
        assertEquals(2, retryCalls)

        // Transition to READY and start editing a draft.
        rosterState.value = GroupRosterLoadState.READY
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("draft.example")
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("pending.example")

        // Entering INCONSISTENT while editing keeps the draft, disables controls, and offers Retry.
        rosterState.value = GroupRosterLoadState.INCONSISTENT
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertIsNotEnabled()
        composeRule.onNodeWithText(app.getString(R.string.retry)).performClick()
        assertEquals(3, retryCalls)
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertIsDisplayed()

        // Recovering back to READY keeps the draft intact and re-enables Save.
        rosterState.value = GroupRosterLoadState.READY
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ROSTER_ERROR_TAG).assertDoesNotExist()
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertIsEnabled()
    }

    /** Text-only groups omit the tap-to-load note and edit controls. */
    @Test
    fun textOnlyGroupOmitsTapToLoadNoteAndEditControls() {
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = emptyList(),
                mediaEnabled = false,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = false,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_TEXT_ONLY_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.group_media_servers_intro)).assertDoesNotExist()
        composeRule.onNodeWithText(app.getString(R.string.group_media_servers_tap_to_load)).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_MEMBER_TAG).assertDoesNotExist()
    }

    /** Media-enabled group with zero endpoints renders an explicit empty-state row instead of a blank card. */
    @Test
    fun mediaEnabledGroupWithZeroEndpointsShowsEmptyRow() {
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = emptyList(),
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = false,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EMPTY_TAG).assertIsDisplayed()
    }

    /** Validates inline https errors, dedicated live-region placement, and last/custom server guards. */
    @Test
    fun adminEditValidatesInlineErrorsAndGuardsLastAndCustomServers() {
        val committed = listOf(blossom(PRIMARY))
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = committed,
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        // Read mode must not mount an invisible announcement node.
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).performClick()

        // List container must NOT have liveRegion; dedicated persistent outer region owns it with no child yet.
        composeRule
            .onNodeWithTag(GROUP_MEDIA_SERVERS_LIST_TAG)
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.LiveRegion))
        composeRule
            .onNodeWithTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_ITEM_TAG).assertDoesNotExist()

        // Only 1 server total: remove is disabled and last-server note is shown.
        composeRule.onNodeWithTag("$GROUP_MEDIA_SERVERS_REMOVE_TAG_PREFIX$PRIMARY").assertIsNotEnabled()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_LAST_NOTE_TAG).assertIsDisplayed()

        // Invalid http:// sets error semantics and does not add.
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("http://bad.example")
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).performClick()
        val httpsError = app.getString(R.string.group_media_servers_error_https)
        composeRule
            .onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, httpsError))
        composeRule.onNodeWithTag("${GROUP_MEDIA_SERVERS_ROW_TAG_PREFIX}http://bad.example").assertDoesNotExist()
    }

    /** Exercises add, remove, TalkBack announcements, confirmation diff, and locatorKind preservation. */
    @Test
    fun adminEditAddsRemovesAnnouncesConfirmsAndPreservesLocatorKinds() {
        var savedEndpoints: List<AppBlobEndpointFfi>? = null
        val custom = AppBlobEndpointFfi("custom-blob-v1", "https://custom.example")
        val committed = listOf(blossom(PRIMARY), custom)
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = committed,
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { endpoints, onSuccess ->
                    savedEndpoints = endpoints
                    onSuccess()
                },
                onBack = {},
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).performClick()

        // Valid bare host adds server, updates child inside persistent live region, and enables remove.
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("media.example")
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).performClick()
        composeRule.onNodeWithText(formatLtrUrl("https://media.example")).assertIsDisplayed()
        assertAnnouncementChild(
            app.getString(R.string.group_media_servers_announced_added, formatLtrUrl("https://media.example")),
        )
        composeRule
            .onNodeWithContentDescription(app.getString(R.string.group_media_servers_remove, 1))
            .assertIsEnabled()
            .performClick()
        assertAnnouncementChild(
            app.getString(R.string.group_media_servers_announced_removed, formatLtrUrl(PRIMARY)),
        )

        // Save opens confirm dialog showing Added + Removed with LTR-isolated URLs.
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertIsEnabled().performClick()
        composeRule.onNodeWithText(app.getString(R.string.group_media_servers_confirm_title)).assertIsDisplayed()
        composeRule
            .onNodeWithText(
                app.getString(R.string.group_media_servers_confirm_added, formatLtrUrl("https://media.example")),
                substring = true,
            ).assertIsDisplayed()
        composeRule
            .onNodeWithText(
                app.getString(R.string.group_media_servers_confirm_removed, formatLtrUrl(PRIMARY)),
                substring = true,
            ).assertIsDisplayed()

        // Confirm submits exact AppBlobEndpointFfi list preserving custom locatorKind and clears announcement.
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_CONFIRM_SAVE_TAG).performClick()
        assertEquals(listOf(custom, blossom("https://media.example")), savedEndpoints)
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG).assertDoesNotExist()
    }

    /** System Back while saving stays in edit mode and does not pop the screen via an outer BackHandler. */
    @Test
    fun systemBackWhileSavingDoesNotPopScreenOrDropDraft() {
        var outerBackCalls = 0
        var dispatcher: OnBackPressedDispatcher? = null
        val saving = mutableStateOf(true)
        val editorState =
            GroupMediaServerEditorState(
                initialEditing = true,
                initialDraft =
                    GroupMediaServerDraft.fromEndpoints(
                        listOf(blossom(PRIMARY), blossom("https://draft.example")),
                    ),
            )
        composeRule.setUiOtherContent {
            dispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            BackHandler { outerBackCalls++ }
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom(PRIMARY)),
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = saving.value,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = { outerBackCalls++ },
                editorState = editorState,
            )
        }
        composeRule.runOnIdle { checkNotNull(dispatcher).onBackPressed() }
        assertEquals(0, outerBackCalls)
        assertTrue("draft must stay active while saving", editorState.isEditing)
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertIsDisplayed()

        // Once saving completes/fails, system Back exits edit mode without popping the screen.
        saving.value = false
        composeRule.waitForIdle()
        composeRule.runOnIdle { checkNotNull(dispatcher).onBackPressed() }
        assertEquals(0, outerBackCalls)
        assertFalse(editorState.isEditing)
    }

    /** Unhydrated !rosterReady state retains a restored edit draft without flashing text-only UI. */
    @Test
    fun unhydratedRestoreRetainsDraftAndAvoidsTextOnlyFlashUntilRosterReady() {
        val rosterState = mutableStateOf(GroupRosterLoadState.LOADING)
        val hasEditRights = mutableStateOf(false)
        val mediaEnabled = mutableStateOf(false)
        val editorState =
            GroupMediaServerEditorState(
                initialEditing = true,
                initialDraft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://restored.example"))),
            )
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom(PRIMARY)),
                mediaEnabled = mediaEnabled.value,
                rosterState = rosterState.value,
                hasEditRights = hasEditRights.value,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
                editorState = editorState,
            )
        }
        composeRule.waitForIdle()
        assertTrue("unhydrated state must keep restored draft", editorState.isEditing)
        composeRule.onNodeWithText(formatLtrUrl("https://restored.example")).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_TEXT_ONLY_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertIsNotEnabled()

        // Once hydrated with actual loss of rights, the draft drops cleanly.
        rosterState.value = GroupRosterLoadState.READY
        composeRule.waitForIdle()
        assertFalse(editorState.isEditing)
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_TEXT_ONLY_TAG).assertIsDisplayed()
    }

    /** Shows the order-updated summary in the confirmation dialog when only server order changes. */
    @Test
    fun confirmDialogShowsOrderChangedSummaryWhenOnlyOrderChanges() {
        val committed = listOf(blossom(PRIMARY), blossom(SECONDARY))
        val reorderedState =
            GroupMediaServerEditorState(
                initialEditing = true,
                initialDraft = GroupMediaServerDraft.fromEndpoints(committed.reversed()),
                initialConfirmOpen = true,
            )
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = committed,
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
                editorState = reorderedState,
            )
        }
        composeRule
            .onNodeWithText(app.getString(R.string.group_media_servers_confirm_reordered), substring = true)
            .assertIsDisplayed()
    }

    /** Use default servers restores deployment defaults, hides itself, and Cancel reverts the draft. */
    @Test
    fun useDefaultServersAndCancelRestoreCommittedList() {
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom("https://custom-only.example")),
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_USE_DEFAULTS_TAG).performScrollTo().performClick()
        composeRule.onNodeWithText(formatLtrUrl(DEFAULTS[0])).assertIsDisplayed()
        composeRule.onNodeWithText(formatLtrUrl(DEFAULTS[1])).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_USE_DEFAULTS_TAG).assertDoesNotExist()

        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_CANCEL_TAG).performClick()
        composeRule.onNodeWithText(formatLtrUrl("https://custom-only.example")).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).assertIsDisplayed()
    }

    /** Temporary blocks keep the draft while disabling controls; losing rights drops the draft. */
    @Test
    fun temporaryBlockRetainsDraftAndDisablesControlsWhileRightsLossDropsDraft() {
        val hasEditRights = mutableStateOf(true)
        val mutationsBlocked = mutableStateOf(false)
        val rosterState = mutableStateOf(GroupRosterLoadState.READY)
        composeRule.setUiOtherContent {
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom(PRIMARY)),
                mediaEnabled = true,
                rosterState = rosterState.value,
                hasEditRights = hasEditRights.value,
                mutationsBlocked = mutationsBlocked.value,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("draft.example")
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("pending.example")

        // Temporary mutation block keeps the draft and pending input, disabling controls.
        mutationsBlocked.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertIsNotEnabled()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).assertIsNotEnabled()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).assertIsNotEnabled()

        // Temporary roster reload also keeps the draft.
        rosterState.value = GroupRosterLoadState.LOADING
        composeRule.waitForIdle()
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertIsDisplayed()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_LOADING_TAG).assertDoesNotExist()

        // Clearing temporary blocks re-enables editing with the draft still intact.
        rosterState.value = GroupRosterLoadState.READY
        mutationsBlocked.value = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertIsEnabled()

        // Actual rights loss (demotion) drops the draft and falls back to read-only.
        hasEditRights.value = false
        composeRule.waitForIdle()
        composeRule.onNodeWithText(formatLtrUrl("https://draft.example")).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_SAVE_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_MEMBER_TAG).performScrollTo().assertIsDisplayed()
    }

    /** Saved-state restoration preserves editing mode, draft locatorKinds, pending URL, and error. */
    @Test
    fun stateRestorationPreservesEditingDraftLocatorKindsPendingInputAndInlineError() {
        val restorationTester = StateRestorationTester(composeRule)
        val custom = AppBlobEndpointFfi("custom-v1", "https://custom.example")
        var restoredState: GroupMediaServerEditorState? = null
        restorationTester.setContent {
            val state =
                rememberGroupMediaServerEditorState(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    committed = listOf(blossom(PRIMARY), custom),
                )
            restoredState = state
            GroupMediaServersScreen(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                endpoints = listOf(blossom(PRIMARY), custom),
                mediaEnabled = true,
                rosterState = GroupRosterLoadState.READY,
                hasEditRights = true,
                mutationsBlocked = false,
                saving = false,
                defaultServers = DEFAULTS,
                onSave = { _, _ -> },
                onBack = {},
                editorState = state,
            )
        }
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_EDIT_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("added.example")
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).performClick()
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG).performTextInput("http://bad.example")
        composeRule.onNodeWithTag(GROUP_MEDIA_SERVERS_ADD_TAG).performClick()

        restorationTester.emulateSavedInstanceStateRestore()

        val state = requireNotNull(restoredState)
        assertTrue(state.isEditing)
        assertEquals(
            listOf(
                GroupMediaServerEntry(BLOSSOM_LOCATOR_KIND_V1, PRIMARY),
                GroupMediaServerEntry("custom-v1", "https://custom.example"),
                GroupMediaServerEntry(BLOSSOM_LOCATOR_KIND_V1, "https://added.example"),
            ),
            state.draft.entries,
        )
        assertEquals("http://bad.example", state.pendingUrlState.text.toString())
        assertEquals(MediaServerAddError.NonHttps, state.inlineError)
        assertFalse(state.confirmOpen)
        composeRule.onNodeWithText(formatLtrUrl("https://added.example")).assertIsDisplayed()
        val httpsError = app.getString(R.string.group_media_servers_error_https)
        composeRule
            .onNodeWithTag(GROUP_MEDIA_SERVERS_INPUT_TAG)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, httpsError))
    }

    /** Asserts the persistent live-region container holds an announcement child with [expected] text. */
    private fun assertAnnouncementChild(expected: String) {
        composeRule
            .onNodeWithTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        composeRule
            .onNode(
                hasTestTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_ITEM_TAG) and
                    hasParent(hasTestTag(GROUP_MEDIA_SERVERS_ANNOUNCEMENT_TAG)),
            ).assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(expected)))
    }

    /** Creates a `blossom-v1` FFI endpoint fixture. */
    private fun blossom(url: String) = AppBlobEndpointFfi(BLOSSOM_LOCATOR_KIND_V1, url)

    private companion object {
        const val ACCOUNT = "personal"
        const val GROUP = "ab"
        const val PRIMARY = "https://blossom.divine.video"
        const val SECONDARY = "https://blossom.ditto.pub"
        val DEFAULTS = listOf(PRIMARY, SECONDARY)
    }
}
