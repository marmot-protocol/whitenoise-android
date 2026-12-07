package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.group.isCurrentGroupMutationOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The header's Read aloud toggle writes through the active account only once the chat's account owns mutations. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationHeaderShortcutCoverageTest {
    @Test
    fun headerReadAloudToggleWaitsForTheChatsAccount() {
        val group = conversationTimelineTestGroup()
        val state =
            conversationTimelineTestAppState(
                ScriptedConversationLiveSubscriptions(emptyList(), group).subscriptions,
            )
        val before = state.isConversationAutoRead(group.groupIdHex)
        val foreign =
            ConversationController(
                state,
                group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                accountRefOverride = "notification-account",
            )
        try {
            assertFalse(foreign.isCurrentGroupMutationOwner(state, state.runtimeGeneration))
            toggleHeaderReadAloud(state, foreign, on = before)
            assertEquals(
                "a notification-routed chat must not write before its account lands",
                before,
                state.isConversationAutoRead(group.groupIdHex),
            )
        } finally {
            foreign.onCleared()
        }
        val owner = ConversationController(state, group, initialMemberSnapshot = conversationTimelineMemberSnapshot())
        try {
            assertTrue(owner.isCurrentGroupMutationOwner(state, state.runtimeGeneration))
            toggleHeaderReadAloud(state, owner, on = before)
            assertEquals(!before, state.isConversationAutoRead(group.groupIdHex))
        } finally {
            owner.onCleared()
        }
    }

    /** Header and details mount the same mute control and duration host; only Chat Info hosts the timer editor. */
    @Test
    fun headerAndDetailsShareMuteOwnerAndTimerLivesInChatInfo() {
        assertContains(conversation, "rememberConversationHeaderAccountActions(appState, controller, headerShortcuts)")
        for (source in listOf(accountActions, details)) {
            assertContains(source, "rememberConversationMuteControl(appState, controller)")
            assertContains(source, "MuteDurationHost(")
        }
        assertContains(detailsScreen, "muteControl = muteControl")
        assertContains(detailsScreen, "GroupDetailsSheets(sheetInputs, sheetActions)")
        assertContains(detailsSheets, "val muteControl = inputs.muteControl")
        assertContains(detailsSheets, "MuteDurationHost(muteControl)")
        assertContains(overview, "onClick = muteControl::toggle")
        assertContains(details, "DisappearingTimerEditor(")
        assertContains(details, "disappearingTimerEditable(")
        assertContains(details, "controller.updateMessageRetention(")
        assertNotContains(conversation, "DisappearingTimerEditor(")
        assertNotContains(conversation, "disappearingTimerEditable(")
        assertNotContains(conversation, "updateMessageRetention(")
        assertNotContains(conversation, "onTimer =")
        assertNotContains(conversation, "onTimerClick =")
        assertNotContains(topBar, "onTimerClick")
        assertNotContains(headerShortcuts, "onTimer")
        assertNotContains(headerShortcuts, "DisappearingTimer")
    }

    /** The header search button and the details search row open search through one handler. */
    @Test
    fun headerAndDetailsShareTheSearchHandler() {
        assertContains(conversation, "onOpenSearch = openConversationSearch")
        assertContains(conversation, "openSearch = openConversationSearch")
        assertContains(conversation, "onSearch = headerInputs.openSearch")
    }

    /**
     * Members and Add members open the details pages through the auto-open routes the empty-group prompt already uses.
     */
    @Test
    fun groupShortcutsReuseTheDetailsRoutes() {
        assertContains(conversation, "autoOpenMembers = openMembersOnDetails")
        assertContains(conversation, "autoOpenAddMember = openAddMemberOnDetails")
        val addMembers = topBarSlot.substringAfter("onAddMembers =").substringBefore("playbackTransport =")
        assertContains(addMembers, "headerInputs.openAddMemberOnDetails = true")
        assertContains(conversation, "openAddMemberOnDetailsState = openAddMemberOnDetailsState")
        assertContains(conversation, "openMembersOnDetailsState = openMembersOnDetailsState")
        assertContains(conversation, "openDetails = openDetailsFromHeader")
        assertContains(addMembers, "headerInputs.openDetails()")
        assertContains(details, "LaunchedEffect(autoOpenMembers)")
    }

    /** Read aloud in the header and in details read and write the same per-chat override. */
    @Test
    fun headerAndDetailsShareTheReadAloudOverride() {
        assertContains(conversation, "toggleHeaderReadAloud(appState, controller, on)")
        for (source in listOf(accountActions, details)) {
            assertContains(source, "appState.ttsCanOfferPlayback")
            assertContains(source, "appState.setConversationAutoReadOverride(")
        }
        assertContains(accountActions, "resolveConversationAutoRead(")
    }

    /**
     * Mute and Read aloud write through the active account, so a notification-routed open must not offer them
     * before the switch to the chat's account lands, and the read-aloud write rechecks at tap time.
     */
    @Test
    fun headerAccountActionsWaitForTheChatsAccount() {
        val ownerCheck = "controller.isCurrentGroupMutationOwner(appState, appState.runtimeGeneration)"
        assertContains(accountActions, "val headerSettingsOwner = $ownerCheck")
        assertContains(accountActions, "if (headerSettingsOwner && HeaderShortcut.ReadAloud in headerShortcuts")
        assertContains(accountActions, "if (headerSettingsOwner && HeaderShortcut.MuteUnmute in headerShortcuts)")
        val toggle = accountActions.substringAfter("fun toggleHeaderReadAloud(").substringBefore("\n}")
        assertContains(toggle, "if (!$ownerCheck) return")
    }

    // The screen builds the header's inputs; its top bar slot renders the header from them.
    private val topBarSlot = appModuleSource("$UI/conversation/ConversationTopBarSlot.kt")

    private val conversation = appModuleSource("$UI/conversation/ConversationScreen.kt") + topBarSlot

    private val topBar = appModuleSource("$UI/conversation/ConversationTopBar.kt")

    private val headerShortcuts = appModuleSource("$UI/conversation/ConversationHeaderShortcuts.kt")

    private val accountActions = appModuleSource("$UI/conversation/ConversationHeaderAccountActions.kt")

    // The details screen composes its child routes and dialogs, including the mute duration host, from its sheets.
    private val detailsScreen = appModuleFile("$UI/group/GroupDetailsScreen.kt").motionOwnerSource()

    private val detailsSheets = appModuleSource("$UI/group/GroupDetailsSheets.kt")

    private val details = detailsScreen + detailsSheets

    private val overview = appModuleSource("$UI/group/ChatInfoOverview.kt")

    /** Fails with the missing fragment so a moved owner is easy to find. */
    private fun assertContains(
        source: String,
        expected: String,
    ) = assertTrue("Missing `$expected`", source.contains(expected))

    /** Fails when a removed header timer hook reappears in the conversation screen. */
    private fun assertNotContains(
        source: String,
        forbidden: String,
    ) = assertFalse("Unexpected `$forbidden`", source.contains(forbidden))
}
