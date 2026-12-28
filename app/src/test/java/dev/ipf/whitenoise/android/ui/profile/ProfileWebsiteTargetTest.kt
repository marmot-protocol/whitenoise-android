package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the production target effect with a suspended profile refresh and changing presentation owners. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProfileWebsiteTargetTest {
    @get:Rule val compose = createComposeRule()
    private var state: WhiteNoiseAppState? = null

    /** Stops fixture-owned jobs after composition has finished using the state. */
    @After
    fun close() {
        state?.mutationsScope?.cancel()
    }

    /** Cancelling Alice's refresh must not signal completion to the session now displaying Bob. */
    @Test
    fun targetSwitchDoesNotLeakCancelledRefreshCompletion() {
        val gates = mapOf("alice" to CompletableDeferred<Unit>(), "bob" to CompletableDeferred<Unit>())
        val calls = mutableListOf<String>()
        val app =
            appState {
                calls += it
                gates.getValue(it).await()
            }
        val session = ProfileWebsiteSession()
        val owner = PersonProfileOwner { true }
        var target by mutableStateOf("alice")
        compose.setContent { rememberProfileSheetTarget(app, target, owner, session) }
        compose.runOnIdle {
            assertEquals(listOf("alice"), calls)
            target = "bob"
        }
        compose.runOnIdle {
            assertEquals(listOf("alice", "bob"), calls)
            assertEquals(0, session.refreshes)
            gates.getValue("alice").complete(Unit)
        }
        compose.runOnIdle {
            assertEquals(0, session.refreshes)
            gates.getValue("bob").complete(Unit)
        }
        compose.runOnIdle { assertEquals(1, session.refreshes) }
    }

    /** A new owner and session restart the same target without completing the cancelled owner's refresh. */
    @Test
    fun replacementOwnerAndSessionRestartTheRefresh() {
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val app =
            appState {
                calls++
                release.await()
            }
        val original = ProfileWebsiteSession()
        var session by mutableStateOf(original)
        var owner by mutableStateOf(PersonProfileOwner { true })
        compose.setContent { rememberProfileSheetTarget(app, "alice", owner, session) }
        compose.runOnIdle {
            assertEquals(1, calls)
            owner = PersonProfileOwner { true }
            session = ProfileWebsiteSession()
        }
        compose.runOnIdle {
            assertEquals(2, calls)
            assertEquals(0, original.refreshes)
            assertEquals(0, session.refreshes)
            release.complete(Unit)
        }
        compose.runOnIdle {
            assertEquals(0, original.refreshes)
            assertEquals(1, session.refreshes)
        }
    }

    /** A refresh which throws cancellation itself must not masquerade as a completed refresh. */
    @Test
    fun cancellationDoesNotAdvanceRefreshSignal() {
        val app = appState { throw CancellationException("Profile refresh cancelled") }
        val session = ProfileWebsiteSession()
        val owner = PersonProfileOwner { true }
        compose.setContent { rememberProfileSheetTarget(app, "alice", owner, session) }
        compose.runOnIdle { assertEquals(0, session.refreshes) }
    }

    /** An ordinary failed refresh still prompts a read of whatever metadata remains cached. */
    @Test
    fun failedRefreshAdvancesReadSignal() {
        val app = appState { error("Relay unavailable") }
        val session = ProfileWebsiteSession()
        val owner = PersonProfileOwner { true }
        compose.setContent { rememberProfileSheetTarget(app, "alice", owner, session) }
        compose.runOnIdle { assertEquals(1, session.refreshes) }
    }

    /** A cold identity returning after owner revocation cannot become the displayed target. */
    @Test
    fun revokedOwnerCannotPublishResolvedHex() {
        val resolved = CompletableDeferred<String?>()
        val app = appState(resolve = { resolved.await() }) {}
        val session = ProfileWebsiteSession()
        val owner = PersonProfileOwner { true }
        var shown: String? = null
        compose.setContent { shown = rememberProfileSheetTarget(app, "alice", owner, session) }
        compose.runOnIdle {
            owner.dispose()
            resolved.complete("resolved-alice")
        }
        compose.runOnIdle {
            assertNull(shown)
            assertEquals(0, session.refreshes)
        }
    }

    /** Supplies real app-state readers with controllable identity resolution and relay-refresh completion. */
    private fun appState(
        resolve: suspend (String) -> String? = { it },
        refresh: suspend (String) -> Unit,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = resolve,
            accounts = emptyList(),
            activeAccountRef = "self",
            profileReader = { null },
            profileDisplayNameReader = { null },
            npubPresentationReader = { null },
            profileRefreshRequest = refresh,
            marmotIoDispatcher = Dispatchers.Unconfined,
        ).also { state = it }
}
