package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.SCOPED_SETTINGS
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Header shortcuts reuse the chat details owners' commands; timer editing stays in Chat Info. */
class ConversationHeaderShortcutCoverageTest {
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

    /** The header shows the shortcuts this chat resolves to, so a chat or account choice reaches its header. */
    @Test
    fun headerReadsTheChatsResolvedShortcuts() {
        val read = "appState.headerShortcutsForChat(controller.group.groupIdHex, controller.boundAccountRef).value"
        assertContains(conversation, "val headerShortcuts = $read")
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

    /** Members and Add members open through the empty-group prompt's auto-open routes. */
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

    /** Read aloud in the header reads and writes the same chat value as the registered Chat settings row. */
    @Test
    fun headerAndChatSettingsShareTheReadAloudValue() {
        assertContains(conversation, "toggleHeaderReadAloud(appState, controller, on)")
        assertContains(accountActions, "appState.ttsCanOfferPlayback")
        assertContains(accountActions, "appState.ttsAutoReadInGroup(")
        assertContains(accountActions, "appState.toggleTtsAutoReadInChat(")
        assertTrue(TTS_AUTO_READ in SCOPED_SETTINGS)
    }

    /** Mute and Read aloud wait for the chat's account to become active and recheck at tap time. */
    @Test
    fun headerAccountActionsWaitForTheChatsAccount() {
        val ownerCheck = "controller.isCurrentGroupMutationOwner(appState, appState.runtimeGeneration)"
        assertContains(accountActions, "val headerSettingsOwner = $ownerCheck")
        assertContains(accountActions, "if (headerSettingsOwner && HeaderShortcut.ReadAloud in headerShortcuts")
        assertContains(accountActions, "if (headerSettingsOwner && HeaderShortcut.MuteUnmute in headerShortcuts)")
        val toggle = accountActions.substringAfter("fun toggleHeaderReadAloud(").substringBefore("\n}")
        assertContains(toggle, "if (!$ownerCheck) return")
    }

    /** Agent stays an opt-in header shortcut rather than an always-on top-bar button. */
    @Test
    fun agentShortcutLivesInHeaderShortcutsNotStandaloneTopBarButton() {
        assertContains(topBarSlot, "agentShortcut = input.agentActivity.headerShortcut")
        assertNotContains(topBarSlot, ".ActivityButton(")
    }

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

    private companion object {
        const val UI = "src/main/java/dev/ipf/whitenoise/android/ui"
    }
}
