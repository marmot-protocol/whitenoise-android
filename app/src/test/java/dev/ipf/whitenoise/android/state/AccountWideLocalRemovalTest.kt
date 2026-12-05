package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Full-list reads share the actual controller deletion's admission and native-commit boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class AccountWideLocalRemovalTest {
    private val controllers = mutableListOf<ChatsController>()

    @After fun closeControllers() = controllers.forEach(ChatsController::onCleared)

    @Test fun offWindowDeleteKeepsNewReadsBehindNativeCommit() =
        runLocalGroupDeleteTest(controllers) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var reads = 0
            val fixture = heldRemovalFixture(entered, release, onRead = { reads++ }, includeSurvivor = true)
            // The native presented read owns this row, while the retained window now only holds survivor.
            fixture.controller.applyChatListSubscriptionUpdate(
                LOCAL_DELETE_ACCOUNT,
                dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi.RemoveRow(
                    dev.ipf.marmotkit.ChatListUpdateTriggerFfi.REMOVED,
                    LOCAL_DELETE_GROUP,
                ),
            )
            fixture.controller.applyChatListRow(chatRow(SURVIVOR))
            val original = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
            assertTrue(original.chatListItems(emptyList()).any { it.id == LOCAL_DELETE_GROUP })
            val deletion = async { fixture.controller.deleteGroupLocalFromChatList(LOCAL_DELETE_GROUP) }
            val replacement =
                async {
                    entered.await()
                    fixture.controller.readAccountWideForwardTargets()
                }
            try {
                entered.await()
                testScheduler.runCurrent()
                assertFalse(original.hasCurrentMembership)
                assertFalse(replacement.isCompleted)
                assertEquals(1, reads)
                release.complete(Unit)
                assertTrue(deletion.await())
                replacement.await()
                val fresh = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
                assertEquals(listOf(SURVIVOR), fresh.chatListItems(emptyList()).map { it.id })
            } finally {
                release.complete(Unit)
                deletion.cancelAndJoin()
                replacement.cancelAndJoin()
            }
        }

    @Test fun failedNativeDeleteReleasesReaderAndRestoresRetainedRow() =
        runLocalGroupDeleteTest(controllers) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fixture = heldRemovalFixture(entered, release, beforeCommit = { error("delete rejected") })
            val deletion = async { fixture.controller.deleteGroupLocalFromChatList(LOCAL_DELETE_GROUP) }
            try {
                entered.await()
                assertFalse(fixture.controller.containsGroup(LOCAL_DELETE_GROUP))
                val replacement = async { fixture.controller.readAccountWideForwardTargets() }
                testScheduler.runCurrent()
                assertFalse(replacement.isCompleted)
                release.complete(Unit)
                assertFalse(deletion.await())
                replacement.await()
                assertTrue(fixture.controller.containsGroup(LOCAL_DELETE_GROUP))
                val fresh = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
                assertTrue(fresh.chatListItems(emptyList()).any { it.id == LOCAL_DELETE_GROUP })
            } finally {
                release.complete(Unit)
                deletion.cancelAndJoin()
            }
        }

    @Test fun cancelledNativeDeleteRollsBackAndReleasesSnapshotAdmission() =
        runLocalGroupDeleteTest(controllers) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fixture = heldRemovalFixture(entered, release)
            val deletion = async { fixture.controller.deleteGroupLocalFromChatList(LOCAL_DELETE_GROUP) }
            try {
                entered.await()
                val replacement = async { fixture.controller.readAccountWideForwardTargets() }
                testScheduler.runCurrent()
                assertFalse(replacement.isCompleted)
                deletion.cancelAndJoin()
                replacement.await()
                assertTrue(fixture.controller.containsGroup(LOCAL_DELETE_GROUP))
                val fresh = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
                assertTrue(fresh.chatListItems(emptyList()).any { it.id == LOCAL_DELETE_GROUP })
            } finally {
                deletion.cancelAndJoin()
                release.complete(Unit)
            }
        }

    @Test fun deletionDuringAnInFlightFullReadInvalidatesItsPreDeleteRows() =
        runLocalGroupDeleteTest(controllers) {
            val readEntered = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val nativeEntered = CompletableDeferred<Unit>()
            val fixture = fixtureWithHeldRead(readEntered, releaseRead, nativeEntered)
            val reading = async { fixture.controller.loadAccountWideForwardTargets() }
            var deletion: kotlinx.coroutines.Deferred<Boolean>? = null
            try {
                readEntered.await()
                assertFalse(reading.isCompleted)
                val pending = async { fixture.controller.deleteGroupLocalFromChatList(LOCAL_DELETE_GROUP) }
                deletion = pending
                nativeEntered.await()
                assertFalse(reading.isCompleted)
                assertTrue(pending.await())
                releaseRead.complete(Unit)
                val old = requireNotNull(reading.await())
                assertFalse(old.hasCurrentMembership)
                assertTrue(old.items().isEmpty())
                // The deletion is known, so the pre-delete read stays complete without the deleted chat.
                assertTrue(old.coversCurrentMembership)
                assertEquals(listOf(SURVIVOR), old.chatListItems(emptyList()).map { it.id })
                val fresh = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
                assertEquals(listOf(SURVIVOR), fresh.chatListItems(emptyList()).map { it.id })
            } finally {
                releaseRead.complete(Unit)
                reading.cancelAndJoin()
                deletion?.cancelAndJoin()
            }
        }

    /** A chat entering the window keeps an earlier read complete, while an ambiguous native removal ends it. */
    @Test fun additionsKeepAFullReadCompleteAndAnAmbiguousRemovalEndsIt() =
        runTest {
            val fixture =
                localGroupDeleteFixture(
                    controllers,
                    configureState = { state, _ ->
                        state.liveSubscriptionOverrides.chatList =
                            reader { listOf(presentedRow(LOCAL_DELETE_GROUP), presentedRow(SURVIVOR)) }
                    },
                )
            val read = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
            fixture.controller.applyChatListRow(chatRow(ARRIVAL))
            assertFalse("membership did change", read.hasCurrentMembership)
            assertTrue("an addition keeps the read complete", read.coversCurrentMembership)
            assertTrue(read.chatListItems(emptyList()).any { it.id == SURVIVOR })

            fixture.controller.applyChatListSubscriptionUpdate(
                LOCAL_DELETE_ACCOUNT,
                dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi.RemoveRow(
                    dev.ipf.marmotkit.ChatListUpdateTriggerFfi.REMOVED,
                    ARRIVAL,
                ),
            )
            assertFalse("a removal of unknown cause ends the proof", read.coversCurrentMembership)
            assertEquals(emptyList<String>(), read.chatListItems(emptyList()).map { it.id })
        }

    /**
     * #3586: a read keeps preparing the unread filter while the window only holds chats it presented, and stops
     * once the window holds a chat it never saw, which a later eviction would otherwise lose, or loses one ambiguously.
     */
    @Test fun aReadPreparesTheWindowUntilItMissesARetainedChatOrLosesOne() =
        runTest {
            val fixture =
                localGroupDeleteFixture(
                    controllers,
                    configureState = { state, _ ->
                        state.liveSubscriptionOverrides.chatList =
                            reader { listOf(presentedRow(LOCAL_DELETE_GROUP), presentedRow(SURVIVOR)) }
                    },
                )
            val read = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
            assertTrue(read.preparesCurrentWindow)
            fixture.controller.applyChatListRow(chatRow(SURVIVOR))
            assertTrue("a presented chat entering the window keeps it serving", read.preparesCurrentWindow)

            fixture.controller.applyChatListRow(chatRow(ARRIVAL))
            assertTrue("an addition keeps the read complete", read.coversCurrentMembership)
            assertFalse("but the read never saw the new chat", read.preparesCurrentWindow)

            fixture.controller.applyChatListSubscriptionUpdate(
                LOCAL_DELETE_ACCOUNT,
                dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi.RemoveRow(
                    dev.ipf.marmotkit.ChatListUpdateTriggerFfi.REMOVED,
                    ARRIVAL,
                ),
            )
            assertFalse("a removal of unknown cause ends it", read.preparesCurrentWindow)
            val fresh = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
            assertTrue("a read presenting every retained chat serves again", fresh.preparesCurrentWindow)
        }

    /**
     * #3586: a chat restored after a failed local deletion stays hidden from the earlier read by id, so it needs a
     * fresh read.
     */
    @Test fun aChatRestoredAfterAFailedLocalDeletionNeedsAFreshRead() =
        runLocalGroupDeleteTest(controllers) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fixture = heldRemovalFixture(entered, release, beforeCommit = { error("delete rejected") })
            val read = requireNotNull(fixture.controller.loadAccountWideForwardTargets())
            assertTrue(read.preparesCurrentWindow)
            val deletion = async { fixture.controller.deleteGroupLocalFromChatList(LOCAL_DELETE_GROUP) }
            try {
                entered.await()
                release.complete(Unit)
                assertFalse(deletion.await())
                assertTrue(fixture.controller.containsGroup(LOCAL_DELETE_GROUP))
                assertFalse(read.preparesCurrentWindow)
            } finally {
                release.complete(Unit)
                deletion.cancelAndJoin()
            }
        }

    /** The first native response captures rows before deletion, then returns them only after release. */
    private fun TestScope.fixtureWithHeldRead(
        readEntered: CompletableDeferred<Unit>,
        releaseRead: CompletableDeferred<Unit>,
        nativeEntered: CompletableDeferred<Unit>,
    ): LocalGroupDeleteFixture =
        localGroupDeleteFixture(
            controllers,
            beforeDelete = { nativeEntered.complete(Unit) },
            configureState = { state, present ->
                state.liveSubscriptionOverrides.chatList =
                    reader {
                        val rows =
                            if (present.get()) {
                                listOf(presentedRow(LOCAL_DELETE_GROUP), presentedRow(SURVIVOR))
                            } else {
                                listOf(presentedRow(SURVIVOR))
                            }
                        if (!readEntered.isCompleted) {
                            readEntered.complete(Unit)
                            releaseRead.await()
                        }
                        rows
                    }
            },
        )

    private fun TestScope.heldRemovalFixture(
        entered: CompletableDeferred<Unit>,
        release: CompletableDeferred<Unit>,
        beforeCommit: () -> Unit = {},
        onRead: () -> Unit = {},
        includeSurvivor: Boolean = false,
    ): LocalGroupDeleteFixture =
        localGroupDeleteFixture(
            controllers,
            beforeDelete = {
                entered.complete(Unit)
                release.await()
                beforeCommit()
            },
            configureState = { state, present ->
                state.liveSubscriptionOverrides.chatList =
                    reader {
                        onRead()
                        val target = if (present.get()) listOf(presentedRow(LOCAL_DELETE_GROUP)) else emptyList()
                        if (includeSurvivor) target + presentedRow(SURVIVOR) else target
                    }
            },
        )

    private fun reader(read: suspend () -> List<dev.ipf.marmotkit.PresentedChatRowFfi>) =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, _ -> error("not used") },
            openChats = { _, _ -> error("not used") },
            presentedChatList = { _, _ -> read() },
        )

    private companion object {
        val SURVIVOR = "c1".repeat(16)
        val ARRIVAL = "d1".repeat(16)
    }
}
