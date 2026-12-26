package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Native sign-out needs a cleanup obligation that a restart can read. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
internal class SignOutObligationWriteFailureTest : ExternalSignerSignOutFixture() {
    /** When the journal cannot be written, sign-out stops before any native call and the account stays. */
    @Test
    fun aFailedObligationWriteNeverReachesNativeSignOut() =
        runMainLooperTest {
            val blocker = File(context.noBackupFilesDir, "account-wipe-cleanup")
            blocker.deleteRecursively()
            blocker.writeText("not a directory")
            val state = appState()
            markReady(state)

            assertEquals(SignOutCompletion.AccountCleanupIncomplete, state.signOutActiveAccount())

            assertEquals(0, signOutCalls.get())
            assertTrue(nativePushEnabled)
            assertEquals(accountRef, state.activeAccountRef)
            assertFalse(state.accounts.single().signedOut)
            assertTrue(blocker.delete())
        }
}
