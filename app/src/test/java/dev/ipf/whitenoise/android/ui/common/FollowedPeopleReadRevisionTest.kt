package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessagePerson
import dev.ipf.whitenoise.android.ui.chats.newchat.RecipientPersonRow
import dev.ipf.whitenoise.android.ui.share.awaitTextDisplayed
import dev.ipf.whitenoise.android.ui.share.profile
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [rememberFollowedPeople] tags each follow list with the relationship revision taken before its native read starts.
 * A list read while a follow change lands must carry the older revision, so the profile sheet never seeds its Follow
 * row from the answer that change replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FollowedPeopleReadRevisionTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val native = HeldFollowReads()

    @After
    fun releaseReads() = native.stop()

    /** A read that a follow change overtakes answers only for the revision it started under. */
    @Test fun aReadOvertakenByAFollowChangeKeepsItsStartingRevision() {
        val state = readyState()
        var latest = FollowedPeople.None
        composeRule.setContent { latest = rememberFollowedPeople(state) }
        // The first read starts before Add contact succeeds and returns the list as it was: not followed.
        composeRule.waitUntil(TIMEOUT_MILLIS) { native.entered(FIRST_READ) }
        runBlocking { state.setProfileFollowing(TARGET_HEX, following = true) }
        native.release(FIRST_READ)
        // The change queues a second read; holding it keeps the first read's list on screen for the assertions.
        composeRule.waitUntil(TIMEOUT_MILLIS) { native.entered(SECOND_READ) }
        composeRule.runOnIdle {
            assertEquals(false, latest.followingOrNull(ACCOUNT_REF, STARTING_REVISION, TARGET_HEX))
            assertNull(latest.followingOrNull(ACCOUNT_REF, state.relationshipRevision, TARGET_HEX))
        }
        native.release(SECOND_READ)
        composeRule.waitUntil(TIMEOUT_MILLIS) {
            latest.followingOrNull(ACCOUNT_REF, CHANGED_REVISION, TARGET_HEX) == true
        }
    }

    /** A transient failure retries without marking anyone as unfamiliar until a list returns. */
    @Test
    fun failedInitialFollowReadRetriesAndChecksPublishedBrandClaims() {
        val state = readyState()
        native.failFirst = true
        val candidate =
            RecipientSearch.Candidate(
                TARGET_HEX,
                "Support",
                "",
                searchProfile = profile(" ", name = "whitenoiseapp"),
            )
        composeRule.setContent {
            CompositionLocalProvider(*peopleRelationshipsFor(state)) {
                ProvideLookalikeRows(state) {
                    RecipientPersonRow(NewMessagePerson(candidate, null, null))
                }
            }
        }
        composeRule.waitUntil(TIMEOUT_MILLIS) { native.entered(FIRST_READ) }
        composeRule.onNodeWithText("Unofficial account").assertDoesNotExist()
        native.release(FIRST_READ)
        composeRule.waitUntil(TIMEOUT_MILLIS) { native.entered(SECOND_READ) }
        composeRule.onNodeWithText("Unofficial account").assertDoesNotExist()
        native.release(SECOND_READ)
        composeRule.awaitTextDisplayed("Unofficial account")
    }

    /** Start the production follow reader with its first result held by the test. */
    private fun readyState(): WhiteNoiseAppState {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, SELF_HEX)),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = AppMarmotRuntime("followed-people-revision-test", native.marmot),
                marmotIoDispatcher = native.dispatcher,
            )
        // The follow list is read only once the app is ready; the setter is private to startup.
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(state, AppPhase.Ready)
        return state
    }

    /** A runtime whose numbered follow reads each wait for [release]. */
    private class HeldFollowReads {
        @Volatile var failFirst: Boolean = false
        private val pool = Executors.newCachedThreadPool()
        private val calls = AtomicInteger()
        private val entered = List(READ_SLOTS) { CountDownLatch(1) }
        private val released = List(READ_SLOTS) { CountDownLatch(1) }
        val dispatcher = pool.asCoroutineDispatcher()
        val marmot: MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "accountFollows" -> {
                        val call = calls.incrementAndGet().coerceAtMost(READ_SLOTS)
                        entered[call - 1].countDown()
                        check(released[call - 1].await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) { "Read held too long" }
                        if (call == FIRST_READ && failFirst) error("First read failed")
                        if (call == FIRST_READ || failFirst) emptyList() else listOf(TARGET_HEX)
                    }
                    "followUser" -> listOf(TARGET_HEX)
                    "recordHostTiming", "recordHostPerformance" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "toString" -> "HeldFollowReads"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw IllegalArgumentException("Marmot is not initialized")
                }
            } as MarmotInterface

        /** Whether follow read number [call] has reached the runtime. */
        fun entered(call: Int): Boolean = entered[call - 1].count == 0L

        /** Lets follow read number [call] return. */
        fun release(call: Int) = released[call - 1].countDown()

        /** Releases every held read and closes the dispatcher. */
        fun stop() {
            released.forEach(CountDownLatch::countDown)
            dispatcher.close()
        }
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        const val STARTING_REVISION = 0L
        const val CHANGED_REVISION = 1L
        const val FIRST_READ = 1
        const val SECOND_READ = 2
        const val READ_SLOTS = 3
        const val TIMEOUT_MILLIS = 5_000L
        val SELF_HEX = "11".repeat(32)
        val TARGET_HEX = "aa".repeat(32)
    }
}
