package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Member changes whose read of the group is overtaken by other refreshes, as happens when an invitation lands. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupOvertakenRosterReadTest {
    /** Each kind of change that waited behind another one is sent once although two refreshes overtake its read. */
    @Test
    fun aWaitingChangeIsSentOnceAfterTwoOvertakenReads() {
        for (change in Change.entries) {
            exercise {
                val sent = afterAHeldRemoval(change) { overtakes = 2 }
                assertTrue("$change must be sent on the first try", sent)
                assertEquals("$change", listOf(change.expected), sentAfterHeldRemoval())
                assertEquals("$change must not report a failure", null, controller.lastMutationError)
            }
        }
    }

    /** A removal started from a member's profile reads the group first, and an overtaken read does not refuse it. */
    @Test
    fun aRemovalFromAProfileSurvivesAnOvertakenRead() =
        exercise {
            overtakes = 1
            assertTrue(controller.removeMember(person(CAROL), refreshAuthorityBeforeCommit = true))
            assertEquals(listOf("remove $CAROL"), sent.toList())
        }

    /**
     * A change that landed without a reply is recognised although a refresh overtakes the read that looks for it. Only
     * a removal is not done yet, because MDK takes people off the list before a relay has their removal.
     */
    @Test
    fun aLandedChangeWhoseReplyWasLostIsRecognisedAfterAnOvertakenRead() {
        for (change in Change.entries) {
            exercise {
                afterSending = {
                    overtakes = 1
                    throw MarmotKitException.Runtime("reply lost")
                }
                assertEquals("$change landed", change != Change.REMOVE, change.run(controller))
                assertEquals("$change", listOf(change.expected), sent.toList())
                if (change == Change.REMOVE) assertStillSending(controller)
            }
        }
    }

    /** However many refreshes overtake the read after a lost reply, the removal shows and is announced once. */
    @Test
    fun aRemovalStillBeingSentIsAnnouncedOnceAfterOvertakenReads() {
        for ((name, remove) in removals) {
            for (refreshes in 1 until MAX_ROSTER_AUTHORITY_READS) {
                exercise {
                    afterSending = {
                        overtakes = refreshes
                        throw MarmotKitException.Runtime("reply lost")
                    }
                    assertFalse(name, remove(controller))
                    assertEquals(name, refreshes, overtaken)
                    assertRemovalStillBeingSent(name)
                }
            }
        }
    }

    /** A refresh that began before the removal answers after it. Its old list does not bring the person back. */
    @Test
    fun aRefreshFromBeforeAKeptRemovalChangesNothing() {
        for ((name, remove) in removals) {
            for (kept in SendAcceptDispositionFfi.entries - SendAcceptDispositionFfi.PUBLISHED) {
                exercise {
                    val reading = CompletableDeferred<Unit>()
                    val answer = CompletableDeferred<Unit>()
                    beforeAnswer = {
                        beforeAnswer = {}
                        reading.complete(Unit)
                        answer.await()
                    }
                    val older = async { controller.refreshManagementState() }
                    reading.await()
                    disposition = kept
                    assertFalse("$name $kept", remove(controller))
                    answer.complete(Unit)
                    older.await()
                    assertRemovalStillBeingSent("$name $kept")
                }
            }
        }
    }

    /** A change that waited is sent once after its overtaken reads, and says once that MDK keeps it. */
    @Test
    fun aWaitingChangeThatMdkKeepsIsAnnouncedOnceAfterOvertakenReads() {
        for (change in listOf(Change.REMOVE, Change.MAKE_ADMIN)) {
            exercise {
                val done =
                    afterAHeldRemoval(change) {
                        overtakes = 2
                        disposition = SendAcceptDispositionFfi.COMPLETION_UNKNOWN
                    }
                assertFalse("$change", done)
                assertEquals("$change", 2, overtaken)
                assertEquals("$change", listOf(change.expected), sentAfterHeldRemoval())
                assertStillSending(controller)
                assertEquals("$change: one notice for each change", 2L, controller.appState.transientNotice?.id)
            }
        }
    }

    /** When the member left, or the account lost its rights, during the refreshes, the change is refused as before. */
    @Test
    fun aGroupThatReallyChangedStillRefusesTheChange() {
        val changes = listOf<Harness.() -> Unit>({ native.roster -= CAROL }, { native.admins = listOf(BOB) })
        for (groupChange in changes) {
            for (change in listOf(Change.REMOVE, Change.MAKE_ADMIN)) {
                exercise {
                    val sent =
                        afterAHeldRemoval(change) {
                            overtakes = 2
                            groupChange()
                        }
                    assertFalse("$change", sent)
                    assertTrue("$change must not be sent", sentAfterHeldRemoval().isEmpty())
                    assertRefusal(R.string.toast_group_roster_changed)
                }
            }
        }
    }

    /** When every read is overtaken, nothing is sent and the user is asked to try again, not told of a change. */
    @Test
    fun readsThatNeverApplySendNothingAndAskToTryAgain() {
        for (change in Change.entries) {
            exercise {
                val sent = afterAHeldRemoval(change) { overtakes = Int.MAX_VALUE }
                assertFalse("$change", sent)
                assertTrue("$change must not be sent", sentAfterHeldRemoval().isEmpty())
                assertEquals("$change", MAX_ROSTER_AUTHORITY_READS, overtaken)
                assertRefusal(R.string.error_try_again)
            }
        }
    }

    /** Removing several people reads the group first too, and says the same when no read applies. */
    @Test
    fun removingSeveralPeopleAsksToTryAgainWhenNoReadApplies() =
        exercise {
            overtakes = Int.MAX_VALUE
            assertFalse(controller.removeSelectedMembers(listOf(BOB, CAROL)))
            assertTrue(sent.isEmpty())
            assertEquals(MAX_ROSTER_AUTHORITY_READS, overtaken)
            assertEquals(AppText.Resource(R.string.error_try_again), controller.appState.toast?.detail)
        }

    /** After a removal of several people that no read settled, the next change reads the group before it is sent. */
    @Test
    fun theChangeAfterAnUnreadRemovalReadsTheGroupFirst() =
        exercise {
            overtakes = Int.MAX_VALUE
            assertFalse(controller.removeSelectedMembers(listOf(BOB, CAROL)))
            overtakes = 0
            native.roster -= CAROL
            assertFalse(controller.removeMember(person(CAROL)))
            assertTrue("someone who already left is not sent", sent.isEmpty())
            assertRefusal(R.string.toast_group_roster_changed)
        }

    /** The two ways to remove Carol, alone and together with Bob. */
    private val removals: Map<String, suspend (ConversationController) -> Boolean> =
        mapOf(
            "one person" to { it.removeMember(person(CAROL)) },
            "several people" to { it.removeSelectedMembers(listOf(BOB, CAROL)) },
        )

    /** The member changes that share one queue, and what each sends to native. */
    private enum class Change(
        val expected: String,
        val run: suspend (ConversationController) -> Boolean,
    ) {
        REMOVE("remove $CAROL", { it.removeMember(person(CAROL)) }),
        INVITE("invite $DAN", { it.inviteMembers(listOf(DAN)) }),
        MAKE_ADMIN("promote $CAROL", { it.setMemberAdmin(person(CAROL), admin = true) }),
    }

    /** One open group whose next [overtakes] reads are each overtaken by a refresh, as an open screen makes it. */
    private class Harness(
        scope: CoroutineScope,
    ) : CoroutineScope by scope {
        val native = ScriptedRosterNative(listOf("alice", BOB, CAROL))
        val sent = CopyOnWriteArrayList<String>()

        @Volatile var overtakes = 0

        @Volatile var overtaken = 0

        @Volatile var afterSending: suspend () -> Unit = {}

        @Volatile var beforeAnswer: suspend () -> Unit = {}

        @Volatile var disposition = SendAcceptDispositionFfi.PUBLISHED

        @Volatile private var refreshing = false
        val controller: ConversationController = readyQueuedRemovalController(runtime(), native.roster)

        /** Runs [change] while Bob's removal is held in native, calling [beforeTurn] just before its turn. */
        suspend fun afterAHeldRemoval(
            change: Change,
            beforeTurn: Harness.() -> Unit,
        ): Boolean {
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            afterSending = {
                afterSending = {}
                held.complete(Unit)
                release.await()
                beforeTurn()
            }
            val first = async { controller.removeMember(person(BOB)) }
            held.await()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { change.run(controller) }
            release.complete(Unit)
            assertTrue(first.await())
            return waiting.await()
        }

        /** Everything sent after Bob's removal. */
        fun sentAfterHeldRemoval() = sent.drop(1)

        /** Checks the reason the change was refused for. */
        fun assertRefusal(reason: Int) = assertEquals(AppText.Resource(reason), controller.lastMutationError?.message)

        /** Checks that Carol is off the list, sent once and announced once, also after one more refresh. */
        suspend fun assertRemovalStillBeingSent(message: String) {
            repeat(2) {
                assertEquals(message, 1, sent.size)
                assertFalse(message, controller.members.any { it.memberIdHex == CAROL })
                assertStillSending(controller)
                assertEquals(message, 1L, controller.appState.transientNotice?.id)
                assertTrue(message, controller.refreshManagementState())
            }
        }

        /** Records one native change, lets the test act on it, then replies with the current group. */
        private suspend fun reply(
            call: String,
            change: () -> Unit,
        ): GroupMutationResultFfi {
            sent += call
            change()
            val state = native.state().also { it.summary = it.summary.copy(acceptDisposition = disposition) }
            afterSending()
            return state
        }

        /** The scripted group, with reads that other refreshes can overtake. */
        private fun runtime(): AppMarmotRuntime {
            val delegated = native.runtime().marmot
            val marmot =
                object : MarmotInterface by delegated {
                    /** Makes a whole other refresh while this read is still out, so this read comes back too late. */
                    override suspend fun groupConversationSnapshot(
                        accountRef: String,
                        groupIdHex: String,
                    ): GroupConversationSnapshotFfi {
                        val state = delegated.groupConversationSnapshot(accountRef, groupIdHex)
                        beforeAnswer()
                        if (!refreshing && overtakes > 0) {
                            overtakes -= 1
                            overtaken += 1
                            refreshing = true
                            assertTrue("the other refresh applies", controller.refreshManagementState())
                            refreshing = false
                        }
                        return state
                    }

                    /** Takes the people off the roster. */
                    override suspend fun removeMembersDetailed(
                        accountRef: String,
                        groupIdHex: String,
                        memberRefs: List<String>,
                    ) = reply("remove ${memberRefs.joinToString()}") { native.roster -= memberRefs.toSet() }

                    /** Gives the member the admin role, which this device lists only once a relay has it. */
                    override suspend fun promoteAdminDetailed(
                        accountRef: String,
                        groupIdHex: String,
                        memberRef: String,
                    ) = reply("promote $memberRef") {
                        if (disposition == SendAcceptDispositionFfi.PUBLISHED) native.admins += memberRef
                    }

                    /** Adds the people to the roster. */
                    override suspend fun inviteMembersWithPlan(
                        accountRef: String,
                        groupIdHex: String,
                        memberRefs: List<String>,
                        initialAdminRefs: List<String>,
                    ): InviteMembersWithPlanResultFfi =
                        reply("invite ${memberRefs.joinToString()}") { native.roster += memberRefs }
                            .asTestPlanInviteResult(memberRefs)
                }
            return AppMarmotRuntime("overtaken-roster-read-test", marmot)
        }
    }

    /** Runs [block] on a fresh group and closes it afterwards. */
    private fun exercise(block: suspend Harness.() -> Unit) =
        runBlocking {
            withTimeout(10_000) {
                val harness = Harness(this)
                try {
                    harness.block()
                } finally {
                    harness.controller.onCleared()
                }
            }
        }

    private companion object {
        val BOB = "bb".repeat(32)
        val CAROL = "cc".repeat(32)
        val DAN = "dd".repeat(32)

        /** A member row for [id]. */
        fun person(id: String) = AppGroupMemberRecordFfi(memberIdHex = id, account = null, local = false)
    }
}
