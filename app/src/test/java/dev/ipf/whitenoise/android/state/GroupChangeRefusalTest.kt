package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MissingKeyPackageReasonFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one list of what MDK refuses a change of members or roles with. Removals and role changes ask it whether a change
 * can still be on its way, and invites ask it whether the roster has to be read again.
 */
class GroupChangeRefusalTest {
    private val refusals =
        mapOf(
            MarmotKitException.GroupCatchingUp("group") to GroupChangeRefusal.GROUP_BUSY,
            MarmotKitException.GroupCommitUndelivered("group") to GroupChangeRefusal.GROUP_BUSY,
            MarmotKitException.GroupCommitPending("group") to GroupChangeRefusal.GROUP_BUSY,
            MarmotKitException.MissingKeyPackage("member", MissingKeyPackageReasonFfi.NOT_FOUND) to
                GroupChangeRefusal.INVITEE_UNREACHABLE,
            MarmotKitException.MissingMemberInboxRoute("member") to GroupChangeRefusal.INVITEE_UNREACHABLE,
            MarmotKitException.InvalidKeyPackageEvent("private") to GroupChangeRefusal.INVITEE_UNREACHABLE,
            MarmotKitException.DirectoryLookupIncomplete("member") to GroupChangeRefusal.INVITEE_UNREACHABLE,
            MarmotKitException.NotGroupAdmin("group") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.NotAdmin("group", "member") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.AlreadyAdmin("group", "member") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.MemberNotInGroup("group", "member") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.WouldRemoveLastAdmin("group") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.AdminCannotSelfRemove("group") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.GroupDisbanding("group") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.GroupRemoved("group") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.UnknownGroup("group") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.UnknownAccount("alice") to GroupChangeRefusal.NOT_ALLOWED,
            MarmotKitException.AccountUnlinked("alice") to GroupChangeRefusal.NOT_ALLOWED,
        )

    /** Failures that MDK can also raise after its commit, or that end the call without an answer from it. */
    private val unanswered =
        listOf(
            MarmotKitException.Runtime("private"),
            MarmotKitException.StorageBusy("private"),
            MarmotKitException.AccountWorkerBusy(),
            MarmotKitException.AccountWorkerResponseTimedOut(),
            MarmotKitException.GroupHydrationPending("group"),
            MarmotKitException.TransportClosed(),
            IllegalStateException("private"),
        )

    /** Nothing of a refused change is ever sent, even when the group shows the same change from someone else. */
    @Test
    fun aRefusedChangeIsNotStillBeingSent() {
        for ((failure, refusal) in refusals) {
            assertEquals(failure.javaClass.simpleName, refusal, failure.groupChangeRefusal())
            assertFalse(failure.javaClass.simpleName, groupChangeStillSending(failure, shown = true))
        }
    }

    /** Without an answer the group decides: MDK holds a change that it shows, and no other. */
    @Test
    fun anUnansweredChangeIsStillBeingSentWhenTheGroupShowsIt() {
        for (failure in unanswered) {
            assertNull(failure.javaClass.simpleName, failure.groupChangeRefusal())
            assertTrue(failure.javaClass.simpleName, groupChangeStillSending(failure, shown = true))
            assertFalse(failure.javaClass.simpleName, groupChangeStillSending(failure, shown = false))
        }
    }

    /**
     * A failed invite reads the roster again, except where MDK stopped at the group's state or at the person to invite.
     * A refusal over rights or members means that the roster on screen is old, so it is read again as well.
     */
    @Test
    fun aFailedInviteReadsTheRosterUnlessItCannotHaveChanged() {
        for ((failure, refusal) in refusals) {
            assertEquals(
                failure.javaClass.simpleName,
                refusal == GroupChangeRefusal.NOT_ALLOWED,
                canReconcileInviteReply(nativeInvoked = true, absentBefore = true, failure),
            )
        }
        for (failure in unanswered) {
            assertTrue(
                failure.javaClass.simpleName,
                canReconcileInviteReply(nativeInvoked = true, absentBefore = true, failure),
            )
        }
    }
}
