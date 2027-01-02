package dev.ipf.whitenoise.android.ui.share

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openBlockListSubscription
import dev.ipf.whitenoise.android.state.presentedRow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Completeness belongs to the existing account read, independently of the retained local window. */
@RunWith(RobolectricTestRunner::class)
class DestinationPickerCompletenessTest {
    @get:Rule val composeRule = createComposeRule()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val controllers = mutableListOf<ChatsController>()
    private val gates = mutableListOf<CompletableDeferred<Unit>>()

    /** A failed assertion must not leave a roster read or controller scope alive for the next fixture. */
    @After
    fun releaseFixtureOwners() {
        controllers.forEach { it.onCleared() }
        gates.forEach { it.cancel() }
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
        }
    }

    /** A cold off-window participant is unknown until its bounded account-owned roster read resolves. */
    @Test
    @Suppress("LongMethod") // One mounted picker is observed before and after the deferred roster lands.
    fun offWindowParticipantFolderConvergesAfterRosterHydration() {
        val state = emptyAppState().also(states::add)
        val roster = CompletableDeferred<Unit>().also(gates::add)
        val updatedRoster = CompletableDeferred<Unit>().also(gates::add)
        val reads = mutableListOf<Pair<String, String>>()
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ -> listOf(presentedRow(GROUP_B)) },
            )
        val controller =
            ChatsController(
                state,
                initialAccountRef = ACCOUNT_REF,
                initialLocalSnapshot =
                    AccountSwitchLocalSnapshot(
                        ACCOUNT_REF,
                        ACCOUNT_HEX,
                        emptyList(),
                        listOf(group(GROUP_B)),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { account, group ->
                    reads += account to group
                    if (reads.size == 1) roster.await() else updatedRoster.await()
                    listOf(member(ACCOUNT_HEX, true), member(if (reads.size == 1) PEER_B else PEER_A, false))
                },
            )
        controllers += controller
        state.attachChatsController(controller)
        val store = state.chatFolderPreferences
        store.clearAllForAccount(ACCOUNT_REF)
        store.foldersFor(ACCOUNT_REF)
        val folder =
            requireNotNull(
                store.commitFolderDraft(
                    ACCOUNT_REF,
                    null,
                    "People",
                    "",
                    emptySet(),
                    ChatFolderRule(includeMemberPubkeys = setOf(PEER_B)),
                ),
            )
        var complete = false
        var matches = emptyList<String>()
        var source: ShareChatPickerDataSource? = null
        composeRule.setContent {
            val current = rememberShareChatPickerDataSource(state, ACCOUNT_REF, { error("active") }, { _, _ -> })
            val folders =
                rememberDestinationFolderRows(
                    state,
                    current.targets,
                    ACCOUNT_REF,
                    ACCOUNT_HEX,
                    current.memberSnapshotsRevision,
                )
            val inputsComplete =
                destinationFolderInputsComplete(state, current.targets, ACCOUNT_REF, folder.id, folders)
            SideEffect {
                source = current
                complete = current.targetsComplete && inputsComplete
                matches = folders.single { it.first.id == folder.id }.second
            }
        }
        awaitPicker { source?.targetsComplete == true && reads.isNotEmpty() }
        composeRule.runOnIdle {
            assertFalse(complete)
            assertTrue(matches.isEmpty())
            assertTrue(source!!.targets.any { it.group.groupIdHex == GROUP_B })
            roster.complete(Unit)
        }
        awaitPicker { complete && GROUP_B in matches }
        composeRule.runOnIdle {
            assertEquals(listOf(ACCOUNT_REF to GROUP_B), reads)
            assertFalse(controller.containsGroup(GROUP_B))
            // This follows the same fold/invalidation path as a live group update after hydration ended.
            controller.applyLocalGroupUpdate(group(GROUP_B))
            org.robolectric.Shadows
                .shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(100))
        }
        awaitPicker { reads.size == 2 && !complete }
        composeRule.runOnIdle { updatedRoster.complete(Unit) }
        awaitPicker { complete && matches.isEmpty() }
        composeRule.runOnIdle {
            assertEquals(listOf(ACCOUNT_REF to GROUP_B, ACCOUNT_REF to GROUP_B), reads)
            assertFalse(controller.containsGroup(GROUP_B))
            val members = source!!.targets.single { it.group.groupIdHex == GROUP_B }.memberSnapshot!!
            assertTrue(PEER_A in members.foldedMemberIds)
            assertFalse(PEER_B in members.foldedMemberIds)
        }
    }

    /** A failed retry keeps previously chosen off-window destinations without claiming a complete folder. */
    @Test fun failedRetryRetainsSameAccountTargetsAndReportsIncomplete() {
        val state = emptyAppState().also(states::add)
        var failRead = false
        var reads = 0
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("No live window in this fixture") },
                openChats = { _, _ -> error("No live feed in this fixture") },
                presentedChatList = { _, _ ->
                    reads += 1
                    check(!failRead)
                    listOf(presentedRow(GROUP_B))
                },
            )
        val controller = ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }
        controller.applyLocalDirectChat(GROUP_A, ACCOUNT_HEX, PEER_A)
        controllers += controller
        state.attachChatsController(controller)
        var source: ShareChatPickerDataSource? = null
        composeRule.setContent {
            val current = rememberShareChatPickerDataSource(state, ACCOUNT_REF, { error("active owner") }, { _, _ -> })
            SideEffect { source = current }
        }
        awaitPicker { source?.targetsComplete == true }
        composeRule.runOnIdle {
            assertTrue(source!!.targets.any { it.group.groupIdHex == GROUP_B })
            failRead = true
            source!!.retryLoad()
        }
        awaitPicker { reads >= 2 && source?.targetsComplete == false }
        composeRule.runOnIdle {
            assertFalse(source!!.targetsComplete)
            assertTrue(source!!.targets.any { it.group.groupIdHex == GROUP_B })
        }
    }

    /**
     * Selecting another signed-in profile loads block state for that profile while the active profile's mirror
     * stays bound, keeping the destination profile's unblocked retained and account-wide DMs visible (#5131).
     */
    @Test
    fun crossAccountPickerUsesDestinationProfileBlockStateWhileActiveMirrorStaysBound() {
        val fixture = crossAccountBlockListFixture()
        var source: ShareChatPickerDataSource? = null
        composeRule.setContent {
            val current =
                rememberShareChatPickerDataSource(
                    appState = fixture.state,
                    selectedAccountRef = fixture.accountBRef,
                    controllerFactory = fixture.controllerFactory,
                    controllerBinder = fixture.controllerBinder,
                )
            SideEffect { source = current }
        }
        awaitPicker {
            val ids = source?.targets?.map { it.group.groupIdHex }.orEmpty()
            source?.targetsComplete == true && fixture.retainedUnblocked in ids && fixture.offWindowUnblocked in ids
        }
        composeRule.runOnIdle {
            assertEquals(ACCOUNT_REF, fixture.state.runtimeMirrors.blocks.accountRef)
            val ids = source!!.targets.map { it.group.groupIdHex }.toSet()
            assertEquals(setOf(fixture.retainedUnblocked, fixture.offWindowUnblocked), ids)
        }
    }

    /**
     * When the active profile has any blocked contact, an uncached off-window DM stays hidden until its roster
     * hydrates, and the picker requests that missing roster from the underlying account-wide snapshot (#5131).
     */
    @Test
    fun offWindowUnblockedDmHydratesAndAppearsWhenAnotherContactIsBlocked() {
        val groupBlocked = "d5".repeat(32)
        val state = emptyAppState().also(states::add)
        val rosterGate = CompletableDeferred<Unit>().also(gates::add)
        val reads = mutableListOf<String>()
        state.liveSubscriptionOverrides.blockList = {
            staticBlockListSubscription(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER_A, isPrivate = false, createdAtMs = 1L))),
            )
        }
        state.runtimeMirrors.blocks.bind(ACCOUNT_REF, open = state::openBlockListSubscription)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ -> listOf(presentedDmRow(GROUP_B), presentedDmRow(groupBlocked)) },
            )
        val controller =
            offWindowDmController(state, ACCOUNT_REF, ACCOUNT_HEX, listOf(GROUP_B, groupBlocked)) { groupId ->
                reads += groupId
                rosterGate.await()
                val peer = if (groupId == GROUP_B) PEER_B else PEER_A
                listOf(member(ACCOUNT_HEX, true), member(peer, false))
            }
        state.attachChatsController(controller)

        var source: ShareChatPickerDataSource? = null
        composeRule.setContent {
            val current = rememberShareChatPickerDataSource(state, ACCOUNT_REF, { error("active") }, { _, _ -> })
            SideEffect { source = current }
        }
        awaitPicker {
            val blocksLoaded = state.runtimeMirrors.blocks.revision == 1uL
            val bothRequested = GROUP_B in reads && groupBlocked in reads
            blocksLoaded && source?.targetsComplete == true && bothRequested
        }
        composeRule.runOnIdle {
            assertTrue("unresolved DMs stay hidden until rosters resolve", source!!.targets.isEmpty())
            rosterGate.complete(Unit)
        }
        awaitPicker { source?.targets?.any { it.group.groupIdHex == GROUP_B } == true }
        composeRule.runOnIdle {
            assertEquals(listOf(GROUP_B), source!!.targets.map { it.group.groupIdHex })
        }
    }

    /**
     * When the chat list is hidden behind an open conversation and another contact is blocked, invalidating a
     * retained unblocked DM's roster hides it until eligibility is rechecked, requests its missing roster, and
     * restores it in the open picker once resolved (#5131).
     */
    @Test
    fun invalidatedRetainedUnblockedDmRehydratesAndReappearsWhileChatListIsHidden() {
        val state = emptyAppState().also(states::add)
        val rosterGate = CompletableDeferred<Unit>().also(gates::add)
        val reads = mutableListOf<String>()
        state.liveSubscriptionOverrides.blockList = {
            staticBlockListSubscription(
                BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(PEER_A, isPrivate = false, createdAtMs = 1L))),
            )
        }
        state.runtimeMirrors.blocks.bind(ACCOUNT_REF, open = state::openBlockListSubscription)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ -> listOf(presentedDmRow(GROUP_A), presentedDmRow(GROUP_B)) },
            )
        val controller =
            ChatsController(state, ACCOUNT_REF) { _, groupId ->
                reads += groupId
                rosterGate.await()
                val peer = if (groupId == GROUP_B) PEER_B else PEER_A
                listOf(member(ACCOUNT_HEX, true), member(peer, false))
            }.also(controllers::add)
        controller.applyLocalDirectChat(GROUP_A, ACCOUNT_HEX, PEER_A)
        controller.applyLocalDirectChat(GROUP_B, ACCOUNT_HEX, PEER_B)
        controller.setChatListVisible(false)
        state.attachChatsController(controller)

        var source: ShareChatPickerDataSource? = null
        composeRule.setContent {
            val current = rememberShareChatPickerDataSource(state, ACCOUNT_REF, { error("active") }, { _, _ -> })
            SideEffect { source = current }
        }
        awaitPicker {
            state.runtimeMirrors.blocks.revision == 1uL &&
                source?.targetsComplete == true &&
                source?.targets?.map { it.group.groupIdHex } == listOf(GROUP_B)
        }
        composeRule.runOnIdle {
            assertTrue(controller.containsGroup(GROUP_B))
            controller.applyLocalGroupUpdate(group(GROUP_B))
        }
        awaitPicker { GROUP_B in reads && source?.targets?.isEmpty() == true }
        composeRule.runOnIdle {
            assertTrue("unresolved retained DM stays hidden until roster resolves", source!!.targets.isEmpty())
            rosterGate.complete(Unit)
        }
        awaitPicker { source?.targets?.map { it.group.groupIdHex } == listOf(GROUP_B) }
        composeRule.runOnIdle {
            assertEquals(listOf(GROUP_B), reads)
            assertEquals(listOf(GROUP_B), source!!.targets.map { it.group.groupIdHex })
        }
    }

    private data class CrossAccountBlockListFixture(
        val state: WhiteNoiseAppState,
        val accountBRef: String,
        val retainedUnblocked: String,
        val offWindowUnblocked: String,
        val controllerFactory: (WhiteNoiseAppState) -> ChatsController,
        val controllerBinder: suspend (ChatsController, String) -> Unit,
    )

    private fun crossAccountBlockListFixture(): CrossAccountBlockListFixture {
        val accountBRef = "bob"
        val accountBHex = "b0".repeat(32)
        val retainedUnblocked = "d1".repeat(32)
        val retainedBlocked = "d2".repeat(32)
        val offWindowUnblocked = "d3".repeat(32)
        val offWindowBlocked = "d4".repeat(32)
        val peerBUnblocked = "e1".repeat(32)
        val peerBOffWindow = "e2".repeat(32)
        val peerBBlocked = "e3".repeat(32)
        val state =
            emptyAppState(
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(accountBRef, accountBHex)),
                activeAccountRef = ACCOUNT_REF,
            ).also(states::add)
        state.liveSubscriptionOverrides.blockList = { account ->
            val blocked =
                when (account) {
                    ACCOUNT_REF -> listOf(BlockedUserFfi(PEER_A, isPrivate = false, createdAtMs = 1L))
                    accountBRef -> listOf(BlockedUserFfi(peerBBlocked, isPrivate = false, createdAtMs = 1L))
                    else -> emptyList()
                }
            staticBlockListSubscription(BlockListSnapshotFfi(revision = 1uL, users = blocked))
        }
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { account, _ ->
                    if (account == accountBRef) {
                        listOf(retainedUnblocked, retainedBlocked, offWindowUnblocked, offWindowBlocked)
                            .map(::presentedDmRow)
                    } else {
                        emptyList()
                    }
                },
            )
        state.runtimeMirrors.blocks.bind(ACCOUNT_REF, open = state::openBlockListSubscription)
        state.attachChatsController(ChatsController(state, ACCOUNT_REF) { _, _ -> emptyList() }.also(controllers::add))
        val factory: (WhiteNoiseAppState) -> ChatsController = { app ->
            offWindowDmController(app, accountBRef, accountBHex, listOf(offWindowUnblocked, offWindowBlocked)) { id ->
                when (id) {
                    retainedUnblocked -> listOf(member(accountBHex, true), member(peerBUnblocked, false))
                    retainedBlocked -> listOf(member(accountBHex, true), member(peerBBlocked, false))
                    offWindowUnblocked -> listOf(member(accountBHex, true), member(peerBOffWindow, false))
                    offWindowBlocked -> listOf(member(accountBHex, true), member(peerBBlocked, false))
                    else -> emptyList()
                }
            }
        }
        val binder: suspend (ChatsController, String) -> Unit = { controller, _ ->
            controller.applyLocalDirectChat(retainedUnblocked, accountBHex, peerBUnblocked)
            controller.applyLocalDirectChat(retainedBlocked, accountBHex, peerBBlocked)
        }
        return CrossAccountBlockListFixture(state, accountBRef, retainedUnblocked, offWindowUnblocked, factory, binder)
    }

    private fun offWindowDmController(
        state: WhiteNoiseAppState,
        accountRef: String,
        accountIdHex: String,
        groupIds: List<String>,
        loader: suspend (String) -> List<dev.ipf.marmotkit.AppGroupMemberRecordFfi>,
    ): ChatsController =
        ChatsController(
            appState = state,
            initialAccountRef = accountRef,
            initialLocalSnapshot =
                AccountSwitchLocalSnapshot(
                    accountRef = accountRef,
                    activeAccountIdHex = accountIdHex,
                    rows = emptyList(),
                    groups = groupIds.map(::group),
                    memberIds = emptyList(),
                    profiles = emptyList(),
                ),
            memberSnapshotLoader = { _, groupId -> loader(groupId) },
        ).also(controllers::add)

    private fun presentedDmRow(groupIdHex: String) =
        presentedRow(groupIdHex).let {
            it.copy(row = it.row.copy(conversationKind = ChatConversationKindFfi.DIRECT, groupName = ""))
        }

    private fun staticBlockListSubscription(snapshot: BlockListSnapshotFfi): BlockListSubscriptionInterface =
        object : BlockListSubscriptionInterface {
            override fun snapshot(): BlockListSnapshotFfi = snapshot

            override suspend fun next(): BlockListSnapshotFfi? = null
        }

    /** Flushes Android callbacks and Compose snapshot changes before reading picker state published by SideEffect. */
    private fun awaitPicker(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            org.robolectric.Shadows
                .shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(16))
            composeRule.runOnIdle(condition)
        }
    }
}
