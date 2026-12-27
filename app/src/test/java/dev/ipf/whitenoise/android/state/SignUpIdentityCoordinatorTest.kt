package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.ui.onboarding.SignUpOwner
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignUpIdentityCoordinatorTest {
    /** Controller replacement reuses the first receipt and preserves its original owner. */
    @Test
    fun replacementReconcilesTheCreatedReceiptBeforeAnotherCreation() =
        runTest {
            val coordinator = SignUpIdentityCoordinator()
            val originalOwner = SignUpOwner(runtime = 1, accountRef = null)
            val replacementOwner = SignUpOwner(runtime = 1, accountRef = "other")
            val reconcileRetired: suspend (AccountSummaryFfi) -> Unit = {
                error("The same native runtime still owns the receipt")
            }
            var creations = 0
            val first = coordinator.createOrReuse(originalOwner, reconcileRetired) { account(++creations) }
            val resumed = coordinator.createOrReuse(replacementOwner, reconcileRetired) { account(++creations) }
            assertEquals(first, resumed)
            assertEquals(1, creations)
            assertTrue(coordinator.hasPendingReceipt(replacementOwner))
            val activated =
                coordinator.reconcile(resumed) { retainedOwner ->
                    assertEquals(originalOwner, retainedOwner)
                    SignUpIdentityReconciliation(receiptHandled = true, activated = false)
                }
            assertFalse(activated)
            assertFalse(coordinator.hasPendingReceipt(replacementOwner))
            coordinator.createOrReuse(replacementOwner, reconcileRetired) { account(++creations) }
            assertEquals(2, creations)
        }

    /** Builds a distinct native receipt for each permitted creation. */
    private fun account(index: Int) = stateBAccount("created-$index", index.toString().padStart(64, '0'))
}
