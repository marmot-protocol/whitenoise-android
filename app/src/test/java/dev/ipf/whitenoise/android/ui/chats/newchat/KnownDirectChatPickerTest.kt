package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.DirectConversationOptionsFfi
import dev.ipf.marmotkit.ExistingDirectConversationFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.TestNip19
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DIRECT_LOOKUP_TIMEOUT_MS
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.state.removeChatRowOptimistically
import dev.ipf.whitenoise.android.state.resolveExistingDirectChat
import dev.ipf.whitenoise.android.state.resolveProvenanceDirectChat
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.PEER_A
import dev.ipf.whitenoise.android.ui.share.PEER_B
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The three production people pickers offer a person known only from a chat outside the loaded list, and New chat
 * opens a known direct chat by its exact ID instead of creating a second one beside it (#6403).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1000dp-mdpi")
class KnownDirectChatPickerTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val native = DirectChatNative()
    private val controllers = mutableListOf<ChatsController>()
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val opened = mutableListOf<String>()
    private val selected = mutableStateListOf<RecipientSearch.Candidate>()

    /** Stops the block mirror and state jobs these pickers started. */
    @After
    fun releaseFixtureOwners() {
        controllers.forEach { it.onCleared() }
        states.forEach {
            it.runtimeMirrors.blocks.stop()
            it.mutationsScope.cancel()
        }
    }

    /** A loaded direct chat opens from its own ID, so a stalled account-wide index is never waited on. */
    @Test fun aLoadedDirectChatOpensWithoutWaitingForTheIndex() {
        native.indexStalls = true
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_A)
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(LOADED), opened)
        assertEquals(0, native.indexReads.get())
        assertEquals(0, native.creates.get())
    }

    /** New chat reads an older, unindexed direct chat by its ID and opens it without creating another. */
    @Test fun newChatOpensAnUnindexedOlderDirectChat() {
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_B)
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(OLDER), opened)
        assertEquals(listOf(OLDER), native.rowReads)
        assertEquals(0, native.creates.get())
    }

    /** A keyed off-window chat carries its own presentation through the picker route. */
    @Test fun olderChatProvenanceKeepsTheKeyedPresentation() = assertOlderKeyedPresentation(indexed = false)

    /** The native index route keeps the same presentation without consulting retained projections. */
    @Test fun indexedOlderChatKeepsTheKeyedPresentation() = assertOlderKeyedPresentation(indexed = true)

    private fun assertOlderKeyedPresentation(indexed: Boolean) {
        native.indexedOlderChat = indexed
        state()
        val results = CopyOnWriteArrayList<NewMessageDirectChatResolution>()
        val controller = controllers.single()
        show {
            LaunchedEffect(controller) {
                results +=
                    if (indexed) {
                        controller.resolveExistingDirectChat(PEER_B)
                    } else {
                        controller.resolveProvenanceDirectChat(OLDER, PEER_B)
                    }
            }
        }
        composeRule.waitUntil(WAIT_MS) { settled { results.isNotEmpty() } }
        val chat = checkNotNull(results.single().item)
        assertEquals(OLDER, chat.id)
        assertEquals(directRow(OLDER).presentation, chat.selectedPresentation)
        assertEquals(listOf(OLDER), native.rowReads)
    }

    /** A failed read of the older chat keeps its ID, so Retry opens that chat instead of creating another. */
    @Test fun retryingAFailedReadOpensTheSameOlderDirectChat() {
        native.rowReadFailures.set(1)
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_B)
        val retry = context.getString(R.string.retry)
        composeRule.waitUntil(WAIT_MS) {
            settled { composeRule.onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        }
        assertEquals(emptyList<String>(), opened)
        composeRule.onAllNodesWithText(retry).onFirst().performClick()
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(OLDER), opened)
        assertEquals(listOf(OLDER, OLDER), native.rowReads.toList())
        assertEquals(0, native.creates.get())
    }

    /** A pasted key of the older chat's person opens that chat, as tapping their listed row does. */
    @Test fun pastingTheOlderContactsKeyOpensTheSameDirectChat() {
        val state = state()
        show { NewMessage(state) }
        val tag = "creation.person.$PEER_B"
        composeRule.waitUntil(WAIT_MS) {
            settled { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }

        composeRule.onNode(hasSetTextAction()).performTextInput(PEER_B)
        tapPerson(PEER_B)
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(OLDER), opened)
        assertEquals(0, native.creates.get())
    }

    /** A read of the older chat that never answers releases the picker and offers Retry for the same chat. */
    @Test fun aStalledReadOfTheOlderChatOffersRetry() {
        native.rowStalls = true
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_B)
        composeRule.waitUntil(WAIT_MS) { settled { native.rowReads.isNotEmpty() } }
        ShadowLooper.idleMainLooper(DIRECT_LOOKUP_TIMEOUT_MS + 1, TimeUnit.MILLISECONDS)
        awaitRetry()
        assertEquals(emptyList<String>(), opened)

        native.rowStalls = false
        composeRule.onAllNodesWithText(context.getString(R.string.retry)).onFirst().performClick()
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(OLDER), opened)
        assertEquals(listOf(OLDER, OLDER), native.rowReads.toList())
        assertEquals(0, native.creates.get())
    }

    /** A slow row read leaves only the rest of the same deadline for its authoritative details read. */
    @Test fun aStalledDetailsReadUsesTheRemainingDeadlineAndOffersRetry() {
        val row = CompletableDeferred<Unit>()
        native.rowGate = row
        native.detailsGate = CompletableDeferred()
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_B)
        composeRule.waitUntil(WAIT_MS) { settled { native.held.get() == 1 } }
        val rowDelay = DIRECT_LOOKUP_TIMEOUT_MS / 2
        ShadowLooper.idleMainLooper(rowDelay, TimeUnit.MILLISECONDS)
        row.complete(Unit)
        composeRule.waitUntil(WAIT_MS) { settled { native.held.get() == 2 } }
        ShadowLooper.idleMainLooper(DIRECT_LOOKUP_TIMEOUT_MS - rowDelay + 1, TimeUnit.MILLISECONDS)
        awaitRetry()
        assertEquals(emptyList<String>(), opened)

        native.detailsGate = null
        composeRule.onAllNodesWithText(context.getString(R.string.retry)).onFirst().performClick()
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(OLDER), opened)
        assertEquals(listOf(OLDER, OLDER), native.rowReads.toList())
        assertEquals(0, native.creates.get())
    }

    /** Delete from device admitted while the older chat's row is being read never reopens it. */
    @Test fun aDeletionDuringTheRowReadDoesNotReopenTheChat() {
        assertDeletionSupersedes { native.rowGate = it }
    }

    /** Delete from device admitted while the older chat's members are being read never reopens it. */
    @Test fun aDeletionDuringTheGroupDetailsReadDoesNotReopenTheChat() {
        assertDeletionSupersedes { native.detailsGate = it }
    }

    /** An unrelated chat arriving while the older chat's row is being read still opens that direct chat. */
    @Test fun anUnrelatedChatAddedDuringTheRowReadStillOpensTheChat() {
        val gate = CompletableDeferred<Unit>()
        native.rowGate = gate
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_B)
        composeRule.waitUntil(WAIT_MS) { settled { native.held.get() == 1 } }
        composeRule.runOnIdle {
            controllers.single().materializedGroupsRevision += 1L
            gate.complete(Unit)
        }
        composeRule.waitUntil(WAIT_MS) { settled { opened.isNotEmpty() } }

        assertEquals(listOf(OLDER), opened)
        assertEquals(0, native.creates.get())
    }

    /** Holds one read open, admits a local deletion meanwhile and expects Retry instead of an open chat. */
    private fun assertDeletionSupersedes(hold: (CompletableDeferred<Unit>) -> Unit) {
        val gate = CompletableDeferred<Unit>()
        hold(gate)
        val state = state()
        show { NewMessage(state) }

        tapPerson(PEER_B)
        composeRule.waitUntil(WAIT_MS) { settled { native.held.get() == 1 } }
        composeRule.runOnIdle {
            controllers.single().removeChatRowOptimistically(OLDER)
            gate.complete(Unit)
        }
        awaitRetry()

        assertEquals(emptyList<String>(), opened)
        assertEquals(0, native.creates.get())
    }

    /** Waits until the picker offers Retry. */
    private fun awaitRetry() {
        val retry = context.getString(R.string.retry)
        composeRule.waitUntil(WAIT_MS) {
            settled { composeRule.onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** Add members offers the older chat's person and selects them without creating a chat. */
    @Test fun theContactPickerOffersTheOlderContact() {
        val state = state()
        show {
            ContactPickerScreen(
                state,
                "Add",
                selected,
                {},
                {},
                autoSelectResolvedIdentifier = true,
            )
        }

        // Contact rows carry no test tag, so the person is found by the name the row shows.
        composeRule.waitUntil(WAIT_MS) {
            settled { composeRule.onAllNodesWithText(OLDER_NAME).fetchSemanticsNodes().isNotEmpty() }
        }
        composeRule.onAllNodesWithText(OLDER_NAME).onFirst().performClick()
        composeRule.waitUntil(WAIT_MS) { settled { selected.isNotEmpty() } }

        assertEquals(listOf(PEER_B), selected.map { it.accountIdHex })
        assertEquals(0, native.creates.get())
    }

    /** New group offers the older chat's person and selects them without creating a chat. */
    @Test fun theNewGroupPickerOffersTheOlderContact() {
        val state = state()
        show { NewGroupRecipientPickerScreen(state, selected, {}, {}) }

        tapPerson(PEER_B, "new_group.person.")
        composeRule.waitUntil(WAIT_MS) { settled { selected.isNotEmpty() } }

        assertEquals(listOf(PEER_B), selected.map { it.accountIdHex })
        assertEquals(0, native.creates.get())
    }

    @Composable
    private fun NewMessage(state: WhiteNoiseAppState) {
        NewMessageScreen(
            state,
            onBack = {},
            onNewGroup = {},
            onOpenConversation = { item, _ -> opened += item.group.groupIdHex },
        )
    }

    private fun show(content: @Composable () -> Unit) {
        composeRule.setContent { WhiteNoiseTheme { content() } }
        composeRule.waitForIdle()
    }

    /** Waits for the person's row, which an older chat adds only after its reads, then taps it. */
    private fun tapPerson(
        accountIdHex: String,
        tagPrefix: String = "creation.person.",
    ) {
        val tag = "$tagPrefix$accountIdHex"
        composeRule.waitUntil(WAIT_MS) {
            settled { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        }
        composeRule.onNodeWithTag(tag).performClick()
    }

    private fun settled(condition: () -> Boolean): Boolean {
        ShadowLooper.idleMainLooper()
        return condition()
    }

    /** One loaded direct chat with [PEER_A] and one older direct chat with [PEER_B] only the complete list holds. */
    private fun state(): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { ref -> TestNip19.npubToHex(ref) ?: ref.takeIf { it.length == 64 } },
                accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX)),
                activeAccountRef = ACCOUNT_REF,
                profileReader = { id -> OLDER_NAME.takeIf { id == PEER_B }?.let(::profile) },
                profileDisplayNameReader = { id -> OLDER_NAME.takeIf { id == PEER_B } },
                profileRefreshRequest = {},
                initialMarmotRuntime = AppMarmotRuntime("known-direct-chat-test", native.engine),
                marmotIoDispatcher = Dispatchers.IO,
                marmotTransferDispatcher = Dispatchers.IO,
            ).also(states::add)
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), ACCOUNT_REF)
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ -> listOf(directRow(LOADED), directRow(OLDER)) },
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
                        listOf(directGroup(OLDER)),
                        emptyList(),
                        emptyList(),
                    ),
                memberSnapshotLoader = { _, _ -> roster(PEER_B) },
            ).also(controllers::add)
        controller.applyChatListRow(chatRow(LOADED).let(::unnamedDirect))
        controller.applyLocalGroupDetails(directGroup(LOADED), roster(PEER_A))
        state.attachChatsController(controller)
        controller.recompute(scheduleBackgroundEnrichment = false)
        return state
    }

    private fun unnamedDirect(row: dev.ipf.marmotkit.ChatListRowFfi) =
        row.copy(
            groupName = "",
            title = "",
            conversationKind = ChatConversationKindFfi.DIRECT,
        )

    private fun directRow(groupIdHex: String): PresentedChatRowFfi =
        presentedRow(groupIdHex).let {
            it.copy(row = unnamedDirect(it.row))
        }

    private fun directGroup(groupIdHex: String) = group(groupIdHex).copy(name = "")

    private fun roster(peer: String) = listOf(member(ACCOUNT_HEX, local = true), member(peer, local = false))

    /** Serves direct-chat reads, counts creations and can hold the account-wide index open. */
    private inner class DirectChatNative {
        val creates = AtomicInteger()
        val indexReads = AtomicInteger()
        val rowReads = CopyOnWriteArrayList<String>()
        val rowReadFailures = AtomicInteger()

        @Volatile var indexStalls = false

        @Volatile var indexedOlderChat = false

        @Volatile var rowStalls = false

        @Volatile var rowGate: CompletableDeferred<Unit>? = null

        @Volatile var detailsGate: CompletableDeferred<Unit>? = null

        /** How many reads have reached a held gate. */
        val held = AtomicInteger()

        /** Waits on [gate] when a test holds one, counting the read that reached it. */
        private suspend fun pass(gate: CompletableDeferred<Unit>?) {
            if (gate == null) return
            held.incrementAndGet()
            gate.await()
        }

        val engine: MarmotInterface =
            object : MarmotInterface by unavailable() {
                /** No direct chat is indexed; optionally never answers. */
                override suspend fun existingDirectConversation(
                    accountRef: String,
                    peerAccountId: String,
                ): ExistingDirectConversationFfi? {
                    indexReads.incrementAndGet()
                    if (indexStalls) awaitCancellation()
                    return if (indexedOlderChat && peerAccountId == PEER_B) {
                        ExistingDirectConversationFfi(
                            groupIdHex = OLDER,
                            reusable = true,
                            lifecycleState = GroupLifecycleStateFfi.STABLE,
                            selfMembership = SelfMembershipFfi.MEMBER,
                            pendingConfirmation = false,
                            leaveRequestPending = false,
                            disbanding = false,
                            archived = false,
                            activitySortAt = directRow(OLDER).row.activitySortAt,
                        )
                    } else {
                        null
                    }
                }

                /** Serves the keyed row, optionally failing, stalling or waiting first. */
                override suspend fun presentedChatListRow(
                    accountRef: String,
                    groupIdHex: String,
                ): PresentedChatRowFfi {
                    rowReads += groupIdHex
                    check(rowReadFailures.getAndDecrement() <= 0) { "row read failed" }
                    if (rowStalls) awaitCancellation()
                    pass(rowGate)
                    return directRow(groupIdHex)
                }

                /** Serves the direct chat's members, optionally waiting first. */
                override suspend fun groupDetails(
                    accountRef: String,
                    groupIdHex: String,
                ): GroupDetailsFfi {
                    pass(detailsGate)
                    return details(groupIdHex, if (groupIdHex == LOADED) PEER_A else PEER_B)
                }

                override suspend fun startDirectConversationWithOptions(
                    accountRef: String,
                    peerAccountId: String,
                    options: DirectConversationOptionsFfi,
                ): String {
                    creates.incrementAndGet()
                    error("a known direct chat must not be created again")
                }
            }

        private fun details(
            groupIdHex: String,
            peer: String,
        ) = GroupDetailsFfi(
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = groupIdHex,
                    protocolProfile = AppProtocolProfileFfi.CURRENT,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 0uL,
                    memberCount = 2u,
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
            group = directGroup(groupIdHex),
            members =
                listOf(
                    GroupMemberDetailsFfi(ACCOUNT_HEX, ACCOUNT_REF, true, true, true, "npub1me", "Me"),
                    GroupMemberDetailsFfi(peer, null, false, false, false, "npub1peer", "Peer"),
                ),
        )

        private fun unavailable() =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "toString" -> "DirectChatNative"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> error("unexpected native call: ${method.name}")
                }
            } as MarmotInterface
    }

    private companion object {
        const val WAIT_MS = 5_000L
        const val OLDER_NAME = "Grace"
        val LOADED = "c2".repeat(32)
        val OLDER = "c3".repeat(32)
    }
}
