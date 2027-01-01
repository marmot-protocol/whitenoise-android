package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Sign Out & Wipe removes the "Your agent" marks, and does not call itself finished while the disk still has them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
internal class AgentMarkWipeTest : ContactDetailsResidueFixture() {
    /** The marks could not be deleted: the wipe says so, and signing in again waits until a retry has removed them. */
    @Test
    fun aFailedMarkDeletionIsReportedAndFinishedBeforeTheSameKeySignsIn() =
        runMainLooperTest {
            val wiping = appState(active = leaving)
            mark(wiping, leaving)
            mark(wiping, staying)

            failMarkCommits = true
            val completion = checkNotNull(wiping.signOutAndWipeActiveAccount())
            assertFalse("marks left on disk are not a clean wipe", completion.report.clean)
            assertEquals(true, wiping.accountWipeCleanupJournal().pendingFor(leaving)?.contactPending)

            wiped = false
            val restarted = appState(active = staying)
            restarted.setActiveAccount(leaving)
            assertEquals(staying, restarted.activeAccountRef)
            assertEquals(setOf(privateContact), onDisk(leaving))

            failMarkCommits = false
            restarted.setActiveAccount(leaving)
            assertEquals(leaving, restarted.activeAccountRef)
            assertEquals(emptySet<String>(), onDisk(leaving))
            assertNull(restarted.accountWipeCleanupJournal().pendingFor(leaving))
            assertEquals(setOf(privateContact), onDisk(staying))
        }

    /** Marks one agent for [label]. */
    private fun mark(
        state: WhiteNoiseAppState,
        label: String,
    ) = check(state.myAgentsStore.setMine(owner(label), privateContact, mine = true))

    /** What a new process would read for [label]. */
    private fun onDisk(label: String): Set<String> = MyAgentsStore.forContext(application).marked(owner(label))

    private fun owner(label: String) = SettingOwner(label, account(label).accountIdHex)
}
