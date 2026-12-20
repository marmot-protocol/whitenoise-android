package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.SharedPreferences
import android.net.Uri
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.media.editor.EditorAttachmentSession
import dev.ipf.whitenoise.android.media.editor.EditorEncryptedPayloadStore
import dev.ipf.whitenoise.android.media.editor.EditorSessionPhase
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorSourceStageResult
import dev.ipf.whitenoise.android.media.editor.EditorSourceStore
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.PhotoEditRecipe
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.notifications.pendingFcmTokenDelete
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/**
 * Sign Out & Wipe reports app-private cleanup it could not finish: the wiped account's saved voice takes and the
 * inbound-share originals its shelves and queued sends hold. Unfinished cleanup stays recorded and is retried once an
 * accepted account list no longer has the account, without touching another account's files.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AccountWipePrivateCleanupTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Application = RuntimeEnvironment.getApplication()
    private var wiped = false
    private var cleanupCompleted = true

    @Suppress("UNCHECKED_CAST")
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "signOutAndWipe" -> {
                    wiped = cleanupCompleted
                    WipeOutcomeFfi(
                        groupsLeft = 0u,
                        groupLeaveFailures = emptyList(),
                        keyPackagesDeleted = 1u,
                        keyPackageFailures = emptyList(),
                        localCleanup = LocalCleanupReportFfi(completed = cleanupCompleted, reason = null),
                        groupsLeftToSiblings = 0u,
                        siblingsNotReached = false,
                    )
                }
                "listAccounts" ->
                    if (wiped) listOf(account(SURVIVING)) else listOf(account(WIPED), account(SURVIVING))
                "signInAccount" -> Unit
                "onboardingRecoveryRequired" -> false
                "onboardingSnapshot" -> null
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "AccountWipePrivateCleanupMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> {
                    val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                    val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
                    continuation.resumeWithException(failure)
                    COROUTINE_SUSPENDED
                }
            }
        } as MarmotInterface

    @Before
    fun setUp() {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
    }

    /** A restart between native removal and local cleanup must not leave the welcome destination behind. */
    @Test
    fun startupResumesConfirmedWipeAndClearsFirstRunStateBeforeSettling() =
        runBlocking {
            val original = appState()
            original.firstRunChats.recordCreated(WIPED, "Linden")
            original.firstRunChats.complete(WIPED)
            val edit = original.preferences.edit()
            edit.putString(FirstRunChats.PENDING_ACTION, "ShareProfile")
            edit.putString(FirstRunChats.PENDING_PROFILE, "npub1friend")
            assertTrue(edit.commit())
            val cleanup = AccountWipeCleanup(WIPED, shareAccount = null, removed = true)
            assertTrue(original.accountWipeCleanupJournal().record(cleanup))

            val restarted = appState(listOf(account(SURVIVING)))
            assertEquals(WIPED, restarted.firstRunChats.createdAccount)
            restarted.scheduleAccountResidueReconciliation(restarted.accounts, restarted.accountListLifetime.advance())
            withTimeout(RETRY_TIMEOUT_MS) {
                while (restarted.readAccountWipeCleanup { pendingFor(WIPED) } != null) delay(RETRY_POLL_MS)
            }
            for (snapshot in listOf(restarted.firstRunChats, FirstRunChats(restarted.preferences))) {
                assertNull(snapshot.createdAccount)
                assertNull(snapshot.createdName)
                assertNull(snapshot.pendingAction)
                assertNull(snapshot.pendingProfile)
            }
            assertTrue(restarted.preferences.getBoolean(FirstRunChats.COMPLETE, false))
        }

    /** A failed commit can change the preferences in memory. Retry before retiring the journal anyway. */
    @Test
    fun failedWelcomeRemovalKeepsTheWipePendingUntilACommitSucceeds() =
        runBlocking {
            var refuseWrites = false
            val preferences = FailingScopedCommits(appState().preferences) { refuseWrites }
            val state = appState(preferences = preferences)
            state.firstRunChats.recordCreated(WIPED, "Linden")
            val cleanup = AccountWipeCleanup(WIPED, shareAccount = null, removed = true)
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))
            refuseWrites = true
            repeat(2) {
                assertFalse(state.finishAccountWipeCleanup(cleanup, shareFiles()))
                assertNotNull(state.readAccountWipeCleanup { pendingFor(WIPED) })
            }
            refuseWrites = false
            assertTrue(state.finishAccountWipeCleanup(cleanup, shareFiles()))
            assertNull(state.readAccountWipeCleanup { pendingFor(WIPED) })
            assertNull(state.firstRunChats.createdName)
            assertNull(FirstRunChats(preferences).createdAccount)
        }

    /** Only a confirmed wipe of the account that owns the welcome tap can remove it. */
    @Test
    fun confirmedWipeClearsItsFirstRunSnapshot() = verifyFirstRunWipe(WIPED, completed = true)

    /** A second profile must retain its own welcome destination. */
    @Test
    fun wipingAnotherAccountKeepsTheFirstRunProfile() = verifyFirstRunWipe(SURVIVING, completed = true)

    /** A failed native cleanup must leave local onboarding state intact. */
    @Test
    fun incompleteWipeKeepsTheFirstRunProfile() = verifyFirstRunWipe(WIPED, completed = false)

    /** Check both the active state and the snapshot a new process would read. */
    private fun verifyFirstRunWipe(
        owner: String,
        completed: Boolean,
    ) = runBlocking {
        cleanupCompleted = completed
        val state = appState()
        state.firstRunChats.recordCreated(owner, "Linden")
        state.firstRunChats.complete(owner)
        val completion = checkNotNull(state.signOutAndWipeActiveAccount())
        assertEquals(completed, completion.native.localCleanup.completed)
        val removed = completed && owner == WIPED
        for (snapshot in listOf(state.firstRunChats, FirstRunChats(state.preferences))) {
            assertEquals(if (removed) null else owner, snapshot.createdAccount)
            assertEquals(if (removed) null else "Linden", snapshot.createdName)
        }
    }

    /** A take the filesystem refuses to delete makes the receipt incomplete and is deleted by the next retry. */
    @Test
    fun failedVoiceDraftDeletionPreventsACleanReceiptAndIsRetried() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val retained = saveVoiceDraft(SURVIVING)
            val chatDirectory = checkNotNull(removed.parentFile)
            val state = appState()
            assertTrue(chatDirectory.setWritable(false))
            val completion =
                try {
                    checkNotNull(state.signOutAndWipeActiveAccount())
                } finally {
                    assertTrue(chatDirectory.setWritable(true))
                }
            assertTrue(completion.native.localCleanup.completed)
            assertFalse("an undeleted voice take must not produce a clean wipe", completion.report.clean)
            assertTrue(removed.isFile)
            state.scheduleAccountResidueReconciliation(listOf(account(SURVIVING)), state.accountListLifetime.advance())
            withTimeout(RETRY_TIMEOUT_MS) { while (removed.exists()) delay(RETRY_POLL_MS) }
            assertTrue("another account's take must survive the retry", retained.isFile)
        }

    /** A share original the filesystem refuses to delete keeps its lease and makes the receipt incomplete. */
    @Test
    fun failedInboundShareCleanupPreventsACleanReceipt() =
        runBlocking {
            val files = PrivateShareFiles(context)
            val uri = stagedFile(files, account(WIPED).accountIdHex)
            val root = File(context.noBackupFilesDir, "inbound-share-files")
            val state = appState()
            assertTrue(root.setWritable(false))
            val completion =
                try {
                    checkNotNull(state.signOutAndWipeActiveAccount())
                } finally {
                    assertTrue(root.setWritable(true))
                }
            try {
                assertTrue(completion.native.localCleanup.completed)
                assertFalse("an undeleted share original must not produce a clean wipe", completion.report.clean)
                assertNotNull(files.resolve(uri))
            } finally {
                files.leases.releaseAccount(account(WIPED).accountIdHex)
            }
        }

    /**
     * The same account signed in again before the list retry ran finishes the recorded cleanup before its session
     * opens, and refuses to open while a take still cannot be deleted.
     */
    @Test
    fun signingTheSameAccountInAgainFinishesItsRecordedCleanupFirst() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val retained = saveVoiceDraft(SURVIVING)
            val chatDirectory = checkNotNull(removed.parentFile)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(AccountWipeCleanup(WIPED, null, removed = true)))
            assertTrue(chatDirectory.setWritable(false))
            val blocked =
                try {
                    state.clearWipedDrafts(WIPED)
                } finally {
                    assertTrue(chatDirectory.setWritable(true))
                }
            assertFalse("a session must not open over the removed account's takes", blocked)
            assertTrue(removed.isFile)
            assertNotNull(state.accountWipeCleanupJournal().pendingFor(WIPED))
            assertTrue(state.clearWipedDrafts(WIPED))
            assertFalse(removed.exists())
            assertNull(state.accountWipeCleanupJournal().pendingFor(WIPED))
            // A retry queued before the sign-in finds the record gone and leaves the new session's take alone.
            val fresh = saveVoiceDraft(WIPED)
            val stale = AccountWipeCleanup(WIPED, shareAccount = null)
            assertTrue(state.finishAccountWipeCleanup(stale, PrivateShareFiles(context)))
            assertTrue(fresh.isFile)
            assertTrue("an account with no record opens without cleanup", state.clearWipedDrafts(SURVIVING))
            assertTrue(retained.isFile)
        }

    /**
     * A native wipe that failed without an outcome keeps its record unconfirmed, so signing that account in again
     * keeps the drafts it still owns; the account-list retry removes them only once a list no longer has the account.
     */
    @Test
    fun signingInAnAccountWhoseRemovalWasNeverConfirmedKeepsItsDrafts() =
        runBlocking {
            val kept = saveVoiceDraft(WIPED)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(AccountWipeCleanup(WIPED, shareAccount = null)))
            assertTrue(state.clearWipedDrafts(WIPED))
            assertTrue("drafts of an account that was never removed must survive", kept.isFile)
            assertNotNull(state.accountWipeCleanupJournal().pendingFor(WIPED))
            state.scheduleAccountResidueReconciliation(listOf(account(SURVIVING)), state.accountListLifetime.advance())
            withTimeout(RETRY_TIMEOUT_MS) { while (kept.exists()) delay(RETRY_POLL_MS) }
            assertNull(state.readAccountWipeCleanup { pendingFor(WIPED) })
        }

    /** A current list without the account confirms its removal even when the retry's delete fails. */
    @Test
    fun aFailedRetryForAnAbsentAccountStillKeepsItsSessionClosed() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val chatDirectory = checkNotNull(removed.parentFile)
            val state = appState()
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup(WIPED, shareAccount = null)))
            assertTrue(chatDirectory.setWritable(false))
            try {
                val token = state.accountListLifetime.advance()
                state.scheduleAccountResidueReconciliation(listOf(account(SURVIVING)), token)
                withTimeout(RETRY_TIMEOUT_MS) {
                    while (state.readAccountWipeCleanup { pendingFor(WIPED) }?.removed != true) delay(RETRY_POLL_MS)
                }
                assertFalse("a session must not open over the removed account's takes", state.clearWipedDrafts(WIPED))
            } finally {
                assertTrue(chatDirectory.setWritable(true))
            }
            assertTrue(removed.isFile)
            assertTrue(state.clearWipedDrafts(WIPED))
            assertFalse(removed.exists())
        }

    /**
     * A damaged record may hold a confirmed removal: an unconfirmed retry leaves it, and signing the label in again
     * deletes its drafts first and stays closed while they cannot be deleted.
     */
    @Test
    fun signingInOverAnUnreadableCleanupRecordFinishesItAsRemoved() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val chatDirectory = checkNotNull(removed.parentFile)
            val state = appState()
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup(WIPED, null, removed = true)))
            journalDirectory()
                .listFiles()
                .orEmpty()
                .single { it.name.endsWith(".json") }
                .writeText("{")
            assertFalse(state.finishAccountWipeCleanup(AccountWipeCleanup(WIPED, null), PrivateShareFiles(context)))
            assertTrue(removed.isFile)
            assertTrue(chatDirectory.setWritable(false))
            val blocked =
                try {
                    state.clearWipedDrafts(WIPED)
                } finally {
                    assertTrue(chatDirectory.setWritable(true))
                }
            assertFalse("a session must not open over the removed account's takes", blocked)
            val rewritten = state.readAccountWipeCleanup { pending() }.single()
            assertTrue("the damaged record is rewritten for later retries", rewritten.removed)
            assertTrue("another account opens without cleanup", state.clearWipedDrafts(SURVIVING))
            assertTrue(state.clearWipedDrafts(WIPED))
            assertFalse(removed.exists())
            assertFalse(journal.hasRecord(WIPED))
            assertTrue(state.notificationDelivery.pushTokenStore.pendingFcmTokenDelete())
        }

    /** A list without the account still deletes its drafts when the journal cannot record the confirmed removal. */
    @Test
    fun aRetryThatCannotRecordTheRemovalStillDeletesTheDrafts() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val state = appState()
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup(WIPED, shareAccount = null)))
            assertTrue(journalDirectory().setWritable(false))
            try {
                val token = state.accountListLifetime.advance()
                state.scheduleAccountResidueReconciliation(listOf(account(SURVIVING)), token)
                withTimeout(RETRY_TIMEOUT_MS) { while (removed.exists()) delay(RETRY_POLL_MS) }
                assertEquals(false, state.readAccountWipeCleanup { pendingFor(WIPED) }?.removed)
            } finally {
                assertTrue(journalDirectory().setWritable(true))
            }
            assertTrue("nothing of the removed account is left to open over", state.clearWipedDrafts(WIPED))
        }

    /** A confirmed removal the journal cannot record keeps the session closed while its drafts cannot be deleted. */
    @Test
    fun aConfirmationThatCannotBeRecordedStillKeepsTheSessionClosed() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val chatDirectory = checkNotNull(removed.parentFile)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(AccountWipeCleanup(WIPED, shareAccount = null)))
            assertTrue(chatDirectory.setWritable(false))
            try {
                assertTrue(journalDirectory().setWritable(false))
                val confirmed =
                    try {
                        state.finishAccountWipeCleanup(AccountWipeCleanup(WIPED, null, removed = true), shareFiles())
                    } finally {
                        assertTrue(journalDirectory().setWritable(true))
                    }
                assertFalse(confirmed)
                assertEquals(false, state.readAccountWipeCleanup { pendingFor(WIPED) }?.removed)
                assertFalse("a session must not open over the removed account's takes", state.clearWipedDrafts(WIPED))
            } finally {
                assertTrue(chatDirectory.setWritable(true))
            }
            assertTrue(removed.isFile)
            assertTrue(state.clearWipedDrafts(WIPED))
            assertFalse(removed.exists())
        }

    /** A later wipe of the same label keeps an earlier confirmed cleanup owed, whether it fails or is rejected. */
    @Test
    fun aLaterWipeKeepsAnEarlierConfirmedCleanupOwed() =
        runBlocking {
            val removed = saveVoiceDraft(WIPED)
            val chatDirectory = checkNotNull(removed.parentFile)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(AccountWipeCleanup(WIPED, shareAccount = null)))
            assertTrue(chatDirectory.setWritable(false))
            try {
                assertTrue(journalDirectory().setWritable(false))
                try {
                    val confirmed = AccountWipeCleanup(WIPED, null, removed = true)
                    assertFalse(state.finishAccountWipeCleanup(confirmed, shareFiles()))
                    assertFalse(state.prepareAccountWipeCleanup(WIPED, null, retireSession = false))
                } finally {
                    assertTrue(journalDirectory().setWritable(true))
                }
                assertFalse("a failed wipe keeps the session closed", state.clearWipedDrafts(WIPED))
                assertTrue(state.prepareAccountWipeCleanup(WIPED, null, retireSession = false))
                state.discardRejectedAccountWipeCleanup(WIPED, retireSession = false)
                assertEquals(true, state.readAccountWipeCleanup { pendingFor(WIPED) }?.removed)
                assertFalse("a rejected wipe keeps the session closed", state.clearWipedDrafts(WIPED))
            } finally {
                assertTrue(chatDirectory.setWritable(true))
            }
            assertTrue(removed.isFile)
            assertTrue(state.clearWipedDrafts(WIPED))
            assertFalse(removed.exists())
        }

    /**
     * An unreadable record for an account the list no longer has still releases its shares under the label's id, and
     * keeps the record and the session closed while that id cannot be recovered.
     */
    @Test
    fun anUnreadableRecordForAnAbsentAccountStillReleasesItsShares() =
        runBlocking {
            val files = shareFiles()
            val shareAccount = account(WIPED).accountIdHex
            val uri = stagedFile(files, shareAccount)
            var resolvable = false
            val state =
                appState(listOf(account(SURVIVING))) { label ->
                    check(resolvable) { "identity unavailable" }
                    account(label).accountIdHex
                }
            val recorded = AccountWipeCleanup(WIPED, shareAccount, removed = true)
            assertTrue(state.accountWipeCleanupJournal().record(recorded))
            journalDirectory()
                .listFiles()
                .orEmpty()
                .single { it.name.endsWith(".json") }
                .writeText("{")
            try {
                assertFalse(state.clearWipedDrafts(WIPED))
                assertNotNull("shares must survive until their owner is known", files.resolve(uri))
                assertTrue(state.readAccountWipeCleanup { hasRecord(WIPED) })
                resolvable = true
                assertTrue(state.clearWipedDrafts(WIPED))
                assertNull("the removed account's share original must be deleted", files.resolve(uri))
            } finally {
                files.leases.releaseAccount(shareAccount)
            }
        }

    /** A confirmation from an account list that went stale while it waited for the lock deletes nothing. */
    @Test
    fun aStaleConfirmationDeletesNothing() =
        runBlocking {
            val kept = saveVoiceDraft(WIPED)
            val state = appState()
            assertTrue(state.accountWipeCleanupJournal().record(AccountWipeCleanup(WIPED, shareAccount = null)))
            val cleanup = AccountWipeCleanup(WIPED, null, removed = true)
            assertFalse(state.finishAccountWipeCleanup(cleanup, shareFiles()) { false })
            assertTrue(kept.isFile)
            assertEquals(false, state.readAccountWipeCleanup { pendingFor(WIPED) }?.removed)
            assertTrue("an unconfirmed record leaves the session open", state.clearWipedDrafts(WIPED))
            assertTrue(kept.isFile)
            assertTrue(state.accountWipeCleanupJournal().finish(WIPED))
        }

    /** A failed editor-session persistence keeps WipeReport incomplete, retries, and preserves surviving leases. */
    @Test
    fun failedEditorSessionRemovalPreventsACleanReceiptAndRetriesWhilePreservingSurvivingAccountSources() =
        runBlocking {
            verifyFailedEditorWipeCleanupRetries(failSessionRemoval = true, failSourceReconcile = false)
        }

    /** A failed source-lease reconciliation keeps WipeReport incomplete, retries, and preserves surviving leases. */
    @Test
    fun failedEditorSourceReconciliationPreventsACleanReceiptAndRetriesWhilePreservingSurvivingAccountSources() =
        runBlocking {
            verifyFailedEditorWipeCleanupRetries(failSessionRemoval = false, failSourceReconcile = true)
        }

    /**
     * Starting a destructive wipe over an owed sign-out voice cleanup persists `voicePending` in the journal so a
     * crash or null-return failure before confirmation still blocks sign-in and purges voice drafts after restart
     * without discarding shares that the unconfirmed wipe did not remove.
     */
    @Test
    fun prepareWipeOverPendingSignOutVoiceCleanupPersistsVoiceObligationAcrossRestart() =
        runBlocking {
            val files = shareFiles()
            val shareAccount = account(WIPED).accountIdHex
            val removedVoice = saveVoiceDraft(WIPED)
            val retainedShare = stagedFile(files, shareAccount)
            val chatDirectory = checkNotNull(removedVoice.parentFile)
            val state = appState()
            try {
                state.recordSignedOutVoiceCleanup(WIPED)
                assertTrue(state.prepareAccountWipeCleanup(WIPED, shareAccount, retireSession = false))
                val persisted = checkNotNull(state.readAccountWipeCleanup { pendingFor(WIPED) })
                assertFalse(persisted.removed)
                assertFalse(persisted.voiceOnly)
                assertTrue("wipe record must durably carry voicePending on disk", persisted.voicePending)

                // Simulate a restart (fresh AppState, no in-memory unrecorded voice set) before sign-in.
                val restarted = appState()
                assertTrue(chatDirectory.setWritable(false))
                val blocked =
                    try {
                        restarted.clearWipedDrafts(WIPED)
                    } finally {
                        assertTrue(chatDirectory.setWritable(true))
                    }
                assertFalse("sign-in must stay closed while owed signed-out voice drafts remain", blocked)
                assertTrue(removedVoice.isFile)
                assertTrue(restarted.clearWipedDrafts(WIPED))
                assertFalse("owed voice drafts must be purged before opening the session", removedVoice.exists())
                assertNotNull("unconfirmed wipe must preserve shares on sign-in", files.resolve(retainedShare))
                val settled = checkNotNull(restarted.readAccountWipeCleanup { pendingFor(WIPED) })
                assertFalse(settled.voicePending)
                assertFalse(settled.removed)

                // A rejected wipe restores the durable voice-only obligation cleanly from disk.
                assertTrue(restarted.accountWipeCleanupJournal().finish(WIPED))
                restarted.recordSignedOutVoiceCleanup(WIPED)
                assertTrue(restarted.prepareAccountWipeCleanup(WIPED, shareAccount, retireSession = false))
                restarted.discardRejectedAccountWipeCleanup(WIPED, retireSession = false)
                val restored = checkNotNull(restarted.readAccountWipeCleanup { pendingFor(WIPED) })
                assertTrue(restored.removed)
                assertTrue(restored.voiceOnly)
                assertTrue(restarted.accountWipeCleanupJournal().finish(WIPED))
            } finally {
                files.leases.releaseAccount(shareAccount)
            }
        }

    /**
     * An unreadable cleanup record constructs a worst-case fallback with `editorPending = true`, so signing in
     * still retries photo-editor session and exclusive-source cleanup after restart while keeping surviving leases.
     */
    @Test
    fun unreadableJournalRecordFallbackSetsEditorPendingAndRetriesEditorCleanup() =
        runBlocking {
            val sessionPersistence = FaultyEditorStringStore()
            val sourceRecords = FaultyEditorStringStore()
            val payloads = InMemoryEditorPayloadStore()
            val sessions = EditorSessionStore(sessionPersistence)
            val sources = EditorSourceStore(payloads, sourceRecords)

            val exclusiveLease = (sources.stageBytes(byteArrayOf(1, 2, 3)) as EditorSourceStageResult.Success).lease
            val sharedBytes = byteArrayOf(4, 5, 6)
            val sharedLease = (sources.stageBytes(sharedBytes) as EditorSourceStageResult.Success).lease
            assertNotNull(sources.retain(sharedLease.id))

            assertTrue(sessions.savePending(editorSession(WIPED, "att-exclusive", exclusiveLease.id)))
            assertTrue(sessions.savePending(editorSession(WIPED, "att-shared", sharedLease.id)))
            assertTrue(sessions.savePending(editorSession(SURVIVING, "att-surviving", sharedLease.id)))

            val state = appState()
            installEditorStores(state, sessions, sources)
            val journal = state.accountWipeCleanupJournal()
            assertTrue(journal.record(AccountWipeCleanup(WIPED, account(WIPED).accountIdHex, removed = true)))
            journalDirectory()
                .listFiles()
                .orEmpty()
                .single { it.name.endsWith(".json") }
                .writeText("{")

            sessionPersistence.failReplace = true
            assertFalse("session must stay closed while editor cleanup fails", state.clearWipedDrafts(WIPED))
            val rewritten = checkNotNull(state.readAccountWipeCleanup { pendingFor(WIPED) })
            assertTrue(rewritten.removed)
            assertTrue("unreadable fallback must set editorPending = true", rewritten.editorPending)
            assertNotNull(sources.bytes(exclusiveLease.id))

            sessionPersistence.failReplace = false
            assertTrue(state.clearWipedDrafts(WIPED))
            assertNull("exclusive wiped editor source must be purged on retry", sources.bytes(exclusiveLease.id))
            assertTrue(
                "surviving account's shared source must stay intact",
                sources.bytes(sharedLease.id)?.contentEquals(sharedBytes) == true,
            )
            assertEquals(1, sources.lease(sharedLease.id)?.references)
            assertFalse(journal.hasRecord(WIPED))
        }

    private suspend fun verifyFailedEditorWipeCleanupRetries(
        failSessionRemoval: Boolean,
        failSourceReconcile: Boolean,
    ) {
        val sessionPersistence = FaultyEditorStringStore()
        val sourceRecords = FaultyEditorStringStore()
        val payloads = InMemoryEditorPayloadStore()
        val sessions = EditorSessionStore(sessionPersistence)
        val sources = EditorSourceStore(payloads, sourceRecords)

        val exclusiveBytes = byteArrayOf(1, 2, 3)
        val sharedBytes = byteArrayOf(4, 5, 6)
        val exclusiveLease = (sources.stageBytes(exclusiveBytes) as EditorSourceStageResult.Success).lease
        val sharedLease = (sources.stageBytes(sharedBytes) as EditorSourceStageResult.Success).lease
        assertNotNull(sources.retain(sharedLease.id))

        assertTrue(sessions.savePending(editorSession(WIPED, "att-exclusive", exclusiveLease.id)))
        assertTrue(sessions.savePending(editorSession(WIPED, "att-shared", sharedLease.id)))
        assertTrue(sessions.savePending(editorSession(SURVIVING, "att-surviving", sharedLease.id)))

        val state = appState()
        installEditorStores(state, sessions, sources)
        sessionPersistence.failReplace = failSessionRemoval
        sourceRecords.failReplace = failSourceReconcile

        val completion = checkNotNull(state.signOutAndWipeActiveAccount())
        assertTrue(completion.native.localCleanup.completed)
        assertFalse("failed editor cleanup must not produce a clean wipe report", completion.report.clean)
        val localStage = completion.report.stages.single { it.stage == WipeStage.WipingLocalData }
        assertTrue(localStage.hasIssues)
        assertEquals(true, state.readAccountWipeCleanup { pendingFor(WIPED) }?.editorPending)
        assertNotNull("unreconciled exclusive source still exists before retry", sources.bytes(exclusiveLease.id))

        sessionPersistence.failReplace = false
        sourceRecords.failReplace = false
        state.scheduleAccountResidueReconciliation(listOf(account(SURVIVING)), state.accountListLifetime.advance())
        withTimeout(RETRY_TIMEOUT_MS) {
            while (state.readAccountWipeCleanup { pendingFor(WIPED) } != null) delay(RETRY_POLL_MS)
        }
        assertNull("wiped account's exclusive editor source must be removed on retry", sources.bytes(exclusiveLease.id))
        assertTrue(
            "source still referenced by surviving account must remain intact",
            sources.bytes(sharedLease.id)?.contentEquals(sharedBytes) == true,
        )
        assertEquals(1, sources.lease(sharedLease.id)?.references)
    }

    private fun editorSession(
        account: String,
        attachmentId: String,
        leaseId: String,
    ) = EditorAttachmentSession(
        accountRef = account,
        groupIdHex = GROUP,
        attachmentId = attachmentId,
        attachmentDigest = "digest-$attachmentId",
        sourceLeaseId = leaseId,
        qualityPreference = "standard",
        recipe = PhotoEditRecipe.Original,
        phase = EditorSessionPhase.Pending,
        updatedAtMs = 1L,
    )

    private fun installEditorStores(
        state: WhiteNoiseAppState,
        sessions: EditorSessionStore,
        sources: EditorSourceStore,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredField("editorSessionStore")
            .apply { isAccessible = true }
            .set(state, sessions)
        WhiteNoiseAppState::class.java
            .getDeclaredField("editorSourceStore")
            .apply { isAccessible = true }
            .set(state, sources)
    }

    private class FaultyEditorStringStore : EditorStringStore {
        private var values = linkedMapOf<String, String>()
        var failReplace = false

        override fun readAll(): Map<String, String> = LinkedHashMap(values)

        override fun replaceAll(values: Map<String, String>): Boolean {
            if (failReplace) return false
            this.values = LinkedHashMap(values)
            return true
        }

        override fun clear() {
            values.clear()
        }
    }

    private class InMemoryEditorPayloadStore : EditorEncryptedPayloadStore {
        private val entries = linkedMapOf<String, ByteArray>()

        override fun prepare() = Unit

        override fun contains(key: String): Boolean = key in entries

        override fun get(key: String): ByteArray? = entries[key]?.copyOf()

        override fun put(
            key: String,
            bytes: ByteArray,
        ): Boolean {
            entries[key] = bytes.copyOf()
            return true
        }

        override fun remove(key: String) {
            entries.remove(key)
        }

        override fun clear() {
            entries.clear()
        }
    }

    private fun shareFiles(): PrivateShareFiles = PrivateShareFiles(context)

    private fun journalDirectory(): File = context.noBackupFilesDir.resolve("account-wipe-cleanup")

    private fun appState(
        accounts: List<AccountSummaryFfi> = listOf(account(WIPED), account(SURVIVING)),
        preferences: SharedPreferences? = null,
        accountIdHexResolver: suspend (String) -> String? = { null },
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = accountIdHexResolver,
            preferences = preferences,
            accounts = accounts,
            activeAccountRef = WIPED,
        ).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }

    /** Saves a real indexed take in the same private store the app's voice owner opens. */
    private fun saveVoiceDraft(account: String): File {
        val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
        val key = VoiceNoteKey(account, GROUP)
        val capture =
            store.recordingDirectory(key).resolve("voice-fixture.m4a").apply { writeBytes(minimalCleanM4aBytes()) }
        return checkNotNull(store.commit(key, capture, 2_000L, stopReason = null)).file
    }

    /** Creates a completed one-byte original held by an account-scoped shelf lease. */
    private fun stagedFile(
        files: PrivateShareFiles,
        account: String,
    ): Uri {
        val (uri, file) = files.newFile()
        file.writeBytes(byteArrayOf(1))
        files.finish(uri, "file", "application/octet-stream", 1)
        files.leases.saveShelf(account, GROUP, listOf(uri))
        return uri
    }
}

private const val WIPED = "wiped-account"
private const val SURVIVING = "surviving-account"
private const val GROUP = "aa11bb22"
private const val RETRY_TIMEOUT_MS = 20_000L
private const val RETRY_POLL_MS = 10L

/** A locally signing account summary whose id is derived from the label hash. */
private fun account(label: String) =
    StateRecords.accountSummary(
        label = label,
        accountIdHex =
            label
                .hashCode()
                .toUInt()
                .toString(16)
                .padStart(8, '0'),
    )
