package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.ContinuationInterceptor

/** Verifies retained composer geometry follows real leave and local-delete commit boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // Scenarios share one controller fixture; split by topic from a larger suite.
internal class ComposerExpansionLeaveDeleteLifecycleTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** Runs [block] against a seeded chat-list controller that is cleared afterwards. */
    private inline fun LifecycleFixture.withChats(block: (ChatsController) -> Unit) {
        val controller = seededChatsController()
        try {
            block(controller)
        } finally {
            controller.onCleared()
        }
    }

    /**
     * Runs a removal test with Main dispatched on its own blocking loop. Voice draft file work resumes on Main, which
     * the paused Robolectric looper would not run while the test thread blocks.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun runWithMainLoop(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            try {
                block()
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Runs due Main loop work, then idles the looper; a 16 ms chat-list publication queued earlier runs first. */
    private suspend fun settleMain(millis: Long = 20L) {
        delay(millis)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
    }

    /** Idles the main looper until [done], for work that hops through the production IO pool the test cannot drive. */
    private fun idleMainUntil(
        work: String,
        done: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (!done()) {
            check(System.nanoTime() < deadline) { "Timed out after 5 s waiting for $work" }
            Thread.sleep(1L)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun successfulChatListLeaveClearsOnlyTheRemovedConversationGeometry() =
        runBlocking {
            val fixture = fixture()
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            fixture.withChats { controller ->
                assertEquals(retained, fixture.expansion(GROUP_ID))
                assertTrue(controller.leaveGroup(GROUP_ID))
                assertEquals(1, fixture.calls.leave.get())
                assertNull(fixture.expansion(GROUP_ID))
                assertEquals(other, fixture.expansion(OTHER_GROUP))
            }
        }

    @Test
    fun acceptedLeavePreservesTranscriptsUntilMembershipSettles() =
        runBlocking {
            for (fromChats in listOf(false, true)) {
                val fixture = fixture(leaveConfirmed = false)
                val chats = fixture.seededChatsController()
                fixture.appState.attachChatsController(chats)
                val cache = fixture.appState.receivedVoiceTranscripts
                val transcript = AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Cached words")
                val scope = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
                scope.storeResult("recording", transcript)
                scope.setShown("message", true)
                try {
                    val accepted =
                        if (fromChats) chats.leaveGroup(GROUP_ID) else fixture.conversationController.leaveGroup()
                    assertTrue(accepted)
                    assertEquals(1, fixture.calls.leave.get())
                    fixture.conversationController.refreshMembers()
                    assertTrue(fixture.conversationController.membersVerified)
                    assertEquals(SelfMembershipFfi.LEFT, fixture.conversationController.group.selfMembership)
                    assertTrue(scope.active)
                    val pending =
                        fixture.groupRecord.copy(
                            selfMembership = SelfMembershipFfi.LEFT,
                            leaveRequestPending = true,
                            leaveRequestedAtMs = 1uL,
                            leaveBlocked = true,
                        )
                    chats.foldGroupRecordForTest(pending)
                    assertTrue(scope.active)
                    chats.foldGroupRecordForTest(fixture.groupRecord)
                    assertEquals(transcript, scope.result("recording"))
                    assertTrue(scope.shown("message"))
                    chats.foldGroupRecordForTest(
                        pending.copy(leaveRequestPending = false, leaveRequestedAtMs = null, leaveBlocked = false),
                    )
                    assertFalse(scope.active)
                    val reopened = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
                    assertNull(reopened.result("recording"))
                    assertFalse(reopened.shown("message"))
                } finally {
                    fixture.appState.attachChatsController(null)
                    chats.onCleared()
                    fixture.conversationController.onCleared()
                }
            }
        }

    @Test
    fun failedChatListLeaveRetainsTheConversationGeometry() =
        runBlocking {
            val fixture = fixture(failLeave = true)
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            fixture.withChats { controller ->
                assertFalse(controller.leaveGroup(GROUP_ID))
                assertEquals(1, fixture.calls.leave.get())
                assertEquals(retained, fixture.expansion(GROUP_ID))
            }
        }

    /** A committed local delete clears the removed chat's composer geometry and voice draft only. */
    @Test
    fun successfulLocalDeleteClearsOnlyTheRemovedConversationGeometry() =
        runWithMainLoop {
            val fixture = fixture()
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            val removedTake = saveVoiceDraft(GROUP_ID)
            val retainedTake = saveVoiceDraft(OTHER_GROUP)
            fixture.withChats { controller ->
                assertEquals(retained, fixture.expansion(GROUP_ID))
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, fixture.calls.delete.get())
                assertFalse(removedTake.exists())
                assertTrue(retainedTake.isFile)
                assertNull(fixture.expansion(GROUP_ID))
                assertEquals(other, fixture.expansion(OTHER_GROUP))
            }
        }

    /** A failed native delete preserves both the composer geometry and the saved take. */
    @Test
    fun failedLocalDeleteRetainsTheConversationGeometry() =
        runWithMainLoop {
            val fixture = fixture(failDelete = true)
            val retainedTake = saveVoiceDraft(GROUP_ID)
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            fixture.withChats { controller ->
                assertFalse(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                assertTrue(retainedTake.isFile)
                assertEquals(1, fixture.calls.delete.get())
                assertEquals(retained, fixture.expansion(GROUP_ID))
            }
        }

    /** An account-wide group update purges the exact evicted chat even with no mounted conversation. */
    @Test
    fun projectedEvictionPurgesADetachedVoiceDraft() {
        val fixture = fixture(attachConversationController = false)
        val evictedTake = saveVoiceDraft(GROUP_ID)
        val retainedTake = saveVoiceDraft(OTHER_GROUP)
        val chats = fixture.seededChatsController()
        try {
            chats.foldGroup(group().copy(selfMembership = SelfMembershipFfi.REMOVED))
            // The purge deletes on the production IO pool and then finishes on Main, so Main is idled until it lands.
            idleMainUntil("the evicted voice draft purge") { !evictedTake.exists() }
            assertFalse(evictedTake.exists())
            assertTrue(retainedTake.isFile)
        } finally {
            chats.onCleared()
        }
    }

    /** Confirmed eviction purges only its chat even when another profile is selected during the native read. */
    @Test
    fun runtimeEvictionPurgesAfterNativeReadback() =
        runBlocking {
            val inactive = "inactive-account"
            val cases =
                listOf(
                    inactive to SelfMembershipFfi.MEMBER,
                    inactive to SelfMembershipFfi.REMOVED,
                    ACCOUNT_REF to SelfMembershipFfi.REMOVED,
                )
            for ((account, membership) in cases) {
                val take = saveVoiceDraft(GROUP_ID, account = account)
                val retainedTake = saveVoiceDraft(OTHER_GROUP, account = account)
                val fixture =
                    fixture(
                        attachConversationController = false,
                        groupRecord = group().copy(selfMembership = membership),
                    )
                val appState = fixture.appState
                val selection = appState.accountSwitchHandoff
                fixture.calls.onChatListRow = { selection.beginRequest("another-profile") }
                appState.reconcileCaptureEviction(VoiceNoteKey(account, GROUP_ID), appState.marmot())
                assertEquals(1, fixture.calls.chatListRow.get())
                assertEquals(membership == SelfMembershipFfi.MEMBER, take.isFile)
                assertTrue(retainedTake.isFile)
            }
        }

    /** A failed first lookup leaves the take alone and durably asks the process owner to read membership again. */
    @Test
    fun firstEvictionReadFailureQueuesARecheck() =
        runBlocking {
            val take = saveVoiceDraft(GROUP_ID)
            val fixture = fixture(attachConversationController = false)
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            fixture.calls.onChatListRow = { throw MarmotKitException.TransportClosed() }
            appState.reconcileCaptureEviction(key, appState.marmot())
            assertEquals(1, fixture.calls.chatListRow.get())
            assertTrue(take.isFile)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val journal = VoiceDraftEvictionJournal(context.noBackupFilesDir.resolve("voice-draft-evictions"))
            assertEquals(mapOf(key to false), journal.pending())
        }

    /** An absence read interrupted by a new take cannot give an old local-delete journal authority over it. */
    @Test(timeout = 10_000)
    fun localDeleteReplayPreservesACaptureCreatedDuringAbsenceRead() =
        runWithMainLoop {
            saveVoiceDraft(GROUP_ID)
            val fixture = fixture(attachConversationController = false, missingProjection = MissingProjection.JOINED)
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val cache = appState.receivedVoiceTranscripts
            val removedTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
            val otherTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = OTHER_GROUP)
            removedTranscript.storeResult("recording", AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Cached words"))
            val journal = appState.localGroupDeleteCleanupJournal
            val intent = PendingLocalGroupDeleteCleanup(ACCOUNT_REF, GROUP_ID, emptyList(), emptySet())
            journal.stage(intent)
            val reading = CompletableDeferred<Unit>()
            val finishRead = CountDownLatch(1)
            fixture.calls.onChatListRow = {
                reading.complete(Unit)
                finishRead.await()
            }
            val readback = launch { appState.reconcilePendingLocalGroupDeleteCleanups() }
            val replacement =
                try {
                    reading.await()
                    saveVoiceDraft(GROUP_ID).also { appState.voiceNotes.bind(key) { true } }
                } finally {
                    finishRead.countDown()
                }
            readback.join()
            assertEquals(1, fixture.calls.chatListRow.get())
            assertFalse(removedTranscript.active)
            assertTrue(otherTranscript.active)
            assertTrue(replacement.isFile)
            assertEquals(replacement, appState.awaitRestoredVoiceDraft(key))
            assertEquals(intent, journal.find(ACCOUNT_REF, GROUP_ID))
        }

    /** A confirmed delete defers client cleanup for a replacement take while native readback is unavailable. */
    @Test
    fun localDeleteCommitPreservesAReplacementVoiceTake() =
        runBlocking {
            saveVoiceDraft(GROUP_ID)
            val fixture = fixture(attachConversationController = false)
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val cache = appState.receivedVoiceTranscripts
            val removedTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = GROUP_ID)
            val otherTranscript = VoiceTranscriptionScope(cache, ACCOUNT_REF, automatic = false, group = OTHER_GROUP)
            removedTranscript.storeResult("recording", AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, "Cached words"))
            lateinit var replacement: File
            val cleanupComplete =
                appState.deleteChatGroupLocalWithRecovery(
                    LocalGroupRemovalRequest(ACCOUNT_REF, GROUP_ID, forgetProtocol = false),
                    isCurrent = { true },
                    readinessBudget = LocalGroupDeleteReadinessBudget(),
                    onNativeCommitted = {
                        fixture.calls.onChatListRow = { throw MarmotKitException.TransportClosed() }
                        replacement = saveVoiceDraft(GROUP_ID)
                        appState.voiceNotes.bind(key) { true }
                        // Publish before the deferred retry starts; a retry that sees recovery pending retires it.
                        runBlocking { appState.awaitRestoredVoiceDraft(key) }
                    },
                )
            assertEquals(1, fixture.calls.delete.get())
            assertFalse(cleanupComplete)
            assertFalse(removedTranscript.active)
            assertTrue(otherTranscript.active)
            assertTrue(replacement.isFile)
            assertEquals(replacement, appState.awaitRestoredVoiceDraft(key))
            assertTrue(appState.localGroupDeleteCleanupJournal.hasPending())
        }

    /** A failed voice purge during Delete cannot make the removed take appear after rejoin and restart. */
    @Test
    fun deletedVoiceDraftStaysRetired() = runWithMainLoop { assertRemovedTakeRetired(forgetProtocol = false) }

    /** Forget shares the same durable retirement as Delete. */
    @Test
    fun forgottenVoiceDraftStaysRetired() = runWithMainLoop { assertRemovedTakeRetired(forgetProtocol = true) }

    /** A detached eviction keeps its retry when the filesystem rejects both deletion and isolation. */
    @Test
    fun failedEvictionPurgeIsRetried() =
        runBlocking {
            val take = saveVoiceDraft(GROUP_ID)
            val directory = checkNotNull(take.parentFile)
            val accountDirectory = checkNotNull(directory.parentFile)
            val fixture =
                fixture(
                    attachConversationController = false,
                    groupRecord = group().copy(selfMembership = SelfMembershipFfi.REMOVED),
                )
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val runtime = appState.marmot()
            assertTrue(directory.setWritable(false))
            try {
                assertTrue(accountDirectory.setWritable(false))
                appState.reconcileCaptureEviction(key, runtime)
                assertTrue(take.isFile)
                assertNull(appState.voiceNotes.draft(key))
                assertTrue(appState.voiceDraftEvictions.contains(key))
            } finally {
                val accountRestored = accountDirectory.setWritable(true)
                val chatRestored = directory.setWritable(true)
                assertTrue(accountRestored && chatRestored)
            }
            appState.reconcileCaptureEviction(key, runtime)
            assertFalse(directory.exists())
            assertFalse(appState.voiceDraftEvictions.contains(key))
        }

    /** A take saved after a native eviction read begins cannot be removed by that older result. */
    @Test(timeout = 10_000)
    fun evictionReadbackPreservesANewerVoiceDraft() =
        runBlocking {
            saveVoiceDraft(GROUP_ID)
            val fixture =
                fixture(
                    attachConversationController = false,
                    groupRecord = group().copy(selfMembership = SelfMembershipFfi.REMOVED),
                )
            val appState = fixture.appState
            val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
            val reading = CompletableDeferred<Unit>()
            val finishRead = CountDownLatch(1)
            fixture.calls.onChatListRow = {
                reading.complete(Unit)
                finishRead.await()
            }
            val readback = launch { appState.reconcileCaptureEviction(key, appState.marmot()) }
            val replacement =
                try {
                    reading.await()
                    saveVoiceDraft(GROUP_ID).also { appState.voiceNotes.bind(key) { true } }
                } finally {
                    finishRead.countDown()
                }
            readback.join()
            assertTrue(replacement.isFile)
            assertEquals(replacement, appState.awaitRestoredVoiceDraft(key))
            assertTrue(appState.voiceDraftEvictions.contains(key))
        }

    @Test(timeout = 10_000)
    fun closedTransportRetriesLocalDeleteAndCleansUpOnce() =
        runWithMainLoop {
            val fixture = fixture(deleteTransportFailures = 1)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("keep until commit"))
            // The test blocks Robolectric's main thread during deletion, so finish its queued draft write first.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            retainExpansion(fixture.appState, GROUP_ID)
            fixture.withChats { controller ->
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                settleMain()
                assertEquals(2, fixture.calls.delete.get())
                assertEquals(2, fixture.calls.chatListRow.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
                assertNull(fixture.expansion(GROUP_ID))
                assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            }
        }

    @Test(timeout = 10_000)
    fun committedLocalDeleteWithLostResponseDoesNotRepeatWipe() =
        runWithMainLoop {
            val fixture = fixture(deleteTransportFailures = 1, commitBeforeTransportFailure = true)
            fixture.withChats { controller ->
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                settleMain()
                assertEquals(1, fixture.calls.delete.get())
                assertEquals(2, fixture.calls.chatListRow.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
            }
        }

    @Test(timeout = 10_000)
    fun committedLocalDeleteStillClearsLocalArtifactsWhenNativeDraftCleanupFails() =
        runWithMainLoop {
            val fixture = fixture(failDraftDelete = true)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("remove locally"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            retainExpansion(fixture.appState, GROUP_ID)
            fixture.withChats { controller ->
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                settleMain()
                assertEquals(1, fixture.calls.delete.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
                assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
                assertNull(fixture.expansion(GROUP_ID))
            }
        }

    @Test(timeout = 10_000)
    fun exhaustedClosedTransportRestoresRowDraftAndGeometry() =
        // Virtual time skips the retry backoff between the closed-transport attempts.
        runTest {
            val fixture = fixture(deleteTransportFailures = IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("still drafting"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            fixture.withChats { controller ->
                assertFalse(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS, fixture.calls.delete.get())
                assertEquals(1, controller.items.count { it.group.groupIdHex == GROUP_ID })
                assertEquals("still drafting", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(retained, fixture.expansion(GROUP_ID))
            }
        }

    /** An explicit departure completes before local deletion is admitted. */
    @Test
    fun leaveAndDeleteWaitsForLeaveBeforeDeleting() =
        runWithMainLoop {
            val fixture = fixture()
            fixture.withChats { controller ->
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
            }
        }

    /** A rejected departure must never delete history. */
    @Test
    fun rejectedLeaveAndDeletePreservesLocalData() =
        runWithMainLoop {
            val fixture = fixture(failLeave = true)
            val retained = retainExpansion(fixture.appState)
            fixture.withChats { controller ->
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave"), fixture.calls.order)
                assertEquals(retained, fixture.expansion(GROUP_ID))
            }
        }

    /** Cleanup failure is not complete deletion and does not undo or replay departure. */
    @Test
    fun leaveAndDeleteReportsIncompleteCleanup() =
        runWithMainLoop {
            val fixture = fixture(failDelete = true)
            fixture.withChats { controller ->
                withTimeout(10_000L) {
                    while (controller.items.isEmpty()) settleMain()
                    val initialRow = controller.items.single()
                    assertEquals(GROUP_ID, initialRow.group.groupIdHex)

                    val deleteStarted = CompletableDeferred<Unit>()
                    val finishDelete = CountDownLatch(1)
                    fixture.calls.onDeleteAttempt = {
                        deleteStarted.complete(Unit)
                        finishDelete.await()
                    }
                    val deletion = async { controller.leaveAndDeleteFromChatList(GROUP_ID) }
                    try {
                        deleteStarted.await()
                        // Wait for the optimistic removal to publish before returning the rejection.
                        while (controller.items.isNotEmpty()) settleMain()
                    } finally {
                        finishDelete.countDown()
                    }
                    assertFalse(deletion.await())
                    assertEquals(listOf("leave", "delete"), fixture.calls.order)
                    while (controller.items.isEmpty()) settleMain()
                    assertTrue(controller.items.single().removedFromGroup(ACCOUNT_ID))
                }
            }
        }

    /** A request still awaiting native departure confirmation keeps local history. */
    @Test
    fun unconfirmedLeaveNeverDeletesHistory() =
        runWithMainLoop {
            val fixture = fixture(leaveConfirmed = false)
            fixture.withChats { controller ->
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave"), fixture.calls.order)
                assertEquals(0, fixture.calls.delete.get())
                assertEquals(
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.toast_leave_not_confirmed_history_kept),
                    fixture.appState.transientNotice?.title,
                )
            }
        }

    /** Native LEFT is provisional while the blocked leave can still be cancelled. */
    @Test
    fun blockedLeaveCannotAdmitHistoryDeletion() =
        runWithMainLoop {
            val fixture =
                fixture(
                    groupRecord =
                        group().copy(
                            selfMembership = SelfMembershipFfi.LEFT,
                            leaveRequestPending = true,
                            leaveRequestedAtMs = 1uL,
                            leaveBlocked = true,
                        ),
                )
            val retained = retainExpansion(fixture.appState)
            fixture.withChats { controller ->
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertEquals(retained, fixture.expansion(GROUP_ID))
            }
        }

    /** The last member resets native state rather than retaining a joined group behind local deletion. */
    @Test
    fun soleMemberDepartureForgetsProtocolState() =
        runWithMainLoop {
            val fixture = fixture(soleMember = true, groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            fixture.withChats { controller ->
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("forget"), fixture.calls.order)
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(0, fixture.calls.delete.get())
                settleMain()
                assertTrue(controller.items.isEmpty())
            }
        }

    /** A shared group must retain an administrator before departure can begin. */
    @Test
    fun soleAdminOfSharedGroupCannotLeaveAndDelete() =
        runWithMainLoop {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            fixture.withChats { controller ->
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(0, fixture.calls.delete.get())
                assertFalse(controller.items.isEmpty())
            }
        }

    /** Rebinding after departure must not retarget cleanup to a successor account. */
    @Test
    fun retiredControllerNeverAdmitsDeletionAfterLeave() =
        runWithMainLoop {
            lateinit var controller: ChatsController
            val fixture = fixture(leaveResultHook = { controller.onCleared() })
            controller = fixture.seededChatsController()
            assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
            assertEquals(listOf("leave"), fixture.calls.order)
            assertEquals(0, fixture.calls.delete.get())
        }

    @Test
    fun failedAuthoritativeRosterNeverMutatesEvenWhenCachedMembersExist() =
        runWithMainLoop {
            val fixture = fixture(failRosterRead = true)
            fixture.withChats { controller ->
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertFalse(controller.items.isEmpty())
            }
        }

    @Test
    fun administratorWithAnotherAdminDemotesBeforeLeavingAndDeleting() =
        runWithMainLoop {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID, PEER_ID)))
            fixture.withChats { controller ->
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("demote", "leave", "delete"), fixture.calls.order)
            }
        }

    @Test
    fun acceptedHandoverAndDemotionAreNotRepeatedAfterRejectedLeave() =
        runWithMainLoop {
            val fixture = fixture(failLeave = true, groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            fixture.withChats { controller ->
                val candidate = controller.prepareChatListDeparture(GROUP_ID).single()
                assertFalse(controller.transferAdminThenDeleteFromChatList(GROUP_ID, candidate))
                assertEquals(listOf("promote", "demote", "leave"), fixture.calls.order)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("promote", "demote", "leave", "leave"), fixture.calls.order)
                assertEquals(0, fixture.calls.delete.get())
            }
        }

    @Test
    fun staleAdministratorSuccessorCannotBeGrantedOrDeleted() =
        runBlocking {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            fixture.withChats { controller ->
                val stale = AppGroupMemberRecordFfi(memberIdHex = "departed-member", account = null, local = false)
                assertFalse(controller.transferAdminThenDeleteFromChatList(GROUP_ID, stale))
                assertTrue(fixture.calls.order.isEmpty())
            }
        }

    @Test
    fun missingProjectionStillLeavesJoinedNativeGroupBeforeDeleting() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.JOINED)
            fixture.withChats { controller ->
                assertTrue(controller.prepareChatListDeparture(GROUP_ID).isEmpty())
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
            }
        }

    @Test
    fun missingProjectionStillRequiresAdministratorHandover() =
        runWithMainLoop {
            val fixture =
                fixture(
                    missingProjection = MissingProjection.JOINED,
                    groupRecord = group().copy(admins = listOf(ACCOUNT_ID)),
                )
            fixture.withChats { controller ->
                val candidate = controller.prepareChatListDeparture(GROUP_ID).single()
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertTrue(controller.transferAdminThenDeleteFromChatList(GROUP_ID, candidate))
                assertEquals(listOf("promote", "demote", "leave", "delete"), fixture.calls.order)
            }
        }

    @Test
    fun missingProjectionWithUnavailableRosterPreservesHistory() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.JOINED, failRosterRead = true)
            fixture.withChats { controller ->
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
            }
        }

    /** Verifies exact native UnknownGroup absence cleans up the projection without repeating leave. */
    @Test
    fun exactNativeAbsenceAllowsCleanupWithoutRepeatedLeave() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.UNKNOWN_GROUP)
            fixture.withChats { controller ->
                assertTrue(controller.prepareChatListDeparture(GROUP_ID).isEmpty())
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                // Exact native absence retires the projection without replaying a destructive command.
                assertTrue(fixture.calls.order.isEmpty())
                withTimeout(5_000L) { while (controller.items.isNotEmpty()) settleMain() }
                assertTrue(controller.items.isEmpty())
                assertFalse(fixture.appState.localGroupDeleteCleanupJournal.hasPending())
            }
        }

    @Test
    fun unknownGroupForAnotherTargetNeverAuthorizesDeletion() =
        runWithMainLoop {
            val fixture = fixture(missingProjection = MissingProjection.WRONG_GROUP)
            fixture.withChats { controller ->
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
            }
        }
}
