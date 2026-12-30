package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    /** A failed commit can change the preferences in memory. Retry before retiring the journal anyway. */
    @Test
    fun failedWelcomeRemovalKeepsTheWipePendingUntilACommitSucceeds() =
        runBlocking {
            var refuseWrites = false
            val context = ApplicationProvider.getApplicationContext<Context>()
            val shares = PrivateShareFiles(context)
            val state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { null },
                    accounts = emptyList(),
                    activeAccountRef = null,
                    preferences = FailingScopedCommits(preferences) { refuseWrites },
                )
            state.firstRunChats.recordCreated(createdAccount, "Linden")
            val cleanup = AccountWipeCleanup(createdAccount, shareAccount = null, removed = true)
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))
            refuseWrites = true
            repeat(2) {
                assertFalse(state.finishAccountWipeCleanup(cleanup, shares))
                assertNotNull(state.readAccountWipeCleanup { pendingFor(createdAccount) })
            }
            refuseWrites = false
            assertTrue(state.finishAccountWipeCleanup(cleanup, shares))
            assertNull(state.readAccountWipeCleanup { pendingFor(createdAccount) })
            assertNull(state.firstRunChats.createdName)
            assertNull(FirstRunChats(preferences).createdAccount)
        }

    /** A wipe also removes durable welcome destinations while keeping install-only entry complete. */
    @Test
    fun onlyTheWipedProfileLosesItsSnapshotAndQueuedTapAfterRestart() =
        runTest {
            val first = FirstRunChats(preferences)
            first.recordCreated(createdAccount, "Linden")
            first.complete(createdAccount)
            preferences
                .edit()
                .putString(FirstRunChats.PENDING_ACTION, "ShareProfile")
                .putString(FirstRunChats.PENDING_PROFILE, "npub1friend")
                .commit()
            val active = FirstRunChats(preferences)
            active.forgetWipedAccount("other")
            assertEquals("ShareProfile", active.pendingAction)
            assertEquals("npub1friend", FirstRunChats(preferences).pendingProfile)

            active.forgetWipedAccount(createdAccount)
            for (snapshot in listOf(active, FirstRunChats(preferences))) {
                assertNull(snapshot.createdAccount)
                assertNull(snapshot.createdName)
                assertNull(snapshot.pendingAction)
                assertNull(snapshot.pendingProfile)
                snapshot.prepare(freshInstall = true) { error("must stay complete") }
                assertNull(snapshot.nickname)
            }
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
            // A failure keeps the queued tap, so Retry finishes it once the account exists.
            assertEquals("EditProfile", first.pendingAction)
            assertNull(first.createdAccount)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertTrue(reopened.started)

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
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            // A newer account selection supersedes creation with a cancellation while setup itself keeps running.
            first.queue("EditProfile")
            assertFalse(first.connect { throw CancellationException("Identity creation superseded") })
            assertTrue(first.failed)
            assertFalse(first.connecting)
            assertEquals("EditProfile", first.pendingAction)

            val second = FirstRunChats(preferences)
            second.prepare(freshInstall = false) { error("Expected the saved name") }
            val attempt = launch { second.connect { awaitCancellation() } }
            runCurrent()
            assertTrue(second.connecting)
            attempt.cancelAndJoin()
            assertFalse(second.failed)
            assertFalse(second.connecting)
        }

    /** After a failure, a cold restart keeps the attempt visible as Retry and never starts it again. */
    @Test
    fun aFailureKeepsRetryAcrossRestart() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Apricot Heron" }
            first.queue("ShareProfile")
            assertFalse(first.connect { error("Offline") })
            assertTrue(first.started)
            // Retry finishes the tap that started setup.
            assertEquals("ShareProfile", first.pendingAction)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertEquals("Apricot Heron", reopened.nickname)
            assertTrue(reopened.started)
            assertTrue(reopened.failed)
            // A cold Retry still finishes the tap that started setup, then forgets it.
            assertEquals("ShareProfile", reopened.pendingAction)
            assertTrue(reopened.connect { reopened.recordCreated(createdAccount, it) })
            // A process death before Chats takes the tap still runs it after the next start.
            assertEquals("ShareProfile", FirstRunChats(preferences).pendingAction)
            assertEquals("ShareProfile", reopened.takePendingAction())
            assertNull(preferences.getString(FirstRunChats.PENDING_ACTION, null))
        }

    /** The latest submitted choice follows the unfinished attempt and expires on activation. */
    @Test
    fun pendingRestrictionSurvivesRestartUntilChangedOrCompleted() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Cedar Wren" }
            assertFalse(first.connect(restricted = true) { error("Offline") })
            val retry = FirstRunChats(preferences)
            retry.prepare(freshInstall = false) { error("Expected the saved name") }
            assertNull(retry.createdAccount)
            assertTrue(retry.directoryRestricted)
            assertFalse(retry.connect(restricted = false) { error("Offline") })
            val changed = FirstRunChats(preferences)
            changed.prepare(freshInstall = false) { error("Expected the saved name") }
            assertFalse(changed.directoryRestricted)
            assertTrue(changed.connect(restricted = true) { changed.recordCreated(createdAccount, it) })
            assertFalse(FirstRunChats(preferences).directoryRestricted)
        }

    @Test
    fun aColdRetryKeepsTheContactThatStartedSetup() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Cedar Wren" }
            first.queue(null, "npub1friend")
            assertFalse(first.connect { error("Offline") })

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertNull(reopened.pendingAction)
            assertEquals("npub1friend", reopened.pendingProfile)

            // Signing in instead drops the tap, so no other account opens the contact later.
            reopened.complete("existing")
            assertNull(reopened.pendingProfile)
            assertNull(FirstRunChats(preferences).pendingProfile)
        }

    /** Showing first-run Chats, including after process death, creates nothing until a committing tap. */
    @Test
    fun preparingAndRestartingNeverCreatesTheAccount() =
        runTest {
            val first = FirstRunChats(preferences)
            first.prepare(freshInstall = true) { "Amber Finch" }
            assertFalse(first.started)

            val beforeAttempt = FirstRunChats(preferences)
            beforeAttempt.prepare(freshInstall = false) { error("Expected the saved name") }
            assertEquals("Amber Finch", beforeAttempt.nickname)
            assertFalse(beforeAttempt.started)
            assertFalse(beforeAttempt.failed)
            assertNull(beforeAttempt.createdAccount)

            val entered = CompletableDeferred<Unit>()
            val attempt = launch { beforeAttempt.connect { entered.complete(Unit).let { awaitCancellation() } } }
            entered.await()
            attempt.cancelAndJoin()

            // An attempt cut off without an account comes back as Retry rather than claiming the account is ready.
            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
            assertTrue(reopened.started)
            assertTrue(reopened.failed)
        }

    /** A saved name replaces the suggestion, survives a restart and is the name the account is created with. */
    @Test
    fun aNewNameIsKeptAndCreatedWith() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { "Cedar Wren" }
            setup.updateNickname("   ")
            assertEquals("Cedar Wren", setup.nickname)
            setup.updateNickname("  Sam  ")
            assertEquals("Sam", setup.nickname)

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("Expected the saved name") }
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

    /** A pasted or scanned contact waits for Chats once and replaces a queued action. */
    @Test
    fun aQueuedContactOpensOnce() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { "Cedar Wren" }
            setup.queue("ShareProfile")
            setup.queue(null, "npub1friend")
            assertTrue(setup.connect { setup.recordCreated(createdAccount, it) })
            assertNull(setup.takePendingAction())
            assertEquals("npub1friend", setup.takePendingProfile())
            assertNull(setup.takePendingProfile())
        }

    /** The setup prompt tap survives setup and runs once, and a later tap replaces it. */
    @Test
    fun aQueuedPromptTapRunsOnce() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { "Cedar Wren" }
            setup.queue("ConnectAgent", prompt = AgentPromptAction.Share)
            assertTrue(setup.connect { setup.recordCreated(createdAccount, it) })
            assertEquals(AgentPromptAction.Share, setup.promptTap.take())
            assertNull(setup.promptTap.take())

            setup.queue("ConnectAgent", prompt = AgentPromptAction.Copy)
            setup.queue("Support")
            assertNull(setup.promptTap.take())
        }

    /** After a failed setup and a restart, Retry still opens the page, but nothing is copied or shared by itself. */
    @Test
    fun aRestartKeepsTheAgentPageButForgetsThePromptTap() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { "Cedar Wren" }
            setup.queue("ConnectAgent", prompt = AgentPromptAction.Copy)
            assertFalse(setup.connect { error("offline") })

            val reopened = FirstRunChats(preferences)
            reopened.prepare(freshInstall = false) { error("the saved name is used") }
            assertTrue(reopened.failed)
            assertTrue(reopened.connect { reopened.recordCreated(createdAccount, it) })
            assertEquals("ConnectAgent", reopened.takePendingAction())
            assertNull(reopened.promptTap.take())
        }

    @Test
    fun switchingAccountsDiscardsTheCreatedAccountsUnconsumedContact() =
        runTest {
            val setup = FirstRunChats(preferences)
            setup.prepare(freshInstall = true) { "Cedar Wren" }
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
