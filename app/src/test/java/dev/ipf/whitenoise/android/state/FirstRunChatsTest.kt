package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FirstRunChatsTest {
    private val preferences =
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences("first-run-chats-test", Context.MODE_PRIVATE)
    private val account = AccountSummaryFfi("first-run", "ab".repeat(32), true, false, false, true, false)

    @Before
    fun clear() {
        preferences.edit().clear().commit()
    }

    @Test
    fun freshInstallKeepsItsSuggestedNameAcrossRestartAndUpdate() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "  Linden   Swift  " }
            assertEquals("Linden Swift", first.nickname)
            assertFalse(first.started)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved local name") }
            assertEquals("Linden Swift", reopened.nickname)
        }

    @Test
    fun anUpgradeOrPreviousAccountCannotEnterFirstRun() =
        runTest {
            val existing = FirstRunChats(preferences)
            existing.prepare(freshInstall = false) { error("Unexpected name generation") }
            assertNull(existing.nickname)

            existing.complete()
            val accountRemoved = FirstRunChats(preferences)
            accountRemoved.prepare(freshInstall = true) { error("Expected completed entry to stick") }
            assertNull(accountRemoved.nickname)
        }

    @Test
    fun aFailedCreationKeepsTheNameForRetryAndSuccessEndsFirstRun() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            val entered = CompletableDeferred<Unit>()
            val allowFailure = CompletableDeferred<Unit>()
            val attempt =
                async {
                    first.connect { name ->
                        assertEquals("Apricot Heron", name)
                        entered.complete(Unit)
                        allowFailure.await()
                        error("Offline")
                    }
                }
            entered.await()
            assertTrue(first.connecting)
            assertTrue(first.started)
            assertFalse(first.connect { error("Duplicate") })
            first.queue("EditProfile")
            allowFailure.complete(Unit)
            assertFalse(attempt.await())
            assertTrue(first.failed)
            assertEquals("Apricot Heron", first.nickname)
            // A tap queued for an account that was never created must not run after a later Retry.
            assertNull(first.pendingAction)
            assertNull(first.createdAccount)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertTrue(reopened.started)

            first.queue("ShareProfile")
            assertTrue(first.connect { account })
            assertNull(first.nickname)
            assertFalse(first.failed)
            assertEquals("first-run", first.createdAccount)
            assertEquals("first-run", FirstRunChats(preferences).createdAccount)
            assertEquals("Apricot Heron", FirstRunChats(preferences).createdName)
            assertEquals("ShareProfile", first.takePendingAction())
            assertNull(first.takePendingAction())
            assertFalse(first.connect { error("First-run entry already ended") })
            val after = FirstRunChats(preferences)
            after.prepare(freshInstall = true) { error("Expected completed entry to stick") }
            assertNull(after.nickname)
        }

    @Test
    fun aSupersededCreationOffersRetryButCancellingSetupDoesNot() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            // A newer account selection supersedes creation with a cancellation while setup itself keeps running.
            first.queue("EditProfile")
            assertFalse(first.connect { throw CancellationException("Identity creation superseded") })
            assertTrue(first.failed)
            assertFalse(first.connecting)
            assertNull(first.pendingAction)

            val second = FirstRunChats(preferences)
            second.prepare(freshInstall = false) { error("Expected the saved name") }
            val attempt = launch { second.connect { awaitCancellation() } }
            runCurrent()
            assertTrue(second.connecting)
            attempt.cancelAndJoin()
            assertFalse(second.failed)
            assertFalse(second.connecting)
        }

    /** After a failure, Sign in and a cold restart keep the attempt visible as Retry and never start it again. */
    @Test
    fun signInAfterAFailureKeepsRetryAcrossRestart() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            assertTrue(first.takeAutoStart())
            assertFalse(first.connect { error("Offline") })
            first.declineAutoStart()
            assertTrue(first.started)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertEquals("Apricot Heron", reopened.nickname)
            assertTrue(reopened.started)
            assertTrue(reopened.failed)
            assertFalse(reopened.takeAutoStart())
        }

    /** Recomposing first-run Chats, including after Activity recreation or process death, never starts it again. */
    @Test
    fun theAutomaticStartRunsOncePerInstall() =
        runTest {
            val first = FirstRunChats(preferences)
            assertFalse(first.takeAutoStart())
            first.prepare(freshInstall = true) { "Amber Finch" }
            assertTrue(first.takeAutoStart())
            assertFalse(first.takeAutoStart())

            // Nothing was attempted before the process ended, so the next launch still starts automatically.
            val beforeAttempt = FirstRunChats(preferences)
            beforeAttempt.prepare(freshInstall = false) { error("Expected the saved name") }
            assertFalse(beforeAttempt.failed)
            assertTrue(beforeAttempt.takeAutoStart())
            val entered = CompletableDeferred<Unit>()
            val attempt = launch { beforeAttempt.connect { entered.complete(Unit).let { awaitCancellation() } } }
            entered.await()
            attempt.cancelAndJoin()

            // An attempt cut off without an account comes back as Retry rather than claiming the account is ready.
            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertTrue(reopened.started)
            assertTrue(reopened.failed)
            assertFalse(reopened.takeAutoStart())
        }

    @Test
    fun signInAndPersonalInviteSpendTheAutomaticStart() =
        runTest {
            val signIn = FirstRunChats(preferences)
            signIn.prepare(freshInstall = true) { "Cedar Wren" }
            signIn.declineAutoStart()
            assertFalse(signIn.takeAutoStart())
            assertFalse(FirstRunChats(preferences).autoStartAvailable)

            preferences.edit().clear().commit()
            val invite = FirstRunChats(preferences)
            invite.prepare(freshInstall = true) { "Cedar Wren" }
            invite.declineAutoStart()
            assertFalse(invite.takeAutoStart())
            assertFalse(FirstRunChats(preferences).autoStartAvailable)
        }

    @Test
    fun aFailedSuggestionFallsBackToWelcome() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { error("Native pseudonym failure") }
            assertNull(setup.nickname)
        }

    /** Clear storage after an update removes the runtime directory, so first launch counts as fresh again. */
    @Test
    fun clearedStorageCountsAsStartingWithoutData() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.filesDir, MarmotClient.ROOT_DIRECTORY)
        root.deleteRecursively()
        assertTrue(FirstRunChats(preferences, context).startedWithoutData)
        root.mkdirs()
        assertFalse(FirstRunChats(preferences, context).startedWithoutData)
        root.deleteRecursively()
        assertFalse(FirstRunChats(preferences).startedWithoutData)
    }
}
