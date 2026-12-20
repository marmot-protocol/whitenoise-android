package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.requiredSection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for #5694: guards closed-search early returns, open-search member-snapshot deferral,
 * O(T) picker filtering and stable data sources, keystroke-preserving recipient search, warm Friends on
 * Marmot seeding, concurrent cached member CSV export, and deferred profile/group sub-page projections.
 */
class PickersGroupsSearchPerfCoverageTest {
    /** (a) Closed in-chat search must return immediately before folder context, projections, or profile reads. */
    @Test fun closedConversationSearchEarlyReturnsWithoutProjections() {
        val source = mainSource("ui/conversation/ConversationSearchFilters.kt")
        val body = source.functionBody("rememberConversationSearchControls")
        val earlyReturnIndex = body.indexOf("if (!state.isOpen) return")
        val foldersIndex = body.indexOf("rememberSearchFolderContext")
        val optionsIndex = body.indexOf("rememberGlobalSearchFilterOptions")
        assertTrue("rememberConversationSearchControls must early-return when !state.isOpen", earlyReturnIndex >= 0)
        assertTrue("early return must precede rememberSearchFolderContext", earlyReturnIndex < foldersIndex)
        assertTrue("early return must precede rememberGlobalSearchFilterOptions", earlyReturnIndex < optionsIndex)
        val listsBody = source.functionBody("rememberConversationSearchLists")
        assertTrue("source list must be remembered", "remember(activeItems, archivedItems, chat)" in listsBody)
        assertTrue("choices must be remembered", "remember(source, state.chatTypeFilters, folderIds)" in listsBody)
        assertTrue(
            "scoped must be remembered",
            "remember(source, state.chatTypeFilters, state.chatFilters, folderIds)" in listsBody,
        )
    }

    /** (b) Open search defers member snapshots and filter projections until Chat/Sender needs them. */
    @Test fun openSearchDefersMemberSnapshotsAndMemoizesPerKeystrokeMaps() {
        val optionsSource = mainSource("ui/chats/GlobalSearchOptions.kt")
        val needsBody =
            optionsSource.requiredSection(
                "fun GlobalSearchState.needsChatOrSenderOptions()",
                "private class GlobalSearchOptionsRequest",
            )
        assertTrue("needsChatOrSenderOptions must require isOpen", "isOpen" in needsBody)
        assertTrue("needsChatOrSenderOptions must check Chat category", "GlobalSearchFilterCategory.Chat" in needsBody)
        assertTrue(
            "needsChatOrSenderOptions must check Sender category",
            "GlobalSearchFilterCategory.Sender" in needsBody,
        )
        assertTrue("needsChatOrSenderOptions must check chatFilters", "chatFilters.isNotEmpty()" in needsBody)
        assertTrue("needsChatOrSenderOptions must check senderFilters", "senderFilters.isNotEmpty()" in needsBody)

        val projectedBody = optionsSource.functionBody("rememberProjectedGlobalSearchFilterOptions")
        assertTrue("chatIds must be remembered on scope.chatChoices", "remember(scope.chatChoices)" in projectedBody)
        assertTrue(
            "senderChatIds/rosters must be remembered on scope.senderChats",
            "remember(scope.senderChats)" in projectedBody,
        )

        val effectsBody = optionsSource.functionBody("GlobalSearchOptionEffects")
        assertTrue("snapshot effect must gate on needsChatOrSenderOptions", "needsChatOrSenderOptions()" in effectsBody)
        assertTrue(
            "reconcileLabels must skip map allocation when filters are empty",
            "current.chatFilters.isEmpty() && current.senderFilters.isEmpty()" in effectsBody,
        )

        val convSource = mainSource("ui/conversation/ConversationSearchFilters.kt")
        val convBody = convSource.functionBody("rememberConversationSearchControls")
        assertTrue(
            "conversation search must gate snapshots via needsChatOrSenderOptions",
            "needsChatOrSenderOptions()" in convBody,
        )
    }

    /** (c) Share and Forward pickers filter via HashSet in O(T), memoize smart filters, and stabilize sources. */
    @Test fun shareAndForwardPickersUseLinearFiltersStableSourceAndDeferredAliases() {
        val filterStateSource = mainSource("ui/share/DestinationFolderFilterState.kt")
        val allowedBody = filterStateSource.functionBody("allowedIds")
        assertTrue("allowedIds must precompute HashSet", "HashSet" in allowedBody)

        val filtersSource = mainSource("ui/share/DestinationFolderFilters.kt")
        val completeBody = filtersSource.functionBody("destinationFolderInputsComplete")
        assertTrue("SmartFolderCodec.decode must be remembered on payload", "remember(payload)" in completeBody)
        assertTrue(
            "completeness evaluation must be remembered",
            "evaluateDestinationFolderInputsComplete(" in completeBody,
        )

        val dataSource = mainSource("ui/share/ShareChatPickerDataSource.kt")
        val dataSourceBody = dataSource.functionBody("rememberShareChatPickerDataSource")
        assertTrue("retry callbacks must be remembered", "remember(appState, retryRevision)" in dataSourceBody)
        assertTrue("merged active targets must be remembered", "rememberActiveMergedTargets(" in dataSourceBody)
        assertTrue(
            "merged destination targets must be remembered",
            "rememberDestinationMergedTargets(" in dataSourceBody,
        )

        val shareScreen = mainSource("ui/share/ShareChatPickerFullScreen.kt")
        val shareScaffoldBody = shareScreen.functionBody("ShareChatPickerScaffold")
        assertTrue(
            "ShareChatPickerScaffold must only read selected when reviewingSelected",
            "if (filter.reviewingSelected) pickerState.selected else emptyList()" in shareScaffoldBody,
        )
        assertTrue(
            "ShareChatPickerScaffold must use filter.filterTargets",
            "filter.filterTargets(" in shareScaffoldBody,
        )
        val sharePresentationsBody = shareScreen.functionBody("rememberShareChatPickerPresentations")
        assertTrue(
            "ShareChatPicker must defer identity aliases until query is non-blank",
            "includeIdentity = pickerState.query.isNotBlank()" in sharePresentationsBody,
        )

        val forwardScreen = mainSource("ui/conversation/messages/ForwardMessagePicker.kt")
        val forwardBody = forwardScreen.functionBody("ForwardMessagePickerContent")
        assertTrue(
            "ForwardMessagePicker must only key filteredTargets on selected when reviewingSelected",
            "if (filter.reviewingSelected) selected else emptyList()" in forwardBody,
        )
        assertTrue("ForwardMessagePicker must use filter.filterTargets", "filter.filterTargets(" in forwardBody)
        assertTrue("ForwardMessagePicker must remember visibleIds", "remember(filteredTargets)" in forwardBody)
    }

    /** (d) Recipient search preserves state across keystrokes, sorts off-main, and seeds warm ready counts. */
    @Test fun recipientSearchAndNewChatPickersPreserveStateAndAvoidMainWork() {
        val searchSource = mainSource("ui/chats/newchat/RecipientUserSearch.kt")
        val searchStateBody = searchSource.functionBody("rememberRecipientUserSearchState")
        assertFalse("produceState must not be keyed inside key(requestKey)", "key(requestKey)" in searchStateBody)
        assertTrue(
            "key(...) must scope only to account and runtime",
            "key(activeAccountRef, activeAccountIdHex, appState.runtimeGeneration)" in searchStateBody,
        )
        assertTrue("produceState must remain keyed on requestKey", "key1 = requestKey" in searchStateBody)
        assertTrue(
            "recipient search must resolve request-owned state synchronously",
            "resolveRecipientSearchState(" in searchStateBody,
        )
        val aggregateBody = searchSource.functionBody("aggregateRecipientSearchUpdates")
        assertTrue(
            "discoveredCandidates must rank on Dispatchers.Default",
            "withContext(Dispatchers.Default)" in aggregateBody,
        )

        val contactPicker = mainSource("ui/chats/newchat/ContactPickerScreen.kt")
        val clickHelper = contactPicker.functionBody("rememberCandidateProfileClick")
        assertFalse(
            "per-row click helper must not allocate rememberCoroutineScope()",
            "rememberCoroutineScope()" in clickHelper,
        )

        val friendsEntry = mainSource("ui/chats/newchat/FriendsOnMarmotEntry.kt")
        assertFalse(
            "friendsOnMarmotEntry must read only the account-fenced discovery.readyPeople",
            "?: LocalReadyPeopleSource.current" in friendsEntry,
        )
        val friendsDiscovery = mainSource("ui/chats/newchat/FriendsOnMarmotDiscovery.kt")
        assertTrue(
            "readAndPublish must run off-main via withContext",
            "withContext(computeDispatcher)" in friendsDiscovery,
        )
    }

    /** (e) Member list CSV checks cached profiles first and fans out misses concurrently under a semaphore. */
    @Test fun memberListCsvUsesCacheAndBoundedConcurrency() {
        val csvSource = mainSource("ui/group/GroupMemberListEntry.kt")
        assertTrue(
            "groupMemberListCsv must check cachedProfile first",
            "cachedProfile(member.memberIdHex)" in csvSource,
        )
        assertTrue("groupMemberListCsv must bound miss fetches with Semaphore", "Semaphore(" in csvSource)
        assertTrue("groupMemberListCsv must fetch misses concurrently with async/awaitAll", "awaitAll()" in csvSource)

        val infoSource = mainSource("ui/group/GroupInfoScreen.kt")
        assertTrue(
            "GroupInfoRoute must pass appState::userProfileCached",
            "cachedProfile = appState::userProfileCached" in infoSource,
        )
    }

    /** (f) Profile sheet and Group details defer sub-page pickers, skip non-admin controllers, and narrow reads. */
    @Test fun profileSheetAndGroupDetailsDeferSubPagesAndNarrowRecompositions() {
        val profileSheet = mainSource("ui/profile/ProfileSheet.kt")
        val sheetBody = profileSheet.functionBody("ProfileSheet")
        assertTrue(
            "ProfileSheet must defer promotableGroupsState",
            "rememberProfilePromotableGroupsState(" in sheetBody,
        )

        val pickers = mainSource("ui/profile/ProfileSheetGroupPickers.kt")
        val addContent = pickers.functionBody("ProfileAddToGroupsContent")
        assertTrue(
            "ProfileAddToGroupsContent must use rememberProfileAddToGroupsSelection",
            "rememberProfileAddToGroupsSelection(" in addContent,
        )
        val selectionHelper = pickers.functionBody("rememberProfileAddToGroupsSelection")
        assertTrue("ProfileAddToGroups selection must use Set<String>", "emptySet<String>()" in selectionHelper)
        assertTrue(
            "ProfileAddToGroups selection must remember filtered groups on (groups, selectedIds)",
            "remember(groups, selectedIds)" in selectionHelper,
        )
        assertTrue(
            "ProfileAddToGroups pruning effect must key on selectedIdsState",
            "LaunchedEffect(groups, selectedIdsState)" in selectionHelper,
        )
        assertFalse("ProfileAddToGroupsContent must not use mutableStateListOf", "mutableStateListOf" in pickers)

        val membership = mainSource("ui/profile/PersonGroupsMembershipContent.kt")
        val controllersEffect = membership.functionBody("MembershipControllersEffect")
        assertTrue(
            "MembershipControllersEffect must skip ineligible groups",
            "mayAllowMembershipRemoval(" in controllersEffect,
        )

        val detailsScreen = mainSource("ui/group/GroupDetailsScreen.kt")
        val detailsBody = detailsScreen.functionBody("GroupDetailsScreen")
        assertFalse(
            "GroupDetailsScreen root must not subscribe to global profileRevisionForCompose",
            "appState.profileRevisionForCompose" in detailsBody,
        )
        assertTrue(
            "GroupDetailsScreen must defer dmAddableGroupsState until showDmAddToGroups",
            "dmPeerAccountIdHex.takeIf { showDmAddToGroups }" in detailsBody,
        )

        val inviteUi = mainSource("ui/group/GroupInviteDeliveryUi.kt")
        assertTrue("rosterIds must be remembered on controller.members", "remember(controller.members)" in inviteUi)

        val membersPage = mainSource("ui/group/GroupDetailsMembersPage.kt")
        assertTrue("member row keys must be remembered", "remember(visibleMembers)" in membersPage)
        assertTrue(
            "pending invites must have stable composite key",
            "key = { \"\${it.queued}:\${it.memberRef}\" }" in membersPage,
        )

        val imageSearch = mainSource("ui/group/GroupImageSearch.kt")
        assertTrue("image search distinctBy must be remembered", "remember(results)" in imageSearch)

        val addMembersRoute = mainSource("ui/group/GroupDetailsAddMembersRoute.kt")
        assertTrue(
            "excludeAccountIdHexes must be remembered",
            "remember(presentedMembers, pendingInviteMemberRefs)" in addMembersRoute,
        )
    }
}
