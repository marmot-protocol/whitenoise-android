package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.PushRegistrationShareStatusFfi
import org.junit.Assert.assertEquals
import org.junit.Test

class PushRegistrationSharingStateTest {
    @Test
    fun pendingOutcomeIsADeferredDurableShareNotAFailure() {
        val outcome =
            stateBShareOutcome().copy(
                status = PushRegistrationShareStatusFfi.PENDING,
                attemptedGroups = 4u,
                succeededGroups = 2u,
                failedGroups = 2u,
                pendingGroups = 2u,
            )
        assertEquals(PushRegistrationSharingState.PendingDurableRetry, pushRegistrationSharingState(outcome))
    }

    @Test
    fun completeOutcomeNeedsNoDeferredShare() {
        val outcome = stateBShareOutcome().copy(attemptedGroups = 4u, succeededGroups = 4u)
        assertEquals(PushRegistrationSharingState.Complete, pushRegistrationSharingState(outcome))
    }
}
