package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.FollowAvailabilityFfi
import dev.ipf.marmotkit.FollowAvailabilityPageFfi
import dev.ipf.marmotkit.FollowAvailabilitySourceFfi
import dev.ipf.marmotkit.FollowAvailabilityStateFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.GroupInviteDeliveries
import dev.ipf.whitenoise.android.state.InviteDeliveryRecord
import dev.ipf.whitenoise.android.state.InviteDeliveryStatus
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchChatFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterCategory
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchSenderFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.needsChatOrSenderOptions
import dev.ipf.whitenoise.android.ui.chats.newchat.FollowAvailabilityCleanup
import dev.ipf.whitenoise.android.ui.chats.newchat.FollowAvailabilityReader
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotDiscovery
import dev.ipf.whitenoise.android.ui.chats.newchat.FriendsOnMarmotEntry
import dev.ipf.whitenoise.android.ui.chats.newchat.OwnedRecipientSearchState
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientSearchRequestKey
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientUserSearchState
import dev.ipf.whitenoise.android.ui.chats.newchat.carriedFollowedAccountIds
import dev.ipf.whitenoise.android.ui.chats.newchat.friendsOnMarmotEntry
import dev.ipf.whitenoise.android.ui.chats.newchat.resolveRecipientSearchState
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeopleSource
import dev.ipf.whitenoise.android.ui.common.ReadyPeopleSource
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationSearchControls
import dev.ipf.whitenoise.android.ui.group.groupPendingInvites
import dev.ipf.whitenoise.android.ui.profile.ProfileAddToGroupsSelection
import dev.ipf.whitenoise.android.ui.profile.mayAllowMembershipRemoval
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAddToGroupsSelection
import dev.ipf.whitenoise.android.ui.share.DestinationFolderFilterState
import dev.ipf.whitenoise.android.ui.share.ShareChatPickerDataSource
import dev.ipf.whitenoise.android.ui.share.rememberShareAccountAliases
import dev.ipf.whitenoise.android.ui.share.rememberShareChatPickerDataSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.ContinuationInterceptor

/** Behavioral regression tests for #5694 picker, search, profile-sheet, and group-details optimizations. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class PickersGroupsSearchPerfBehaviorTest {
    @get:Rule val composeRule = createComposeRule()

    /** (a) Closed rememberConversationSearchControls returns empty controls and ignores profile revisions. */
    @Test fun closedConversationSearchControlsDoesNotSubscribeToProfileRevisions() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val appState = UiOtherFixtures.appState(context, null)
        val chat = chatItem("group-1", admins = listOf(VIEWER_HEX))
        var compositions = 0
        composeRule.setContent {
            compositions++
            val controls =
                rememberConversationSearchControls(
                    appState = appState,
                    chatsController = null,
                    chat = chat,
                    accountRef = "account",
                    selfId = VIEWER_HEX,
                    titleCopy = GroupTitleCopy.Default,
                    state = GlobalSearchState(isOpen = false),
                )
            assertTrue(controls.includesConversation)
            assertTrue(controls.folderNames.isEmpty())
            assertTrue(controls.options.chats.isEmpty())
        }
        composeRule.waitForIdle()
        val baseline = compositions
        val initialRev = appState.profileRevisionForCompose
        composeRule.runOnIdle {
            appState.applyAccountSwitchProfileSeed(profileSeed(PEER_HEX, "Alice"))
        }
        composeRule.waitForIdle()
        assertTrue("profile revision must have advanced", initialRev != appState.profileRevisionForCompose)
        assertEquals("closed search must not recompose caller on profile update", baseline, compositions)
    }

    /** (b) GlobalSearchState.needsChatOrSenderOptions gates projections and member fan-out to Chat/Sender usage. */
    @Test fun globalSearchOptionsOnlyActivateForChatOrSenderPickersAndFilters() {
        val closed = GlobalSearchState(isOpen = false, openFilterCategory = GlobalSearchFilterCategory.Sender)
        assertFalse(closed.needsChatOrSenderOptions())

        val openPlainText = GlobalSearchState(isOpen = true, query = "hello")
        assertFalse(openPlainText.needsChatOrSenderOptions())

        val openDatePicker =
            GlobalSearchState(isOpen = true, openFilterCategory = GlobalSearchFilterCategory.Date)
        assertFalse(openDatePicker.needsChatOrSenderOptions())

        val openChatPicker =
            GlobalSearchState(isOpen = true, openFilterCategory = GlobalSearchFilterCategory.Chat)
        assertTrue(openChatPicker.needsChatOrSenderOptions())

        val openSenderPicker =
            GlobalSearchState(isOpen = true, openFilterCategory = GlobalSearchFilterCategory.Sender)
        assertTrue(openSenderPicker.needsChatOrSenderOptions())

        val activeChatFilter =
            GlobalSearchState(isOpen = true, chatFilters = setOf(GlobalSearchChatFilter("g1", "General")))
        assertTrue(activeChatFilter.needsChatOrSenderOptions())

        val activeSenderFilter =
            GlobalSearchState(isOpen = true, senderFilters = setOf(GlobalSearchSenderFilter(PEER_HEX, "Alice")))
        assertTrue(activeSenderFilter.needsChatOrSenderOptions())
    }

    /** (c) DestinationFolderFilterState.filterTargets matches folder and selected sets via O(1) lookups. */
    @Test fun destinationFolderFilterTargetsUsesHashSetForFolderAndSelectedViews() {
        val filter = DestinationFolderFilterState()
        val ids = (0 until 1_500).map { "Group-$it" }
        val folder = ChatFolder(id = "work", name = "Work", description = "", order = 0, systemKind = null)
        val rows = listOf(folder to listOf("group-7", "group-999", "group-1499"))

        assertEquals(ids, filter.filterTargets(ids, rows, emptyList()) { it })

        filter.selectFolder("work")
        assertEquals(
            listOf("Group-7", "Group-999", "Group-1499"),
            filter.filterTargets(ids, rows, emptyList()) { it },
        )

        filter.reviewSelected()
        assertEquals(
            listOf("Group-42", "Group-1234"),
            filter.filterTargets(ids, rows, listOf("group-42", "GROUP-1234")) { it },
        )
    }

    /** (c) ShareChatPickerDataSource preserves targets reference and retryLoad identity across recompositions. */
    @Test fun shareChatPickerDataSourceStaysStableAcrossUnrelatedRecompositions() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val appState = UiOtherFixtures.appState(context, null)
        var tick by mutableIntStateOf(0)
        val observed = mutableListOf<ShareChatPickerDataSource>()
        composeRule.setContent {
            @Suppress("UNUSED_VARIABLE")
            val trigger = tick
            val source =
                rememberShareChatPickerDataSource(
                    appState = appState,
                    selectedAccountRef = appState.activeAccountRef,
                    controllerFactory = { error("unexpected destination controller") },
                    controllerBinder = { _, _ -> },
                )
            SideEffect { observed += source }
        }
        composeRule.waitForIdle()
        val first = observed.last()
        composeRule.runOnIdle { tick++ }
        composeRule.waitForIdle()
        val second = observed.last()
        assertEquals("data source must stay structurally equal across recompositions", first, second)
        assertSame("retryLoad callback must be remembered", first.retryLoad, second.retryLoad)
        assertSame("targets list must be remembered", first.targets, second.targets)
    }

    /** (c) ShareAccountAliases defers identity npub resolution until search query activates it. */
    @Test fun shareAccountAliasesDefersIdentityResolutionUntilEnabled() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val appState = UiOtherFixtures.appState(context, null)
        appState.applyAccountSwitchProfileSeed(profileSeed(PEER_HEX, "Alice"))
        var includeIdentity by mutableStateOf(false)
        var latestIdentity: List<String>? = null
        composeRule.setContent {
            val aliases =
                rememberShareAccountAliases(
                    appState = appState,
                    ownerAccountRef = "account",
                    accountIds = listOf(PEER_HEX),
                    includeIdentity = includeIdentity,
                )
            SideEffect { latestIdentity = aliases[PEER_HEX]?.identity }
        }
        composeRule.waitForIdle()
        assertEquals(emptyList<String>(), latestIdentity)

        composeRule.runOnIdle { includeIdentity = true }
        composeRule.waitForIdle()
        assertTrue("identity aliases must populate when query activates", latestIdentity.orEmpty().contains(PEER_HEX))
    }

    /** (d) FriendsOnMarmot seeds initial badge count from a warm ReadyPeopleSource without waiting for load(). */
    @Test fun friendsOnMarmotEntrySeedsCountFromWarmReadyPeopleSource() =
        runTest {
            var revision = 3L
            val source = ReadyPeopleSource("account", ownAccountIdHex = null) { revision }
            assertFalse(source.hasPublished)
            assertFalse(source.isWarmForCurrentRevision())

            val ticket = source.startRead()
            source.publish(ticket, listOf(PEER_HEX, OTHER_HEX))
            assertTrue(source.hasPublished)
            assertTrue(source.isWarmForCurrentRevision())
            assertEquals(2, source.people.size)

            val reader =
                object : FollowAvailabilityReader {
                    var pages = 0

                    override suspend fun page(
                        after: String?,
                        limit: UInt,
                    ) = error("unexpected page read when warm").also { pages++ }

                    override suspend fun status() = error("unused")

                    override suspend fun refresh() = error("unused")

                    override suspend fun cancel(operationId: ULong) = false
                }
            val discovery =
                FriendsOnMarmotDiscovery(
                    reader = reader,
                    scope = this,
                    cleanup = FollowAvailabilityCleanup(this, "account", mutableMapOf()),
                    readyPeople = source,
                )
            var entry: FriendsOnMarmotEntry? = null
            composeRule.setContent {
                CompositionLocalProvider(
                    LocalReadyPeopleSource provides source,
                    LocalFollowedPeople provides FollowedPeople.of(listOf(PEER_HEX, OTHER_HEX), ownAccountIdHex = null),
                ) {
                    entry = friendsOnMarmotEntry(discovery)
                }
            }
            composeRule.waitForIdle()
            assertNotNull(entry)
            assertEquals(2, entry?.readyCount)
            assertEquals(0, reader.pages)

            revision = 4L
            assertFalse("advancing relationshipRevision invalidates warm cache", source.isWarmForCurrentRevision())
        }

    /** (f) mayAllowMembershipRemoval skips non-admin, pending, disbanding, and retired groups. */
    @Test fun membershipRemovalSkipsIneligibleGroupsFromLocalRecord() {
        val adminGroup = chatItem("g-admin", admins = listOf(VIEWER_HEX.uppercase()))
        val nonAdminGroup = chatItem("g-member", admins = listOf(PEER_HEX))
        val pendingGroup = chatItem("g-pending", admins = listOf(VIEWER_HEX), pending = true)
        val disbandingGroup = chatItem("g-disband", admins = listOf(VIEWER_HEX), disbanding = true)
        val retiredGroup = chatItem("g-retired", admins = listOf(VIEWER_HEX), disbanded = true)

        assertTrue(mayAllowMembershipRemoval(adminGroup, VIEWER_HEX))
        assertFalse(mayAllowMembershipRemoval(adminGroup, null))
        assertFalse(mayAllowMembershipRemoval(nonAdminGroup, VIEWER_HEX))
        assertFalse(mayAllowMembershipRemoval(pendingGroup, VIEWER_HEX))
        assertFalse(mayAllowMembershipRemoval(disbandingGroup, VIEWER_HEX))
        assertFalse(mayAllowMembershipRemoval(retiredGroup, VIEWER_HEX))
    }

    /** (Opus MAJOR) Changing targetAccountIdHex while groups stays equal resets selectedIds and selectedGroups. */
    @Test fun profileAddToGroupsSelectionResetsOnTargetChangeWithSameGroups() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val appState = UiOtherFixtures.appState(context, null)
        val groupA = chatItem("g-a", admins = listOf(VIEWER_HEX))
        val groupB = chatItem("g-b", admins = listOf(VIEWER_HEX))
        val groups = listOf(groupA, groupB)
        var targetHex by mutableStateOf(PEER_HEX)
        var latest: ProfileAddToGroupsSelection? = null
        composeRule.setContent {
            val selection = rememberProfileAddToGroupsSelection(appState, targetHex, groups)
            SideEffect { latest = selection }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { requireNotNull(latest).toggle("g-a") }
        composeRule.waitForIdle()
        assertEquals(setOf("g-a"), latest?.selectedIds)
        assertEquals(listOf(groupA), latest?.selectedGroups)

        composeRule.runOnIdle { targetHex = OTHER_HEX }
        composeRule.waitForIdle()
        assertEquals("selectedIds must reset on target change", emptySet<String>(), latest?.selectedIds)
        assertEquals(
            "selectedGroups must reset even when groups list is equal",
            emptyList<ChatListItem>(),
            latest?.selectedGroups,
        )

        composeRule.runOnIdle { requireNotNull(latest).toggle("g-b") }
        composeRule.waitForIdle()
        assertEquals(setOf("g-b"), latest?.selectedIds)
        assertEquals(listOf(groupB), latest?.selectedGroups)
    }

    /** (Opus PROBE) groupPendingInvites deduplicates duplicate pending refs and overlapping queued deliveries. */
    @Test fun groupPendingInvitesDeduplicatesDuplicatePendingAndOverlappingQueuedRefs() =
        runTest {
            val deliveries =
                GroupInviteDeliveries(
                    accountRef = "account",
                    groupIdHex = "group-1",
                    readDeliveries = {
                        listOf(
                            InviteDeliveryRecord("group-1", PEER_HEX, InviteDeliveryStatus.QUEUED),
                            InviteDeliveryRecord("group-1", OTHER_HEX, InviteDeliveryStatus.QUEUED),
                            InviteDeliveryRecord("group-1", OTHER_HEX.uppercase(), InviteDeliveryStatus.QUEUED),
                        )
                    },
                    rosterIds = { emptyList() },
                    owns = { true },
                )
            deliveries.refresh()
            val invites =
                groupPendingInvites(
                    pendingRefs = listOf(PEER_HEX, PEER_HEX.uppercase(), PEER_HEX),
                    rosterIds = emptyList(),
                    deliveries = deliveries,
                )
            assertEquals(
                listOf(
                    PEER_HEX to false,
                    OTHER_HEX to true,
                ),
                invites.map { it.memberRef.lowercase() to it.queued },
            )
            val keys = invites.map { "${it.queued}:${it.memberRef}" }
            assertEquals("LazyColumn keys must be unique", keys.distinct().size, keys.size)
        }

    /** (Sol PROBE) friendsOnMarmotEntry prefers a newer warm ReadyPeopleSource over an earlier discovery load. */
    @Test fun friendsOnMarmotEntryPrefersNewerWarmReadyPeopleOverStaleDiscovery() =
        runTest {
            var revision = 1L
            val source = ReadyPeopleSource("account", ownAccountIdHex = null) { revision }
            val reader =
                object : FollowAvailabilityReader {
                    override suspend fun page(
                        after: String?,
                        limit: UInt,
                    ) = FollowAvailabilityPageFfi(
                        rows =
                            listOf(
                                FollowAvailabilityFfi(
                                    accountIdHex = PEER_HEX,
                                    state = FollowAvailabilityStateFfi.READY,
                                    checkedAt = 1uL,
                                    freshUntil = 100uL,
                                    keyPackageEventId = null,
                                    source = FollowAvailabilitySourceFfi.NETWORK,
                                ),
                            ),
                        nextCursor = null,
                    )

                    override suspend fun status() = error("unused")

                    override suspend fun refresh() = error("unused")

                    override suspend fun cancel(operationId: ULong) = false
                }
            val dispatcher = coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: Dispatchers.Default
            val discovery =
                FriendsOnMarmotDiscovery(
                    reader = reader,
                    scope = this,
                    cleanup = FollowAvailabilityCleanup(this, "account", mutableMapOf()),
                    readyPeople = source,
                    computeDispatcher = dispatcher,
                )
            discovery.load()
            advanceUntilIdle()
            assertEquals(1, discovery.state.value.readyIds.size)

            revision = 2L
            val newerTicket = source.startRead()
            val thirdHex = "dd".repeat(32)
            source.publish(newerTicket, listOf(PEER_HEX, OTHER_HEX, thirdHex))
            assertTrue(source.isWarmForCurrentRevision())

            var entry: FriendsOnMarmotEntry? = null
            composeRule.setContent {
                CompositionLocalProvider(
                    LocalReadyPeopleSource provides source,
                    LocalFollowedPeople provides
                        FollowedPeople.of(listOf(PEER_HEX, OTHER_HEX, thirdHex), ownAccountIdHex = null),
                ) {
                    entry = friendsOnMarmotEntry(discovery)
                }
            }
            composeRule.waitForIdle()
            assertEquals("newer warm ReadyPeopleSource count must win over stale discovery", 3, entry?.readyCount)
        }

    /** (Sol PROBE) Changing requestKey drops prior-query candidates synchronously before produceState restarts. */
    @Test fun recipientSearchDropsStaleCandidatesImmediatelyWhenRequestKeyChanges() {
        val keyAlice = RecipientSearchRequestKey("alice", "account", VIEWER_HEX, relationshipRevision = 1L)
        val keyBob = keyAlice.copy(query = "bob")
        val keyBlank = keyAlice.copy(query = "")
        val staleCandidate = RecipientSearch.Candidate(PEER_HEX, "Alice", "npub1alice")
        val completedAlice =
            OwnedRecipientSearchState(
                requestKey = keyAlice,
                state =
                    RecipientUserSearchState(
                        candidates = listOf(staleCandidate),
                        isSearching = false,
                        followedAccountIds = setOf(PEER_HEX),
                    ),
            )

        assertEquals(completedAlice.state, resolveRecipientSearchState(completedAlice, keyAlice, activeSearch = true))

        val whileSearchingBob = resolveRecipientSearchState(completedAlice, keyBob, activeSearch = true)
        assertTrue("stale Alice candidates must not leak into Bob query", whileSearchingBob.candidates.isEmpty())
        assertTrue("active keystroke transition stays searching without empty flash", whileSearchingBob.isSearching)
        assertEquals(setOf(PEER_HEX), whileSearchingBob.followedAccountIds)

        val afterClearing = resolveRecipientSearchState(completedAlice, keyBlank, activeSearch = false)
        assertTrue("clearing query immediately drops prior candidates", afterClearing.candidates.isEmpty())
        assertFalse("clearing query or skipping discovery sets isSearching=false", afterClearing.isSearching)
        assertTrue("clearing query drops prior follow badges", afterClearing.followedAccountIds.isEmpty())

        val afterFollowChange =
            resolveRecipientSearchState(completedAlice, keyAlice.copy(relationshipRevision = 2L), activeSearch = true)
        assertTrue("a follow change drops the previous follow badges", afterFollowChange.followedAccountIds.isEmpty())
        val otherRuntime = keyBob.copy(runtimeGeneration = 1)
        assertTrue(
            "another runtime drops the previous follow badges",
            carriedFollowedAccountIds(completedAlice, otherRuntime, activeSearch = true).isEmpty(),
        )
    }

    /** A loaded zero-follow read hides the row even while the account's ready snapshot is warm. */
    @Test fun friendsOnMarmotEntryHidesRowForLoadedZeroFollowAccount() =
        runTest {
            val source = ReadyPeopleSource("account", ownAccountIdHex = null) { 1L }
            source.publish(source.startRead(), emptyList())
            assertTrue(source.isWarmForCurrentRevision())
            val discovery = loadedDiscovery(rows = emptyList(), readyPeople = source)
            var entry: FriendsOnMarmotEntry? = FriendsOnMarmotEntry(readyCount = null)
            composeRule.setContent {
                CompositionLocalProvider(
                    LocalReadyPeopleSource provides source,
                    LocalFollowedPeople provides
                        FollowedPeople.of(emptyList(), ownAccountIdHex = null, accountRef = "account", 1L),
                ) {
                    entry = friendsOnMarmotEntry(discovery)
                }
            }
            composeRule.waitForIdle()
            assertNull("an account that follows nobody shows no People you follow row", entry)
        }

    /** Another account's warm ready snapshot never replaces this account's loaded count. */
    @Test fun friendsOnMarmotEntryIgnoresAnotherAccountsReadyPeople() =
        runTest {
            val otherAccount = ReadyPeopleSource("other", ownAccountIdHex = null) { 1L }
            otherAccount.publish(otherAccount.startRead(), listOf(PEER_HEX, OTHER_HEX, "dd".repeat(32)))
            val discovery = loadedDiscovery(rows = listOf(PEER_HEX), readyPeople = null)
            var entry: FriendsOnMarmotEntry? = null
            composeRule.setContent {
                CompositionLocalProvider(
                    LocalReadyPeopleSource provides otherAccount,
                    LocalFollowedPeople provides FollowedPeople.of(listOf(PEER_HEX), ownAccountIdHex = null),
                ) {
                    entry = friendsOnMarmotEntry(discovery)
                }
            }
            composeRule.waitForIdle()
            assertEquals(1, entry?.readyCount)
        }

    /** Builds a discovery for "account" whose one load read [rows] as ready follows. */
    private suspend fun TestScope.loadedDiscovery(
        rows: List<String>,
        readyPeople: ReadyPeopleSource?,
    ): FriendsOnMarmotDiscovery {
        val reader =
            object : FollowAvailabilityReader {
                override suspend fun page(
                    after: String?,
                    limit: UInt,
                ) = FollowAvailabilityPageFfi(
                    rows =
                        rows.map {
                            FollowAvailabilityFfi(
                                accountIdHex = it,
                                state = FollowAvailabilityStateFfi.READY,
                                checkedAt = 1uL,
                                freshUntil = 100uL,
                                keyPackageEventId = null,
                                source = FollowAvailabilitySourceFfi.NETWORK,
                            )
                        },
                    nextCursor = null,
                )

                override suspend fun status() = error("unused")

                override suspend fun refresh() = error("unused")

                override suspend fun cancel(operationId: ULong) = false
            }
        val dispatcher = coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: Dispatchers.Default
        val discovery =
            FriendsOnMarmotDiscovery(
                reader = reader,
                scope = this,
                cleanup = FollowAvailabilityCleanup(this, "account", mutableMapOf()),
                readyPeople = readyPeople,
                computeDispatcher = dispatcher,
            )
        discovery.load()
        advanceUntilIdle()
        assertTrue(discovery.state.value.loaded)
        return discovery
    }

    /** Creates a minimal synthetic [ChatListItem] for local eligibility and search tests. */
    private fun chatItem(
        groupId: String,
        admins: List<String>,
        pending: Boolean = false,
        disbanding: Boolean = false,
        disbanded: Boolean = false,
    ): ChatListItem =
        ChatListItem(
            group =
                UiOtherFixtures
                    .groupRecord(groupIdHex = groupId, nostrGroupIdHex = groupId)
                    .copy(
                        name = "Test group",
                        admins = admins,
                        pendingConfirmation = pending,
                        disbanding = disbanding,
                        disbanded = disbanded,
                    ),
            latest = null,
            otherMemberAccount = null,
            memberCount = 2,
            memberSnapshot = null,
        )

    /** Builds a minimal profile seed to advance [WhiteNoiseAppState.profileRevisionForCompose]. */
    private fun profileSeed(
        accountIdHex: String,
        displayName: String,
    ) = AccountSwitchProfileSeed(
        accountIdHex = accountIdHex,
        profile =
            UserProfileMetadataFfi(
                name = displayName.lowercase(),
                displayName = displayName,
                about = null,
                picture = null,
                nip05 = null,
                lud16 = null,
            ),
        displayName = displayName,
        avatarUrl = null,
    )

    private companion object {
        val VIEWER_HEX = "aa".repeat(32)
        val PEER_HEX = "bb".repeat(32)
        val OTHER_HEX = "cc".repeat(32)
    }
}
