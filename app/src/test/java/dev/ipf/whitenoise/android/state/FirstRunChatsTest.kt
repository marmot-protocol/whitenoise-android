package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
    private val createdAccount = "first-run"

    @Before
    fun clear() {
        preferences.edit().clear().commit()
    }

    @Test
    fun freshInstallKeepsItsSuggestedNameAcrossRestartAndUpdate() =
        runTest {
            val first = prepared("  Linden   Swift  ")
            assertEquals("Linden Swift", first.nickname)
            assertFalse(first.started)
            assertEquals("Linden Swift", reopened().nickname)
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
            val first = prepared("Apricot Heron")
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
            assertEquals("EditProfile", first.pendingAction)
            assertNull(first.createdAccount)
            assertTrue(reopened().started)

            first.queue("ShareProfile")
            assertTrue(first.connect { first.recordCreated(createdAccount, it) })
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
            val first = prepared("Apricot Heron")
            first.queue("EditProfile")
            assertFalse(first.connect { throw CancellationException("Identity creation superseded") })
            assertTrue(first.failed)
            assertFalse(first.connecting)
            assertEquals("EditProfile", first.pendingAction)

            val second = reopened()
            val attempt = launch { second.connect { awaitCancellation() } }
            runCurrent()
            assertTrue(second.connecting)
            attempt.cancelAndJoin()
            assertFalse(second.failed)
            assertFalse(second.connecting)
        }

    @Test
    fun aFailureKeepsRetryAcrossRestart() =
        runTest {
            val first = prepared("Apricot Heron")
            first.queue("ShareProfile")
            assertFalse(first.connect { error("Offline") })
            assertTrue(first.started)
            assertEquals("ShareProfile", first.pendingAction)

            val reopened = reopened()
            assertEquals("Apricot Heron", reopened.nickname)
            assertTrue(reopened.started)
            assertTrue(reopened.failed)
            assertEquals("ShareProfile", reopened.pendingAction)
            assertTrue(reopened.connect { reopened.recordCreated(createdAccount, it) })
            assertEquals("ShareProfile", FirstRunChats(preferences).pendingAction)
            assertEquals("ShareProfile", reopened.takePendingAction())
            assertNull(preferences.getString(FirstRunChats.PENDING_ACTION, null))
        }

    @Test
    fun aColdRetryKeepsTheContactThatStartedSetup() =
        runTest {
            val first = prepared("Cedar Wren")
            first.queue(null, "npub1friend")
            assertFalse(first.connect { error("Offline") })

            val reopened = reopened()
            assertNull(reopened.pendingAction)
            assertEquals("npub1friend", reopened.pendingProfile)

            reopened.complete("existing")
            assertNull(reopened.pendingProfile)
            assertNull(FirstRunChats(preferences).pendingProfile)
        }

    @Test
    fun preparingAndRestartingNeverCreatesTheAccount() =
        runTest {
            assertFalse(prepared("Amber Finch").started)
            val beforeAttempt = reopened()
            assertEquals("Amber Finch", beforeAttempt.nickname)
            assertFalse(beforeAttempt.started)
            assertFalse(beforeAttempt.failed)
            assertNull(beforeAttempt.createdAccount)

            val entered = CompletableDeferred<Unit>()
            val attempt = launch { beforeAttempt.connect { entered.complete(Unit).let { awaitCancellation() } } }
            entered.await()
            attempt.cancelAndJoin()

            val reopened = reopened()
            assertTrue(reopened.started)
            assertTrue(reopened.failed)
        }

    @Test
    fun aNewNameIsKeptAndCreatedWith() =
        runTest {
            val setup = prepared("Cedar Wren")
            setup.updateNickname("   ")
            assertEquals("Cedar Wren", setup.nickname)
            setup.updateNickname("  Sam  ")
            assertEquals("Sam", setup.nickname)

            val reopened = reopened()
            assertEquals("Sam", reopened.nickname)
            var created: String? = null
            assertTrue(
                reopened.connect { name ->
                    created = name
                    reopened.recordCreated(createdAccount, name)
                },
            )
            assertEquals("Sam", created)
            assertEquals("Sam", reopened.createdName)
        }

    @Test
    fun aQueuedContactOpensOnce() =
        runTest {
            val setup = prepared("Cedar Wren")
            setup.queue("ShareProfile")
            setup.queue(null, "npub1friend")
            assertTrue(setup.connect { setup.recordCreated(createdAccount, it) })
            assertNull(setup.takePendingAction())
            assertEquals("npub1friend", setup.takePendingProfile())
            assertNull(setup.takePendingProfile())
        }

    @Test
    fun switchingAccountsDiscardsTheCreatedAccountsUnconsumedContact() =
        runTest {
            val setup = prepared("Cedar Wren")
            setup.queue(null, "npub1friend")
            assertTrue(setup.connect { setup.recordCreated(createdAccount, it) })
            val reopened = FirstRunChats(preferences)
            reopened.complete("existing")
            assertNull(reopened.pendingProfile)
            assertNull(FirstRunChats(preferences).pendingProfile)
        }

    @Test
    fun aFailedSuggestionFallsBackToWelcome() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { error("Native pseudonym failure") }
            assertNull(setup.nickname)
        }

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

    private suspend fun prepared(name: String): FirstRunChats =
        FirstRunChats(preferences).apply {
            prepare(freshInstall = true) { name }
        }

    private suspend fun reopened(): FirstRunChats =
        FirstRunChats(preferences).apply {
            prepare(freshInstall = false) { error("Expected the saved name") }
        }
}
