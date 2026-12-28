package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileMaterializationGateTest {
    /** Ids past the gate wait for a permit, and every one still materializes once permits free up. */
    @Test
    fun manyConcurrentMaterializationsNeverExceedThePermitCount() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val active = AtomicInteger(0)
            val peak = AtomicInteger(0)
            val started = AtomicInteger(0)
            val release = CompletableDeferred<Unit>()
            val appState =
                appState(
                    profileReader = {
                        peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                        started.incrementAndGet()
                        try {
                            release.await()
                        } finally {
                            active.decrementAndGet()
                        }
                        UserProfileMetadataFfi(it, it, null, null, null, null, null)
                    },
                )
            try {
                val ids = (0 until GROUPS).map { "%064x".format(it + 1) }

                ids.forEach(appState.profiles::ensureProfileMaterialized)
                runCurrent()

                assertEquals(PROFILE_MATERIALIZATION_FANOUT, started.get())
                assertEquals(PROFILE_MATERIALIZATION_FANOUT, active.get())
                release.complete(Unit)
                repeat(GROUPS) {
                    runCurrent()
                    shadowOf(Looper.getMainLooper()).idle()
                }

                assertEquals("every id still materializes", GROUPS, started.get())
                assertTrue("peak ${peak.get()} exceeded the gate", peak.get() <= PROFILE_MATERIALIZATION_FANOUT)
                assertTrue(ids.all(appState.profiles::hasCachedPresentation))
            } finally {
                joinScopesAndResetMain(appState)
            }
        }

    @Test
    fun aBurstOfBumpsAdvancesTheGlobalRevisionOnceNowAndOnceAfterTheTurn() {
        val posted = mutableListOf<Runnable>()
        val revisions = ProfileRevisions(maxAccounts = 8, postToMain = { posted += it })

        repeat(100) { revisions.bump("a$it") }

        assertEquals("leading bump only until the turn ends", 1, revisions.global)
        assertEquals(1, posted.size)
        posted.single().run()
        assertEquals("one trailing bump covers the rest of the burst", 2, revisions.global)

        revisions.bump("late")
        assertEquals("a new turn leads again", 3, revisions.global)
    }

    @Test
    fun aSingleBumpAdvancesImmediatelyAndAddsNoTrailingBump() {
        val posted = mutableListOf<Runnable>()
        val revisions = ProfileRevisions(maxAccounts = 8, postToMain = { posted += it })

        revisions.bump("a")
        posted.single().run()

        assertEquals(1, revisions.global)
        assertTrue(revisions.forAccount("a").account > 0)
    }

    private fun appState(profileReader: suspend (String) -> UserProfileMetadataFfi?): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(AccountSummaryFfi("main", ACCOUNT_ID, true, false, false, true, false)),
            activeAccountRef = "main",
            profileReader = profileReader,
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
        )
    }

    private companion object {
        const val GROUPS = 40
        val ACCOUNT_ID = "ff".repeat(32)
    }
}
