package dev.ipf.whitenoise.android.ui.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickAccountSwitchTransitionTest {
    /** Reject the superseded selection even when the source becomes the target again. */
    @Test fun rapidAtoBtoARejectsTheSupersededBActivation() {
        val staleB = request(3L, ACCOUNT_B)
        val currentA = request(4L, ACCOUNT_A).copy(sourceAccountRef = ACCOUNT_B)
        assertTrue(
            quickAccountSwitchRequestDisposition(ACCOUNT_A, staleB, ACCOUNT_A) ==
                QuickAccountSwitchRequestDisposition.CancelPendingToCurrent,
        )
        assertTrue(
            quickAccountSwitchRequestDisposition(ACCOUNT_A, staleB, ACCOUNT_B) ==
                QuickAccountSwitchRequestDisposition.Ignore,
        )
        assertTrue(quickAccountSwitchRequestIsCurrent(staleB, 3L, ACCOUNT_B))
        assertFalse(quickAccountSwitchRequestIsCurrent(currentA, 3L, ACCOUNT_B))
        assertTrue(quickAccountSwitchRequestIsCurrent(currentA, 4L, ACCOUNT_A))
        assertFalse(quickAccountSwitchOwnsTargetFrame(currentA, ACCOUNT_B, targetLocallyReady = true))
        assertTrue(quickAccountSwitchOwnsTargetFrame(currentA, ACCOUNT_A, targetLocallyReady = true))
    }

    /** Only the matching request can bypass the navigation reset on the first frame. */
    @Test fun rapidAtoBtoCAdmitsOnlyTheReadyCFrame() {
        val current = request(5L, "account-c")
        assertFalse(quickAccountSwitchRequestIsCurrent(current, 4L, ACCOUNT_B))
        assertFalse(quickAccountSwitchOwnsTargetFrame(current, ACCOUNT_B, targetLocallyReady = true))
        assertFalse(quickAccountSwitchOwnsTargetFrame(current, "account-c", targetLocallyReady = false))
        assertTrue(quickAccountSwitchOwnsTargetFrame(current, "account-c", targetLocallyReady = true))
    }

    /** The first visible list must be bound to the active account and have a local snapshot. */
    @Test fun onlyAnAccountOwnedCompletedLocalSnapshotIsReady() {
        assertTrue(
            quickAccountSwitchTargetLocallyReady(
                controllerAccountRef = ACCOUNT_B,
                activeAccountRef = ACCOUNT_B,
                hasLoadedLocalSnapshot = true,
            ),
        )
        assertFalse(
            quickAccountSwitchTargetLocallyReady(
                controllerAccountRef = ACCOUNT_A,
                activeAccountRef = ACCOUNT_B,
                hasLoadedLocalSnapshot = true,
            ),
        )
        assertFalse(
            quickAccountSwitchTargetLocallyReady(
                controllerAccountRef = ACCOUNT_B,
                activeAccountRef = ACCOUNT_B,
                hasLoadedLocalSnapshot = false,
            ),
        )
    }

    /** Builds a switch request from [ACCOUNT_A] to [target]. */
    private fun request(
        requestId: Long,
        target: String,
    ) = QuickAccountSwitchTransition(requestId, ACCOUNT_A, target)

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
    }
}
