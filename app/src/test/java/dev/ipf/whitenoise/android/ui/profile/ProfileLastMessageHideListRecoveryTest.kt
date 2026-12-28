package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.LockableHiddenMessageStore
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.ProfileGroupContext
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult
import dev.ipf.whitenoise.android.state.hiddenMessageStoreRecovery
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A member profile's last-message row reaches its real answer once an unreadable "Delete for me" list opens again,
 * even when the list opens while a lookup that read it unreadable is still in flight (#5909).
 */
@RunWith(RobolectricTestRunner::class)
class ProfileLastMessageHideListRecoveryTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val store = LockableHiddenMessageStore(keySeed = 83)

    /** Installs the lockable key and starts from an empty hidden-message store. */
    @Before
    fun installLockableKey() = store.install()

    /** Removes the sealed payload and restores the shared test keys. */
    @After
    fun restoreKeys() = store.restore()

    /** A lookup that settles Unavailable after the list recovered mid-flight is retried without a tap. */
    @Test
    fun lookupInFlightWhenTheListRecoversIsRetriedOnceItSettles() {
        store.seal(CONTEXT.accountRef, CONTEXT.groupIdHex, setOf("e7".repeat(32)))
        store.locked.set(true)
        val appState = UiOtherFixtures.appState(ApplicationProvider.getApplicationContext(), CONTEXT.accountRef)
        val key = checkNotNull(MessageHidePreferences.preferenceKey(CONTEXT.accountRef, CONTEXT.groupIdHex))
        val calls = AtomicInteger(0)
        val firstLookup = CompletableDeferred<Unit>()
        var controller: ProfileGroupLastMessageController? = null
        composeRule.setUiOtherContent {
            val profile =
                rememberProfileGroupLastMessageController(
                    appState = appState,
                    context = CONTEXT,
                    presentationId = 1L,
                    canApply = { true },
                    find = { _, _ ->
                        if (calls.incrementAndGet() == 1) {
                            firstLookup.await()
                            ProfileGroupLastMessageResult.Unavailable
                        } else {
                            ProfileGroupLastMessageResult.Found(
                                messageIdHex = MESSAGE_ID,
                                timelineAt = TIMELINE_AT_SECONDS,
                                preview = "hello",
                                expiresAtMillis = null,
                            )
                        }
                    },
                )
            SideEffect { controller = profile }
        }
        awaitSteps("the first lookup") { calls.get() == 1 }
        val recovery = appState.hiddenMessageStoreRecovery()
        awaitSteps("the locked hide list to enter recovery") { synchronized(recovery) { key in recovery.pendingKeys } }

        store.locked.set(false)
        awaitSteps("the scheduled reread") { appState.hiddenMessageIdsByAccountGroup[key] != null }
        composeRule.waitForIdle()
        firstLookup.complete(Unit)

        awaitSteps("the retried lookup") { controller?.state is ProfileGroupLastMessageUiState.Found }
        assertEquals(2, calls.get())
    }

    /** Advances the main looper in short steps until [ready] holds, bounded in real time. */
    private fun awaitSteps(
        what: String,
        ready: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + WAIT_MILLIS
        while (!ready()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(POLL_MILLIS)
            ShadowLooper.idleMainLooper(STEP_MILLIS, TimeUnit.MILLISECONDS)
            composeRule.waitForIdle()
        }
    }

    private companion object {
        val CONTEXT = ProfileGroupContext("account", "aa".repeat(32), "bb".repeat(32))
        const val MESSAGE_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TIMELINE_AT_SECONDS = 1_700_000_000uL
        const val STEP_MILLIS = 250L
        const val POLL_MILLIS = 5L
        const val WAIT_MILLIS = 20_000L
    }
}
