package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineThreadRefFfi
import dev.ipf.whitenoise.android.core.THREAD_MESSAGE_KIND
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds.SENDER_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A profile opened from a chat may show the person's newest message on its first frame only from what that chat has
 * loaded, and never one the chat itself would not show (#6403).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class LoadedGroupMemberMessageTest {
    private val older = hydratedRecord(hexId(1), 10uL, "older", SENDER_ID)
    private val newest = hydratedRecord(hexId(2), 20uL, "newest", SENDER_ID)
    private val someoneElses = hydratedRecord(hexId(3), 30uL, "not theirs", "ee".repeat(32))

    /** The newest message of this person wins over an older one and over a newer one from someone else. */
    @Test
    fun answersWithThePersonsNewestLoadedMessage() =
        withOpenChat(listOf(older, newest, someoneElses)) {
            assertEquals(newest.messageIdHex, loadedMessageId())
        }

    /** A reply the transcript keeps inside the agent's own thread can never be the profile preview. */
    @Test
    fun neitherTheLoadedNorTheStoredAnswerQuotesAnAgentOwnThreadReply() {
        val hidden =
            newest.copy(
                kind = THREAD_MESSAGE_KIND,
                thread = TimelineThreadRefFfi(hexId(4), hexId(4)),
                tags =
                    listOf(
                        MessageTagFfi(listOf("K", AgentItemReader.ITEM_KIND.toString())),
                        MessageTagFfi(listOf("P", SENDER_ID)),
                    ),
            )
        val page = TimelinePageFfi(listOf(older, hidden), hasMoreBefore = false, hasMoreAfter = false)

        withOpenChat(page.messages) {
            assertEquals(older.messageIdHex, loadedMessageId())
        }
        runBlocking {
            val stored =
                readLatestGroupMemberMessage(GROUP_ID, SENDER_ID, emptySet(), System.currentTimeMillis()) { page }
            assertEquals(older.messageIdHex, (stored as ProfileGroupLastMessageResult.Found).messageIdHex)
        }
    }

    /** A deletion this device just made hides the message before MDK reports it back. */
    @Test
    fun aMessageBeingDeletedIsNotOffered() =
        withOpenChat {
            deletedMessageIds = setOf(newest.messageIdHex)
            assertEquals(older.messageIdHex, loadedMessageId())
        }

    /** A message its sender deleted stays out even while its row is still loaded. */
    @Test
    fun aDeletedMessageIsNotOffered() =
        withOpenChat(listOf(older, newest.copy(deleted = true))) {
            assertEquals(older.messageIdHex, loadedMessageId())
        }

    /** "Delete for me" applies to the profile as well. */
    @Test
    fun aHiddenMessageIsNotOffered() =
        withOpenChat {
            assertTrue(appState.hideMessageForMe(ACCOUNT_REF, GROUP_ID, newest.messageIdHex))
            assertEquals(older.messageIdHex, loadedMessageId())
        }

    /** A disappearing message is offered until its deadline and never after it. */
    @Test
    fun anExpiredMessageIsNotOffered() {
        val deadlineSeconds = System.currentTimeMillis() / 1_000L + 3_600L
        val expiring =
            newest.copy(direction = "sent", retentionSeconds = 60uL, retentionExpiresAt = deadlineSeconds.toULong())
        withOpenChat(listOf(older, expiring)) {
            assertEquals(expiring.messageIdHex, loadedMessageId(nowMillis = deadlineSeconds * 1_000L - 1L))
            assertEquals(older.messageIdHex, loadedMessageId(nowMillis = deadlineSeconds * 1_000L))
        }
    }

    /** Nothing from a blocked person is offered, nor from anyone while the block list is unknown. */
    @Test
    fun aBlockedPersonsMessageIsNotOffered() =
        withOpenChat {
            appState.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(2uL, listOf(BlockedUserFfi(SENDER_ID, isPrivate = false, createdAtMs = 1L))),
                ACCOUNT_REF,
            )
            assertNull(loadedMessageId())
            appState.runtimeMirrors.blocks.stop()
            assertNull(loadedMessageId())
        }

    /** A chat this account left or was removed from offers nothing. */
    @Test
    fun aChatThisAccountLeftOffersNothing() =
        listOf(SelfMembershipFfi.LEFT, SelfMembershipFfi.REMOVED).forEach { membership ->
            withOpenChat {
                applyGroupStateForTest(group.copy(selfMembership = membership))
                assertNull(membership.name, loadedMessageId())
            }
        }

    /** The confirming search neither runs for a departed group nor publishes what it read while the account left. */
    @Test
    fun theConfirmingSearchAnswersNothingForADepartedGroup() =
        runBlocking {
            var reads = 0
            var leaveDuringRead: (() -> Unit)? = null
            val message =
                hydratedRecord(
                    ConversationActionFixtures.MESSAGE_ID,
                    20uL,
                    "newest",
                    ConversationActionFixtures.TARGET_ID,
                ).copy(groupIdHex = ConversationActionFixtures.GROUP_ID)
            val appState =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, _ ->
                        check(name == "timelineMessages") { "unexpected native call: $name" }
                        reads++
                        leaveDuringRead?.invoke()
                        TimelinePageFfi(listOf(message), hasMoreBefore = false, hasMoreAfter = false)
                    },
                    marmotIoDispatcher = Dispatchers.Unconfined,
                )
            val account = ConversationActionFixtures.TARGET_REF
            appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), account)
            val context =
                ProfileGroupContext(account, ConversationActionFixtures.GROUP_ID, ConversationActionFixtures.TARGET_ID)
            val controller = ConversationActionFixtures.controller(appState)
            appState.attachConversationController(controller)
            val member = controller.group
            try {
                val present = appState.findLatestGroupMemberMessage(context)
                assertTrue(present is ProfileGroupLastMessageResult.Found)

                leaveDuringRead = {
                    controller.applyGroupStateForTest(member.copy(selfMembership = SelfMembershipFfi.LEFT))
                }
                assertEquals(ProfileGroupLastMessageResult.Exhausted, appState.findLatestGroupMemberMessage(context))
                assertEquals(2, reads)

                assertEquals(ProfileGroupLastMessageResult.Exhausted, appState.findLatestGroupMemberMessage(context))
                assertEquals(2, reads)
            } finally {
                controller.onCleared()
                appState.runtimeMirrors.blocks.stop()
            }
        }

    /** The sender's profile can read local history while a cold roster is held or fails. */
    @Test
    fun coldOrFailedRosterDoesNotWithholdReadableHistory() =
        runBlocking {
            val account = ConversationActionFixtures.TARGET_REF
            val member = ConversationActionFixtures.TARGET_ID
            val groupId = ConversationActionFixtures.GROUP_ID
            val message = hydratedRecord(hexId(9), 20uL, "readable history", member).copy(groupIdHex = groupId)
            val state =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, _ ->
                        check(name == "timelineMessages")
                        TimelinePageFfi(listOf(message), hasMoreBefore = false, hasMoreAfter = false)
                    },
                    activeAccountRef = account,
                    marmotIoDispatcher = Dispatchers.Unconfined,
                )
            val rosterStarted = CompletableDeferred<Unit>()
            val finishRoster = CompletableDeferred<Unit>()
            val controller =
                ConversationController(
                    state,
                    StateRecords.groupRecord(groupIdHex = groupId, nostrGroupIdHex = hexId(4), name = "Cold group"),
                    initialMemberSnapshot = null,
                    groupRosterReader = { _, _ ->
                        rosterStarted.complete(Unit)
                        finishRoster.await()
                        error("unavailable roster")
                    },
                )
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), account)
            state.attachConversationController(controller)
            val context = ProfileGroupContext(account, groupId, member)
            val expected = ProfileGroupLastMessageResult.Found(message.messageIdHex, 20uL, "readable history", null)
            val fetching = launch { controller.retryMembers() }
            try {
                withTimeout(5_000) { rosterStarted.await() }
                assertFalse(controller.isSelfMember)
                assertFalse(controller.membersVerified)
                assertEquals(expected, state.findLatestGroupMemberMessage(context))
                finishRoster.complete(Unit)
                fetching.join()
                assertFalse(controller.membersVerified)
                assertEquals(expected, state.findLatestGroupMemberMessage(context))
            } finally {
                fetching.cancel()
                controller.onCleared()
                state.runtimeMirrors.blocks.stop()
            }
        }

    /** A held batch "Delete for me" keeps its message out of the search, whether admitted before or during the read. */
    @Test
    fun theConfirmingSearchNeverAnswersWithAMessageBeingHidden() =
        runBlocking {
            val (earlier, pending) =
                listOf(ConversationActionFixtures.MESSAGE_ID to "earlier", hexId(9) to "pending")
                    .mapIndexed { index, entry ->
                        hydratedRecord(
                            entry.first,
                            20uL + index.toUInt(),
                            entry.second,
                            ConversationActionFixtures.TARGET_ID,
                        ).copy(groupIdHex = ConversationActionFixtures.GROUP_ID)
                    }
            var reads = 0
            var duringRead: (() -> Unit)? = null
            val appState =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, _ ->
                        check(name == "timelineMessages") { "unexpected native call: $name" }
                        reads++
                        duringRead?.invoke()
                        TimelinePageFfi(listOf(earlier, pending), hasMoreBefore = false, hasMoreAfter = false)
                    },
                    marmotIoDispatcher = Dispatchers.Unconfined,
                )
            val account = ConversationActionFixtures.TARGET_REF
            appState.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, emptyList()), account)
            val context =
                ProfileGroupContext(account, ConversationActionFixtures.GROUP_ID, ConversationActionFixtures.TARGET_ID)
            val controller = ConversationActionFixtures.controller(appState)
            appState.attachConversationController(controller)
            val held = controller.batchDeletePresentation.pendingLocalHideIds

            /** The message the confirming search currently answers with. */
            suspend fun answer(): String {
                val found = appState.findLatestGroupMemberMessage(context) as ProfileGroupLastMessageResult.Found
                return found.messageIdHex
            }

            try {
                held.value = setOf(pending.messageIdHex)
                assertEquals(earlier.messageIdHex, answer())
                assertEquals(1, reads)

                held.value = emptySet()
                duringRead = { held.value = setOf(pending.messageIdHex) }
                assertEquals(earlier.messageIdHex, answer())
                assertEquals(3, reads)
            } finally {
                controller.onCleared()
                appState.runtimeMirrors.blocks.stop()
            }
        }

    /**
     * The first frame runs during composition, so it never opens the hidden-message store. A hide written only to
     * the store shows that: the asynchronous lookup reads it, while the first frame relies on what is in memory.
     */
    @Test
    fun theFirstFrameDoesNotReadTheHiddenMessageStore() =
        withOpenChat {
            assertTrue(
                MessageHidePreferences.hideMessage(
                    appState.hiddenMessagesStore,
                    ACCOUNT_REF,
                    GROUP_ID,
                    newest.messageIdHex,
                ) != null,
            )

            assertEquals(newest.messageIdHex, loadedMessageId())
            assertEquals(
                setOf(newest.messageIdHex),
                appState.hiddenMessageIdsInGroupOrNull(ACCOUNT_REF, GROUP_ID),
            )
        }

    /** While the chat's visibility is unresolved, the first frame offers nothing and leaves it to the IO read. */
    @Test
    fun unresolvedVisibilityOffersNothingOnTheFirstFrame() =
        withOpenChat {
            val key = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT_REF, GROUP_ID))
            appState.hiddenMessageStoreRecovery().withheldTimelines.value = setOf(key)

            assertNull(loadedMessageId())
        }

    /** Reading older history can leave newer messages unloaded, so the newest one here proves nothing. */
    @Test
    fun aChatScrolledAwayFromItsNewestMessagesOffersNothing() =
        withOpenChat {
            hasMoreAfter = true
            assertNull(loadedMessageId())
        }

    /** Messages of a replaced runtime, another account or a chat that is not open are never offered. */
    @Test
    fun onlyTheOpenChatOfThisAccountAndRuntimeAnswers() =
        withOpenChat {
            assertNull(loadedMessageId(context = CONTEXT.copy(accountRef = "another-account")))
            assertNull(loadedMessageId(context = CONTEXT.copy(groupIdHex = "dd".repeat(32))))
            replaceConversationTestRuntimeOwner(appState)
            assertNull(loadedMessageId())
        }

    /** Opens a chat with [seed] loaded, an empty block list and this account as a member. */
    private fun withOpenChat(
        seed: List<TimelineMessageRecordFfi> = listOf(older, newest),
        exercise: suspend ConversationController.() -> Unit,
    ) = runBlocking {
        withSeededController(seed) { controller ->
            val blocks = controller.appState.runtimeMirrors.blocks
            blocks.install(BlockListSnapshotFfi(1uL, emptyList()), ACCOUNT_REF)
            controller.appState.attachConversationController(controller)
            controller.markAuthoritativeTimelinePublishedForTest()
            try {
                assertTrue(controller.isSelfMember)
                controller.exercise()
            } finally {
                blocks.stop()
            }
        }
    }

    /** The message a profile opened from this chat would show on its first frame, or null for none. */
    private fun ConversationController.loadedMessageId(
        context: ProfileGroupContext = CONTEXT,
        nowMillis: Long = System.currentTimeMillis(),
    ): String? = appState.loadedLatestGroupMemberMessage(context, nowMillis)?.messageIdHex

    private companion object {
        val CONTEXT = ProfileGroupContext(ACCOUNT_REF, GROUP_ID, SENDER_ID)
    }
}
