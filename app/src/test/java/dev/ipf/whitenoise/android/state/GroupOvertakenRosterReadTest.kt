package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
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

    /** A change that landed without a reply is recognised although a refresh overtakes the read that looks for it. */
    @Test
    fun aLandedChangeWhoseReplyWasLostIsRecognisedAfterAnOvertakenRead() {
        for (change in Change.entries) {
            exercise {
                afterSending = {
                    overtakes = 1
                    throw MarmotKitException.Runtime("reply lost")
                }
                assertEquals("$change landed", change == Change.INVITE, change.run(controller))
                assertEquals("$change", listOf(change.expected), sent.toList())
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

        /** Records one native change, lets the test act on it, then replies with the current group. */
        private suspend fun reply(
            call: String,
            change: () -> Unit,
        ): GroupMutationResultFfi {
            sent += call
            change()
            val state = native.state()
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

                    /** Gives the member the admin role. */
                    override suspend fun promoteAdminDetailed(
                        accountRef: String,
                        groupIdHex: String,
                        memberRef: String,
                    ) = reply("promote $memberRef") { native.admins += memberRef }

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
