package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.RelayHealthObservation
import dev.ipf.whitenoise.android.ui.settings.health
import dev.ipf.whitenoise.android.ui.settings.healthRow
import dev.ipf.whitenoise.android.ui.settings.rememberRelaysOverdue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ShellRelayNoticesTest {
    @get:Rule val composeRule = createComposeRule()

    /** A retained, signed-out profile starts with fresh relay state on sign-in. */
    @Test
    fun retainedAccountStartsFreshAfterSignOut() =
        runTest {
            assertSignedOutAccountStartsFresh(selectedAfterSignOut = "bob")
        }

    /** Native sign-out can update the roster while the shell still selects that account. */
    @Test
    fun signOutDropsRelayStateBeforeSelectionClears() =
        runTest {
            assertSignedOutAccountStartsFresh(selectedAfterSignOut = "alice")
        }

    /** The app supplies the very notices the shell keeps, so a route reads the state that outlives it. */
    @Test
    fun routesReadTheNoticesTheShellKeeps() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val alice = UiOtherFixtures.account("alice", "a".repeat(64))
        val appState = UiOtherFixtures.appState(context, alice.label, listOf(alice))
        val holder = MainShellStateHolder(appState, SavedStateHandle())
        try {
            var overdue: MutableState<Boolean>? = null
            composeRule.setContent {
                CompositionLocalProvider(*holder.accountUiLocals()) { overdue = rememberRelaysOverdue(appState) }
            }
            composeRule.waitForIdle()
            val kept = holder.relayNotices.forAccount(alice.label, appState.runtimeGeneration)
            assertSame(kept.relaysOverdue, overdue)
        } finally {
            holder.release()
        }
    }

    /** The shell keeps other signed-in accounts' relay state in the same runtime. */
    private suspend fun assertSignedOutAccountStartsFresh(selectedAfterSignOut: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val alice = UiOtherFixtures.account("alice", "a".repeat(64))
        val bob = UiOtherFixtures.account("bob", "b".repeat(64))
        val signedIn = UiOtherFixtures.appState(context, alice.label, listOf(alice, bob))
        val signedOut =
            UiOtherFixtures.appState(context, selectedAfterSignOut, listOf(alice.copy(signedOut = true), bob))
        val holder = MainShellStateHolder(signedIn, SavedStateHandle())
        try {
            val runtime = signedIn.runtimeGeneration
            assertEquals(runtime, signedOut.runtimeGeneration)
            holder.retainAccountUi(signedIn)
            val previous = holder.relayNotices.forAccount(alice.label, runtime)
            val other = holder.relayNotices.forAccount(bob.label, runtime)
            val before = health(rows = listOf(healthRow("wss://one.example")))
            val after = health(rows = before.rows + healthRow("wss://two.example"))
            previous.readHealth { RelayHealthObservation(before) }
            previous.readHealth { RelayHealthObservation(after) }
            previous.refreshIfDue { true }
            assertFalse(previous.pendingChanges.isEmpty())
            assertFalse(previous.refreshDue())
            previous.relaysOverdue.value = true
            other.relaysOverdue.value = true

            holder.retainAccountUi(signedOut)
            holder.retainAccountUi(signedIn)
            val reactivated = holder.relayNotices.forAccount(alice.label, runtime)
            reactivated.readHealth { RelayHealthObservation(after) }
            assertNotSame(previous, reactivated)
            assertTrue(reactivated.pendingChanges.isEmpty())
            assertTrue(reactivated.refreshDue())
            assertFalse(reactivated.relaysOverdue.value)
            assertTrue(other.relaysOverdue.value)
            assertSame(other, holder.relayNotices.forAccount(bob.label, runtime))
        } finally {
            holder.release()
        }
    }
}
