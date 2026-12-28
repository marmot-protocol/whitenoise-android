package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.adoptActivatedMediaUploadSessionEpoch
import dev.ipf.whitenoise.android.state.canQueueMediaForAccount
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.joinScopesAndResetMain
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.mediaUploadSessionEpoch
import dev.ipf.whitenoise.android.state.mediaUploadSessionStillCurrent
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollSnapshot
import dev.ipf.whitenoise.android.ui.conversation.conversationScrollKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Retained conversation ownership across account changes that occur before the shell recomposes. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class ConversationMediaSessionRetentionTest {
    /** Coalesced account switches retire the old media owner while keeping the visible route and scroll anchor. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun coalescedAccountSwitchesReplaceTheConversationSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val accounts =
                listOf(activeAccount(), activeAccount().copy(label = SECOND_ACCOUNT_REF, accountIdHex = "b".repeat(64)))
            val state =
                UiOtherFixtures.appState(
                    ApplicationProvider.getApplicationContext<Context>(),
                    ACCOUNT_REF,
                    accounts = accounts,
                    accountIdHexResolver = { ref -> accounts.firstOrNull { it.label == ref }?.accountIdHex },
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                )
            val holder = MainShellStateHolder(state, SavedStateHandle(), MainShellProcessState(state))
            try {
                val chats = holder.chatsController(ACCOUNT_REF, state.runtimeGeneration)
                val selected =
                    ChatListItem(
                        group = conversationTimelineTestGroup(),
                        latest = null,
                        otherMemberAccount = null,
                        memberCount = 1,
                        memberSnapshot = null,
                    )
                holder.openForTest(selected)
                val scrollKey = conversationScrollKey(ACCOUNT_REF, selected.group.groupIdHex)
                val scroll =
                    ConversationScrollSnapshot(
                        firstVisibleItemIndex = 3,
                        firstVisibleItemScrollOffset = 11,
                        anchorItemId = "message:anchor",
                        anchorMessageIdHex = "anchor",
                    )
                holder.conversationScrollSnapshots[scrollKey] = scroll
                val old =
                    holder.conversationController(selected.group.groupIdHex, ACCOUNT_REF, state.runtimeGeneration) {
                        ConversationController(state, selected.group)
                    }
                val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
                assertTrue(state.setActiveAccount(SECOND_ACCOUNT_REF, preloadPolicy = preload))
                assertTrue(state.setActiveAccount(ACCOUNT_REF, preloadPolicy = preload))
                assertSame(chats, holder.chatsController(ACCOUNT_REF, state.runtimeGeneration))
                val replacement =
                    holder.conversationController(selected.group.groupIdHex, ACCOUNT_REF, state.runtimeGeneration) {
                        ConversationController(state, selected.group)
                    }
                assertNotSame(old, replacement)
                assertSame(selected, holder.selectedChat.value)
                assertEquals(scroll, holder.conversationScrollSnapshots[scrollKey])
            } finally {
                try {
                    holder.release()
                } finally {
                    joinScopesAndResetMain(state)
                }
            }
        }

    /**
     * An unrelated media-session reset before activation replacement (`epoch + 2`) must not arm
     * early-open preservation: both the stale pinned controller and its pending capture file clear.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun extraMediaSessionResetBeforeActivationReplacementClearsPinnedControllerAndCaptures() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val state = twoAccountAppState(context)
            val process = MainShellProcessState(state)
            val captureFile = File.createTempFile("extra-reset-", ".jpg", context.cacheDir)
            try {
                val gen = state.runtimeGeneration
                process.chatsController(ACCOUNT_REF, gen)
                val group = conversationTimelineTestGroup()
                val open =
                    ConversationOpenContext(
                        pinnedAccountRef = SECOND_ACCOUNT_REF,
                        notificationRouteTraceRequestId = 99L,
                    )
                val item = ChatListItem(group, null, null, 2, null)
                val route = ShellRoute.Conversation(SECOND_ACCOUNT_REF, group.groupIdHex, open, item)
                process.shellNavigator.dispatch(ShellNavEvent.CommitNotificationRoute(route))
                val early =
                    process.conversationController(group.groupIdHex, SECOND_ACCOUNT_REF, gen) {
                        ConversationController(state, group, accountRefOverride = SECOND_ACCOUNT_REF)
                    }
                val origin = "$SECOND_ACCOUNT_REF:${group.groupIdHex}"
                process.pendingCameraCaptureFiles.hold(captureFile, Uri.fromFile(captureFile), origin)
                state.switchMediaSessionForTest(null)
                state.switchMediaSessionForTest(SECOND_ACCOUNT_REF)
                process.chatsController(SECOND_ACCOUNT_REF, gen)
                val replacement =
                    process.conversationController(group.groupIdHex, SECOND_ACCOUNT_REF, gen) {
                        ConversationController(state, group)
                    }
                assertNotSame(early, replacement)
                assertFalse("epoch + 2 before replacement must clear pending capture files", captureFile.exists())
            } finally {
                captureFile.delete()
                try {
                    process.release()
                } finally {
                    joinScopesAndResetMain(state)
                }
            }
        }

    /**
     * Preserving an early-opened cross-account notification controller across activation advances its
     * media upload session epoch and keeps its retained send-state maps attached while wiping the prior
     * account; a subsequent sign-out or reset still wipes every retained collection and clears controllers.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun preservedEarlyOpenControllerAdoptsActivationEpochAndKeepsRetainedMaps() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = twoAccountAppState(ApplicationProvider.getApplicationContext())
            val process = MainShellProcessState(state)
            try {
                val gen = state.runtimeGeneration
                process.chatsController(ACCOUNT_REF, gen)
                val groupA = conversationTimelineTestGroup().copy(groupIdHex = "a".repeat(64))
                val groupB = conversationTimelineTestGroup().copy(groupIdHex = "b".repeat(64))
                val prior = retainForAccount(process, state, ACCOUNT_REF, gen, groupA)
                val priorMsg = localTimelineMessage(timelineAppMessage("prior-optimistic"))
                prior.optimisticMessages[priorMsg.id] = priorMsg
                prior.projectedMessageIds += "prior-projected"

                val early = openEarlyNotificationController(process, state, gen, groupB)
                val initialEpoch = early.mediaUploadSessionEpoch
                assertFalse(early.canQueueMediaForAccount(SECOND_ACCOUNT_REF) { true })
                assertInvalidEpochAdoptionsRejected(early, initialEpoch)

                assertTrue(
                    state.setActiveAccount(
                        SECOND_ACCOUNT_REF,
                        preloadPolicy = AccountSwitchPreloadPolicy.STARTUP_RESTORATION,
                    ),
                )
                process.chatsController(SECOND_ACCOUNT_REF, gen)
                val retained = retainForAccount(process, state, SECOND_ACCOUNT_REF, gen, groupB)

                assertSame(early, retained)
                assertEquals(initialEpoch + 1L, retained.mediaUploadSessionEpoch)
                assertEquals(state.mediaUploadSessionEpoch(), retained.mediaUploadSessionEpoch)
                assertTrue(retained.canQueueMediaForAccount(SECOND_ACCOUNT_REF) { true })
                assertTrue(retained.mediaUploadSessionStillCurrent(SECOND_ACCOUNT_REF))
                assertTrue(prior.optimisticMessages.isEmpty())
                assertTrue(prior.projectedMessageIds.isEmpty())
                assertNotSame(prior.optimisticMessages, state.optimisticMessages(ACCOUNT_REF, groupA.groupIdHex))
                assertRetainedCollectionsAttached(state, SECOND_ACCOUNT_REF, groupB.groupIdHex, retained)

                // Sign-out / unrelated full reset still runs clearAll() and replaces the controller.
                val targetMsg = localTimelineMessage(timelineAppMessage("target-optimistic"))
                retained.optimisticMessages[targetMsg.id] = targetMsg
                state.clearInMemoryMediaCaches()
                assertTrue(retained.optimisticMessages.isEmpty())
                assertNotSame(
                    state.optimisticMessages(SECOND_ACCOUNT_REF, groupB.groupIdHex),
                    retained.optimisticMessages,
                )
                assertNotSame(retained, retainForAccount(process, state, SECOND_ACCOUNT_REF, gen, groupB))
            } finally {
                try {
                    process.release()
                } finally {
                    joinScopesAndResetMain(state)
                }
            }
        }

    /** Creates or reuses a conversation controller bound to [accountRef] as in production. */
    private fun retainForAccount(
        process: MainShellProcessState,
        state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        accountRef: String,
        runtimeGeneration: Int,
        group: dev.ipf.marmotkit.AppGroupRecordFfi,
    ): ConversationController =
        process.conversationController(group.groupIdHex, accountRef, runtimeGeneration) {
            val memberId = state.accounts.first { it.label == accountRef }.accountIdHex
            ConversationController(
                state,
                group,
                initialMemberSnapshot =
                    GroupMemberSnapshot(
                        listOf(AppGroupMemberRecordFfi(memberIdHex = memberId, account = accountRef, local = true)),
                    ),
                accountRefOverride = accountRef.takeIf { it != state.activeAccountRef },
            ).apply { membersVerified = true }
        }

    /** Commits an early-opened cross-account notification route and returns its live controller. */
    private fun openEarlyNotificationController(
        process: MainShellProcessState,
        state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        runtimeGeneration: Int,
        group: dev.ipf.marmotkit.AppGroupRecordFfi,
    ): ConversationController {
        val open =
            ConversationOpenContext(
                pinnedAccountRef = SECOND_ACCOUNT_REF,
                notificationRouteTraceRequestId = 101L,
            )
        val route =
            ShellRoute.Conversation(
                SECOND_ACCOUNT_REF,
                group.groupIdHex,
                open,
                ChatListItem(group, null, null, 2, null),
            )
        process.shellNavigator.dispatch(ShellNavEvent.CommitNotificationRoute(route))
        return retainForAccount(process, state, SECOND_ACCOUNT_REF, runtimeGeneration, group)
    }

    /** Verifies narrow epoch handoff rejects multi-step jumps and mismatched prior epochs. */
    private fun assertInvalidEpochAdoptionsRejected(
        controller: ConversationController,
        initialEpoch: Long,
    ) {
        assertFalse(
            "multi-step jump must be rejected before activation",
            controller.adoptActivatedMediaUploadSessionEpoch(initialEpoch, initialEpoch + 2L),
        )
        assertFalse(
            "mismatched previous epoch must be rejected",
            controller.adoptActivatedMediaUploadSessionEpoch(initialEpoch + 1L, initialEpoch + 2L),
        )
        assertEquals(initialEpoch, controller.mediaUploadSessionEpoch)
    }

    /** Verifies every retained send-state collection held by [controller] stays attached to [state]. */
    private fun assertRetainedCollectionsAttached(
        state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
        accountRef: String,
        groupIdHex: String,
        controller: ConversationController,
    ) {
        assertSame(state.optimisticMessages(accountRef, groupIdHex), controller.optimisticMessages)
        assertSame(state.optimisticSendPhases(accountRef, groupIdHex), controller.optimisticSendPhases)
        assertSame(state.durableAcceptanceCallbacks(accountRef, groupIdHex), controller.durableAcceptanceCallbacks)
        assertSame(state.projectedMessageIds(accountRef, groupIdHex), controller.projectedMessageIds)
        assertSame(state.timelineOrderOverrides(accountRef, groupIdHex), controller.localTimelineOrderOverrides)
        assertSame(state.timelineTimestampOverrides(accountRef, groupIdHex), controller.localTimelineTimestampOverrides)
        assertSame(
            state.optimisticSendPositionPreserves(accountRef, groupIdHex),
            controller.optimisticSendPositionPreserves,
        )
        assertSame(state.retentionAtSend(accountRef, groupIdHex), controller.retentionAtSendByMessageId)
        assertSame(
            state.acceptedPendingTextOptimisticIds(accountRef, groupIdHex),
            controller.acceptedPendingTextOptimisticIds,
        )
        assertSame(
            state.pendingProjectionsAwaitingBridge(accountRef, groupIdHex),
            controller.pendingProjectionsAwaitingBridge,
        )
        assertSame(
            state.optimisticCancellationGeneration(accountRef, groupIdHex),
            controller.optimisticCancellationGeneration,
        )
        assertSame(state.retainedMediaUploads(accountRef, groupIdHex), controller.retainedMediaUploads)
        assertSame(state.activeUploadKeys(accountRef, groupIdHex), controller.activeUploadKeys)
    }

    /** Creates an app state with [ACCOUNT_REF] active and [SECOND_ACCOUNT_REF] available. */
    private fun twoAccountAppState(context: Context) =
        listOf(activeAccount(), activeAccount().copy(label = SECOND_ACCOUNT_REF, accountIdHex = "b".repeat(64)))
            .let { accounts ->
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = accounts,
                    accountIdHexResolver = { ref -> accounts.firstOrNull { it.label == ref }?.accountIdHex },
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                )
            }

    /** Builds a running local signer for the account-switch boundary. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, "a".repeat(64))

    private companion object {
        const val ACCOUNT_REF = "warm-resume-account"
        const val SECOND_ACCOUNT_REF = "second-account"
    }
}
