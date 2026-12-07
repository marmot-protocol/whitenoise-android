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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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

/** Verifies retained composer geometry follows real leave and local-delete commit boundaries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // Scenarios share one controller fixture; split by topic from a larger suite.
internal class ComposerExpansionLeaveDeleteLifecycleTest : ComposerExpansionDestructiveLifecycleFixture() {
    @Test
    fun successfulChatListLeaveClearsOnlyTheRemovedConversationGeometry() =
        runBlocking {
            val fixture = fixture()
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
                assertTrue(controller.leaveGroup(GROUP_ID))

                assertEquals(1, fixture.calls.leave.get())
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(
                    other,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, OTHER_GROUP),
                )
            } finally {
                controller.onCleared()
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
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveGroup(GROUP_ID))

                assertEquals(1, fixture.calls.leave.get())
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** A committed local delete clears the removed chat's composer geometry and voice draft only. */
    @Test
    fun successfulLocalDeleteClearsOnlyTheRemovedConversationGeometry() =
        runBlocking {
            val fixture = fixture()
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val other = retainExpansion(fixture.appState, OTHER_GROUP)
            val removedTake = saveVoiceDraft(GROUP_ID)
            val retainedTake = saveVoiceDraft(OTHER_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idle()

                assertEquals(1, fixture.calls.delete.get())
                assertFalse(removedTake.exists())
                assertTrue(retainedTake.isFile)
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(
                    other,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, OTHER_GROUP),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** A failed native delete preserves both the composer geometry and the saved take. */
    @Test
    fun failedLocalDeleteRetainsTheConversationGeometry() =
        runBlocking {
            val fixture = fixture(failDelete = true)
            val retainedTake = saveVoiceDraft(GROUP_ID)
            val retained = retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                assertTrue(retainedTake.isFile)

                assertEquals(1, fixture.calls.delete.get())
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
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
        runBlocking {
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

    /** A confirmed live delete also defers client cleanup when the capture changes before it can run. */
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
                        replacement = saveVoiceDraft(GROUP_ID)
                        appState.voiceNotes.bind(key) { true }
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
    fun deletedVoiceDraftStaysRetired() = runBlocking { assertRemovedTakeRetired(forgetProtocol = false) }

    /** Forget shares the same durable retirement as Delete. */
    @Test
    fun forgottenVoiceDraftStaysRetired() = runBlocking { assertRemovedTakeRetired(forgetProtocol = true) }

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
        runBlocking {
            val fixture = fixture(deleteTransportFailures = 1)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("keep until commit"))
            // The test blocks Robolectric's main thread during deletion, so finish its queued draft write first.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(2, fixture.calls.delete.get())
                assertEquals(2, fixture.calls.chatListRow.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
                assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test(timeout = 10_000)
    fun committedLocalDeleteWithLostResponseDoesNotRepeatWipe() =
        runBlocking {
            val fixture = fixture(deleteTransportFailures = 1, commitBeforeTransportFailure = true)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(1, fixture.calls.delete.get())
                assertEquals(2, fixture.calls.chatListRow.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
            } finally {
                controller.onCleared()
            }
        }

    @Test(timeout = 10_000)
    fun committedLocalDeleteStillClearsLocalArtifactsWhenNativeDraftCleanupFails() =
        runBlocking {
            val fixture = fixture(failDraftDelete = true)
            fixture.appState.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("remove locally"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            retainExpansion(fixture.appState, GROUP_ID)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(1, fixture.calls.delete.get())
                assertTrue(controller.items.none { it.group.groupIdHex == GROUP_ID })
                assertTrue(fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
                assertNull(fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID))
            } finally {
                controller.onCleared()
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
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.deleteGroupLocalFromChatList(GROUP_ID, notify = false))
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertEquals(IDEMPOTENT_RUNTIME_MUTATION_RETRY_ATTEMPTS, fixture.calls.delete.get())
                assertEquals(1, controller.items.count { it.group.groupIdHex == GROUP_ID })
                assertEquals("still drafting", fixture.appState.draftFor(ACCOUNT_REF, GROUP_ID))
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** An explicit departure completes before local deletion is admitted. */
    @Test
    fun leaveAndDeleteWaitsForLeaveBeforeDeleting() =
        runBlocking {
            val fixture = fixture()
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    /** A rejected departure must never delete history. */
    @Test
    fun rejectedLeaveAndDeletePreservesLocalData() =
        runBlocking {
            val fixture = fixture(failLeave = true)
            val retained = retainExpansion(fixture.appState)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave"), fixture.calls.order)
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** Cleanup failure is not complete deletion and does not undo or replay departure. */
    @Test
    fun leaveAndDeleteReportsIncompleteCleanup() =
        runBlocking {
            val fixture = fixture(failDelete = true)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
                assertEquals(1, fixture.calls.leave.get())
                assertTrue(controller.items.single().removedFromGroup(ACCOUNT_ID))
            } finally {
                controller.onCleared()
            }
        }

    /** A request still awaiting native departure confirmation keeps local history. */
    @Test
    fun unconfirmedLeaveNeverDeletesHistory() =
        runBlocking {
            val fixture = fixture(leaveConfirmed = false)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave"), fixture.calls.order)
                assertEquals(0, fixture.calls.delete.get())
                assertEquals(
                    AppText.Resource(dev.ipf.whitenoise.android.R.string.toast_leave_not_confirmed_history_kept),
                    fixture.appState.transientNotice?.title,
                )
            } finally {
                controller.onCleared()
            }
        }

    /** Native LEFT is provisional while the blocked leave can still be cancelled. */
    @Test
    fun blockedLeaveCannotAdmitHistoryDeletion() =
        runBlocking {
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
            val controller = fixture.seededChatsController()
            try {
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertEquals(
                    retained,
                    fixture.appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, GROUP_ID),
                )
            } finally {
                controller.onCleared()
            }
        }

    /** The last member resets native state rather than retaining a joined group behind local deletion. */
    @Test
    fun soleMemberDepartureForgetsProtocolState() =
        runBlocking {
            val fixture = fixture(soleMember = true, groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("forget"), fixture.calls.order)
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(0, fixture.calls.delete.get())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertTrue(controller.items.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    /** A shared group must retain an administrator before departure can begin. */
    @Test
    fun soleAdminOfSharedGroupCannotLeaveAndDelete() =
        runBlocking {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertEquals(0, fixture.calls.leave.get())
                assertEquals(0, fixture.calls.delete.get())
                assertFalse(controller.items.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    /** Rebinding after departure must not retarget cleanup to a successor account. */
    @Test
    fun retiredControllerNeverAdmitsDeletionAfterLeave() =
        runBlocking {
            lateinit var controller: ChatsController
            val fixture = fixture(leaveResultHook = { controller.onCleared() })
            controller = fixture.seededChatsController()
            assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
            assertEquals(listOf("leave"), fixture.calls.order)
            assertEquals(0, fixture.calls.delete.get())
        }

    @Test
    fun failedAuthoritativeRosterNeverMutatesEvenWhenCachedMembersExist() =
        runBlocking {
            val fixture = fixture(failRosterRead = true)
            val controller = fixture.seededChatsController()
            try {
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertFalse(controller.items.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun administratorWithAnotherAdminDemotesBeforeLeavingAndDeleting() =
        runBlocking {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID, PEER_ID)))
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("demote", "leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun acceptedHandoverAndDemotionAreNotRepeatedAfterRejectedLeave() =
        runBlocking {
            val fixture = fixture(failLeave = true, groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                val candidate = controller.prepareChatListDeparture(GROUP_ID).single()
                assertFalse(controller.transferAdminThenDeleteFromChatList(GROUP_ID, candidate))
                assertEquals(listOf("promote", "demote", "leave"), fixture.calls.order)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("promote", "demote", "leave", "leave"), fixture.calls.order)
                assertEquals(0, fixture.calls.delete.get())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun staleAdministratorSuccessorCannotBeGrantedOrDeleted() =
        runBlocking {
            val fixture = fixture(groupRecord = group().copy(admins = listOf(ACCOUNT_ID)))
            val controller = fixture.seededChatsController()
            try {
                val stale = AppGroupMemberRecordFfi(memberIdHex = "departed-member", account = null, local = false)
                assertFalse(controller.transferAdminThenDeleteFromChatList(GROUP_ID, stale))
                assertTrue(fixture.calls.order.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun missingProjectionStillLeavesJoinedNativeGroupBeforeDeleting() =
        runBlocking {
            val fixture = fixture(missingProjection = MissingProjection.JOINED)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.prepareChatListDeparture(GROUP_ID).isEmpty())
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertEquals(listOf("leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun missingProjectionStillRequiresAdministratorHandover() =
        runBlocking {
            val fixture =
                fixture(
                    missingProjection = MissingProjection.JOINED,
                    groupRecord = group().copy(admins = listOf(ACCOUNT_ID)),
                )
            val controller = fixture.seededChatsController()
            try {
                val candidate = controller.prepareChatListDeparture(GROUP_ID).single()
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
                assertTrue(controller.transferAdminThenDeleteFromChatList(GROUP_ID, candidate))
                assertEquals(listOf("promote", "demote", "leave", "delete"), fixture.calls.order)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun missingProjectionWithUnavailableRosterPreservesHistory() =
        runBlocking {
            val fixture = fixture(missingProjection = MissingProjection.JOINED, failRosterRead = true)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun exactNativeAbsenceAllowsCleanupWithoutRepeatedLeave() =
        runBlocking {
            val fixture = fixture(missingProjection = MissingProjection.UNKNOWN_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(controller.prepareChatListDeparture(GROUP_ID).isEmpty())
                assertTrue(controller.leaveAndDeleteFromChatList(GROUP_ID))
                // Exact native absence retires the projection without replaying a destructive command.
                assertTrue(fixture.calls.order.isEmpty())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
                assertTrue(controller.items.isEmpty())
                assertFalse(fixture.appState.localGroupDeleteCleanupJournal.hasPending())
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun unknownGroupForAnotherTargetNeverAuthorizesDeletion() =
        runBlocking {
            val fixture = fixture(missingProjection = MissingProjection.WRONG_GROUP)
            val controller = fixture.seededChatsController()
            try {
                assertTrue(runCatching { controller.prepareChatListDeparture(GROUP_ID) }.isFailure)
                assertFalse(controller.leaveAndDeleteFromChatList(GROUP_ID))
                assertTrue(fixture.calls.order.isEmpty())
            } finally {
                controller.onCleared()
            }
        }
}
