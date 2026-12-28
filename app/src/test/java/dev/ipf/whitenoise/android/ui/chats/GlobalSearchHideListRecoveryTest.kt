package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.ipf.whitenoise.android.state.HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS
import dev.ipf.whitenoise.android.state.LockableHiddenMessageStore
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * A message search left open on its own lists a chat's matches once that chat's unreadable "Delete for me" list
 * opens again (#5909). Only search is mounted, so its own registration keeps the scheduled reread going, and that
 * reread alone must bring the match in, with the query unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class GlobalSearchHideListRecoveryTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = TestScope()
    private val store = LockableHiddenMessageStore(keySeed = 71)

    /** Installs the lockable key and starts from an empty hidden-message store. */
    @Before
    fun installLockableKey() = store.install()

    /** Ends the fixture scope, removes the sealed payload and restores the shared test keys. */
    @After
    fun restoreKeys() {
        scope.cancel()
        store.restore()
    }

    /** A search that found nothing while the hide list was unreadable lists the match after a scheduled reread. */
    @Test
    fun mountedSearchListsTheMatchOnceTheHideListRecovers() {
        store.seal(ACTION_ACCOUNT, ACTION_TARGET, setOf("e7".repeat(32)))
        store.locked.set(true)
        val model = OffWindowActionFixture(scope, nativeFolderReads = true)
        val match = timelineRecord(MATCH, 20uL, "Quarterly report").copy(groupIdHex = ACTION_TARGET)
        model.timelineResults = timelinePage(match)
        var session: GlobalSearchResultsController? = null
        rule.setContent {
            val results =
                rememberGlobalSearchResults(
                    appState = model.state,
                    account = ACTION_ACCOUNT,
                    query = GlobalSearchResultsQuery(needle = "report"),
                    enabled = true,
                )
            SideEffect { session = results }
        }
        // Past the first retry round, so the reread keeps going only because search is mounted. The empty first
        // page's probe and the change observer's open retries all run meanwhile, while the store is still locked.
        val firstRound = HIDDEN_MESSAGE_STORE_RETRY_DELAYS_MILLIS.size
        awaitSteps("a reread after the first round") { store.backgroundKeyReads.get() > firstRound }
        assertTrue("an unreadable hide list withholds the match", checkNotNull(session).state.results.isEmpty())
        val queriesBeforeRecovery = model.timelineQueries.size

        store.locked.set(false)
        awaitSteps("the scheduled reread's recheck") { checkNotNull(session).state.results.isNotEmpty() }

        assertEquals(listOf(MATCH), checkNotNull(session).state.results.map { it.messageIdHex })
        assertTrue("the recovery rechecked the same query", model.timelineQueries.size > queriesBeforeRecovery)
    }

    /**
     * Steps the fixture, the main looper and the Compose clock together until [ready] holds. The reread itself runs
     * on a background thread in real time, so each step also gives it a moment, and the wait is bounded in real time.
     */
    private fun awaitSteps(
        what: String,
        ready: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + WAIT_MILLIS
        while (!ready()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(POLL_MILLIS)
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(STEP_MILLIS, TimeUnit.MILLISECONDS)
            rule.mainClock.advanceTimeBy(STEP_MILLIS)
            rule.waitForIdle()
        }
    }

    private companion object {
        val MATCH = "d8".repeat(32)
        const val STEP_MILLIS = 500L
        const val POLL_MILLIS = 5L
        const val WAIT_MILLIS = 60_000L
    }
}
