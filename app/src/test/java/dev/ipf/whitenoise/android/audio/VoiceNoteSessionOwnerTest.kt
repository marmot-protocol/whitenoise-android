package dev.ipf.whitenoise.android.audio

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.VoiceDraftEvictionCleanup
import dev.ipf.whitenoise.android.state.VoiceDraftEvictionJournal
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** The process-level owner keeps a chat's take beyond its screen and ends it only for account or chat removal. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@Suppress("LargeClass") // One owner fixture covers capture, recovery and purge ordering together.
class VoiceNoteSessionOwnerTest {
    @get:Rule val folder = TemporaryFolder()

    @get:Rule val journalFolder = TemporaryFolder()
    private val chat = VoiceNoteKey("account", "aa".repeat(32))
    private val otherChat = VoiceNoteKey("account", "bb".repeat(32))

    /** Closing a chat keeps a locked take recording and saves an unlocked hold as an interrupted draft. */
    @Test
    fun closingTheChatKeepsALockedTakeRecordingAndTurnsAHoldIntoADraft() =
        runTest {
            val fixture = Fixture(this)
            val locked = fixture.owner.bind(chat) { true }
            runCurrent()
            locked.start()
            runCurrent()
            locked.lock()
            fixture.owner.unbind(chat, locked)
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(locked.isRecording)
            assertEquals(VoiceNoteActivity.Recording, fixture.owner.activity(chat))
            assertSame("returning finds the running take", locked, fixture.owner.bind(chat) { true })
            locked.stop()
            advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
            runCurrent()
            assertEquals(VoiceNoteActivity.Draft, fixture.owner.activity(chat))

            val held = fixture.owner.bind(otherChat) { true }
            runCurrent()
            held.start()
            runCurrent()
            fixture.owner.unbind(otherChat, held)
            runCurrent()
            assertFalse(held.isRecording)
            assertTrue(checkNotNull(fixture.owner.draft(otherChat)).file.isFile)
            assertEquals(VoiceRecordingStopReason.Interrupted, fixture.owner.draft(otherChat)?.stopReason)
            fixture.release()
        }

    /** A second chat cannot start recording while another holds the microphone, and says why. */
    @Test
    fun aSecondChatCannotTakeTheMicrophoneAndSaysWhy() =
        runTest {
            val fixture = Fixture(this)
            val first = fixture.owner.bind(chat) { true }
            runCurrent()
            first.start()
            runCurrent()
            val second = fixture.owner.bind(otherChat) { true }
            runCurrent()
            assertFalse(second.start())
            assertEquals(1, fixture.elsewhere)
            assertTrue(fixture.errors.isEmpty())
            assertTrue(fixture.owner.recordingElsewhere(otherChat))
            assertFalse("dictation cannot take it either", fixture.coordinator.tryAcquire(Any()))
            fixture.release()
        }

    /** A finished draft is restored by a later process and is deleted only by Send or Discard. */
    @Test
    fun aDraftSurvivesTheProcessAndIsDeletedOnlyBySendOrDiscard() =
        runTest {
            val fixture = Fixture(this)
            val recorder = fixture.owner.bind(chat) { true }
            runCurrent()
            recorder.start()
            runCurrent()
            recorder.stop()
            advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
            runCurrent()
            fixture.owner.unbind(chat, recorder)
            val draft = checkNotNull(fixture.owner.draft(chat))

            val restarted = Fixture(this, folder.root)
            restarted.owner.bind(chat) { true }
            runCurrent()
            assertEquals(draft, restarted.owner.draft(chat))
            restarted.owner.consume(chat, draft.file)
            runCurrent()
            assertNull(restarted.owner.draft(chat))
            assertFalse(draft.file.exists())
            fixture.release()
            restarted.release()
        }

    /** A failed consumption marker write keeps the same review available until Discard can commit. */
    @Test
    fun failedDiscardKeepsTheReviewAndAllowsRetry() =
        runTest {
            val fixture = Fixture(this)
            val store = VoiceDraftStore(folder.root)
            val recorder = fixture.owner.bind(chat) { true }
            runCurrent()
            recorder.start()
            runCurrent()
            recorder.stop()
            advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
            runCurrent()
            val draft = checkNotNull(fixture.owner.draft(chat))
            val marker = store.directory(chat).resolve("take.consumed")
            assertTrue(marker.mkdir())
            var failures = 0

            val review =
                VoiceRecordingReview(
                    scope = this,
                    ownerIsCurrent = { true },
                    send = { _, _, _, _ -> error("unexpected send") },
                    deleteFile = { fixture.owner.consume(chat, it) },
                    onDiscardFailure = { failures++ },
                )
            assertTrue(review.adopt(draft.file, draft.durationMs))
            val clip = checkNotNull(review.clip)
            assertFalse(review.discardByUser(clip))
            var started = false
            review.recordAgain(clip) { started = true }

            assertEquals(2, failures)
            assertFalse(started)
            assertSame(clip, review.clip)
            assertSame(draft, fixture.owner.draft(chat))
            assertTrue(draft.file.isFile)

            assertEquals(VoiceDraftRecovery.Ready(draft), store.recover(chat))
            assertTrue(marker.delete())
            review.recordAgain(clip) { started = true }

            assertTrue(started)
            assertNull(review.clip)
            assertNull(fixture.owner.draft(chat))
            assertEquals(VoiceDraftRecovery.None, VoiceDraftStore(folder.root).recover(chat))
            fixture.release()
        }

    /** An accepted take cannot return after restart when the ordinary consumption marker is blocked. */
    @Test
    fun acceptedSendRetiresTheTakeWhenTheDiscardMarkerIsBlocked() =
        runTest {
            val fixture = Fixture(this)
            val store = VoiceDraftStore(folder.root)
            val recording =
                store.recordingDirectory(chat).resolve("voice-accepted.m4a").apply {
                    writeBytes(minimalCleanM4aBytes())
                }
            val draft = checkNotNull(store.commit(chat, recording, 2_000L, stopReason = null))
            val marker = store.directory(chat).resolve("take.consumed")
            assertTrue(marker.mkdir())
            fixture.owner.bind(chat) { true }
            runCurrent()
            assertEquals(draft, fixture.owner.draft(chat))

            assertTrue(fixture.owner.consumeForQueue(chat, draft.file))
            runCurrent()

            assertNull(fixture.owner.draft(chat))
            assertEquals(VoiceDraftRecovery.None, VoiceDraftStore(folder.root).recover(chat))
            assertFalse(draft.file.exists())
            fixture.release()
        }

    /** A read-only draft refuses queue admission and remains reviewable by a fresh process. */
    @Test
    fun blockedQueueAdmissionKeepsTheTakeAfterRestart() =
        runTest {
            val fixture = Fixture(this)
            val store = VoiceDraftStore(folder.root)
            val directory = store.recordingDirectory(chat)
            val recording =
                directory.resolve("voice-accepted.m4a").apply { writeBytes(minimalCleanM4aBytes()) }
            val draft = checkNotNull(store.commit(chat, recording, 2_000L, stopReason = null))
            fixture.owner.bind(chat) { true }
            runCurrent()
            assertTrue(directory.setWritable(false))
            try {
                assertFalse(fixture.owner.consumeForQueue(chat, draft.file))
                assertEquals(draft, fixture.owner.draft(chat))
                assertTrue(draft.file.isFile)
            } finally {
                assertTrue(directory.setWritable(true))
            }

            val restarted = Fixture(this)
            restarted.owner.bind(chat) { true }
            runCurrent()

            assertEquals(draft, restarted.owner.draft(chat))
            assertTrue(restarted.owner.consumeForQueue(chat, draft.file))
            runCurrent()
            assertEquals(VoiceDraftRecovery.None, VoiceDraftStore(folder.root).recover(chat))
            assertFalse(draft.file.exists())
            restarted.release()
            fixture.release()
        }

    /** Removing a chat revokes the old recorder, and account teardown purges its remaining drafts. */
    @Test
    fun signOutAndLeavingTheChatEndTheTakeAndPurgeItsDrafts() =
        runTest {
            val fixture = Fixture(this)
            val recorder = fixture.owner.bind(chat) { true }
            runCurrent()
            recorder.start()
            runCurrent()
            recorder.lock()
            fixture.owner.onTargetRemoved(chat.accountRef, chat.groupIdHex)
            runCurrent()
            assertFalse(recorder.isRecording)
            assertFalse(recorder.start())
            assertFalse(VoiceDraftStore(folder.root).directory(chat).exists())
            assertEquals(VoiceNoteActivity.None, fixture.owner.activity(chat))

            val other = fixture.owner.bind(otherChat) { true }
            runCurrent()
            other.start()
            runCurrent()
            other.stop()
            advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
            runCurrent()
            val draft = checkNotNull(fixture.owner.draft(otherChat))
            fixture.owner.stopAccountCapture(otherChat.accountRef)
            fixture.owner.purgeAccountDrafts(otherChat.accountRef)
            assertNull(fixture.owner.draft(otherChat))
            assertFalse(draft.file.exists())
            fixture.release()
        }

    /** A consumed restored draft and a purged account leave no per-chat bookkeeping; other accounts keep theirs. */
    @Test
    fun endedSessionsLeaveNoBookkeepingBehind() =
        runTest {
            val foreign = VoiceNoteKey("other-account", "cc".repeat(32))
            val draft = leaveDraft(chat)
            val fixture = Fixture(this)
            fixture.owner.bind(chat) { true }
            fixture.owner.bind(foreign) { true }
            runCurrent()
            assertEquals(draft, fixture.owner.draft(chat))
            fixture.owner.activity(chat)
            fixture.owner.activity(foreign)
            val live = fixture.owner.retainedEntries()
            assertTrue("expected live bookkeeping", live > 0)

            fixture.owner.consume(chat, draft.file)
            fixture.owner.stopAccountCapture(chat.accountRef)
            fixture.owner.purgeAccountDrafts(chat.accountRef)
            runCurrent()

            val remaining = fixture.owner.retainedEntries()
            assertTrue("purged account kept entries: $remaining of $live", remaining < live)
            fixture.owner.stopAccountCapture(foreign.accountRef)
            fixture.owner.purgeAccountDrafts(foreign.accountRef)
            runCurrent()
            assertEquals(0, fixture.owner.retainedEntries())
            fixture.release()
        }

    /** A take still finalizing during a quick restart belongs to the removed chat as well. */
    @Test
    fun removingTheChatCancelsTheOldTailDuringRestart() =
        runTest {
            val fixture = Fixture(this)
            val recorder = fixture.owner.bind(chat) { true }
            runCurrent()
            assertTrue(recorder.start())
            runCurrent()
            recorder.stop()
            assertTrue(recorder.start())

            assertTrue(fixture.owner.onTargetRemoved(chat.accountRef, chat.groupIdHex))
            advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
            runCurrent()

            assertFalse(recorder.isRecording)
            assertNull(fixture.owner.draft(chat))
            assertFalse(VoiceDraftStore(folder.root).directory(chat).exists())
            fixture.release()
        }

    /** A start on the same bound recorder invalidates a membership read started while it was idle. */
    @Test
    fun startingOnTheSameRecorderRevokesAnEarlierEvictionRead() =
        runTest {
            val fixture = Fixture(this)
            val recorder = fixture.owner.bind(chat) { true }
            runCurrent()
            val captureIsCurrent = fixture.owner.captureTargetIsCurrent(chat)

            assertTrue(captureIsCurrent())
            assertTrue(recorder.start())
            assertFalse(captureIsCurrent())
            fixture.release()
        }

    /**
     * A chat row reads the published draft index and never walks the store itself; until the walk publishes, eviction
     * treats a draft as unknown rather than absent.
     */
    @Test
    fun chatRowsNeverWalkTheDraftStoreBeforeTheIndexLoads() =
        runTest {
            leaveDraft(chat)
            var walks = 0
            // Every walk of the draft store lists its root, so counting root listings counts walks.
            val root =
                object : File(folder.root.path) {
                    override fun listFiles(): Array<File>? = super.listFiles().also { walks++ }
                }
            val restarted = Fixture(this, store = VoiceDraftStore(root))

            assertEquals(VoiceNoteActivity.None, restarted.owner.activity(chat))
            assertEquals("a row read must not walk the store", 0, walks)
            assertTrue("an unloaded index is unknown to eviction", restarted.owner.hasCaptureOrDraft(otherChat))
            runCurrent()
            assertEquals("the index loads with one walk", 1, walks)
            assertEquals(VoiceNoteActivity.Draft, restarted.owner.activity(chat))
            assertEquals(VoiceNoteActivity.None, restarted.owner.activity(otherChat))
            assertEquals("row reads after the load use the published index", 1, walks)
            assertFalse("a loaded index answers absence", restarted.owner.hasCaptureOrDraft(otherChat))
            restarted.release()
        }

    /** A walk that finished before a purge never publishes, so the purged chat stays unknown, not "has a draft". */
    @Test
    fun anIndexWalkOvertakenByAPurgeNeverPublishes() =
        runTest {
            leaveDraft(chat)
            val walks = HeldDispatcher()
            val restarted = Fixture(this, io = walks)
            runCurrent()
            walks.runHeld()

            val purge =
                async(start = CoroutineStart.UNDISPATCHED) { restarted.owner.purgeAccountDrafts(chat.accountRef) }
            runCurrent()
            // Only the purge's delete is held now; the walk queued afterwards to reload stays held below.
            walks.runHeld()
            runCurrent()
            assertTrue(purge.await())
            val afterOvertakenWalk = restarted.owner.activity(chat)
            val unknownBeforeReload = restarted.owner.hasCaptureOrDraft(chat)
            // Finish the reload before asserting, so a failure cannot leave its walk held forever.
            walks.runHeld()
            runCurrent()
            assertEquals("the overtaken walk must not publish", VoiceNoteActivity.None, afterOvertakenWalk)
            assertTrue("the reload has not published yet", unknownBeforeReload)
            assertFalse(restarted.owner.hasCaptureOrDraft(chat))
            restarted.release()
        }

    /**
     * The eviction fence is main-thread state, so the index walk on a real background thread never consults it: the
     * fence filters the walked chats on the main thread once the walk returns.
     */
    @Test
    fun theIndexWalkConsultsTheEvictionFenceOnlyOnTheMainThread() =
        runTest {
            leaveDraft(chat)
            val fenceThreads = Collections.synchronizedList(mutableListOf<Thread>())
            val fenced =
                VoiceDraftStore(folder.root) {
                    fenceThreads += Thread.currentThread()
                    false
                }
            val walker = Executors.newSingleThreadExecutor()
            try {
                val restarted = Fixture(this, store = fenced, io = walker.asCoroutineDispatcher())
                runCurrent()
                // The walk was queued first, so this returns once it has finished and handed its result back.
                walker.submit {}.get(5, TimeUnit.SECONDS)
                runCurrent()
                assertEquals(VoiceNoteActivity.Draft, restarted.owner.activity(chat))
                assertTrue("the fence filtered the walked chats", fenceThreads.isNotEmpty())
                assertEquals(listOf(Looper.getMainLooper().thread), fenceThreads.distinct())
                restarted.release()
            } finally {
                walker.shutdownNow()
            }
        }

    /**
     * A restored confirmed eviction can isolate its chat's directory, and clear its fence, while a startup walk that
     * already listed that directory is in flight. The walk must not publish the stale chat as an unsent draft.
     */
    @Test
    fun aWalkOverlappingARestoredIsolationNeverPublishesTheIsolatedDraft() =
        runTest {
            leaveDraft(chat)
            val journal = VoiceDraftEvictionJournal(journalFolder.root)
            assertTrue(journal.stage(chat, confirmed = true))
            val restored =
                VoiceDraftEvictionCleanup(
                    journal,
                    folder.root,
                    this,
                    isEvicted = { null },
                    releaseEvictedTarget = {},
                    io = StandardTestDispatcher(testScheduler),
                )
            val walks = HeldDispatcher()
            val restarted = Fixture(this, store = restored.draftStore, io = walks)
            runCurrent()
            walks.runHeld()

            assertTrue("the restored backlog isolates the old directory", restored.isolate(chat))
            runCurrent()
            walks.runHeld()
            runCurrent()
            assertEquals(VoiceNoteActivity.None, restarted.owner.activity(chat))
            assertFalse("the loaded index has no draft for the chat", restarted.owner.hasCaptureOrDraft(chat))
            restarted.release()
        }

    /** The first bind leaves every draft-store read and write to the IO dispatcher; the draft publishes after it. */
    @Test
    fun theFirstBindRecoversTheDraftOnlyOnTheIoDispatcher() =
        runTest {
            val draft = leaveDraft(chat)
            val unfinished = draft.file.resolveSibling("voice-cut-off.m4a").apply { writeText("audio") }
            val io = HeldDispatcher()
            val restarted = Fixture(this, io = io)
            loadIndex(io)

            restarted.owner.bind(chat) { true }
            runCurrent()
            val keptDuringBind = unfinished.isFile
            val publishedDuringBind = restarted.owner.draft(chat)
            io.runHeld()
            runCurrent()

            assertTrue("bind deleted the unfinished take on the main thread", keptDuringBind)
            assertNull("bind read the draft on the main thread", publishedDuringBind)
            assertFalse(unfinished.exists())
            assertEquals(draft, restarted.owner.draft(chat))
            restarted.release()
        }

    /** Recovery deletes unfinished recorder files, so the chat records only after that disk work has ended. */
    @Test
    fun recordingWaitsUntilTheChatsRecoveryHasFinished() =
        runTest {
            val io = HeldDispatcher()
            val fixture = Fixture(this, io = io)
            try {
                val recorder = fixture.owner.bind(chat) { true }
                runCurrent()
                val startedDuringRecovery = recorder.start()
                // The purge finishes before the rejoin, so only the stale recovery can hold the rejoined chat back.
                assertTrue(fixture.owner.onTargetRemoved(chat.accountRef, chat.groupIdHex) { it() })
                val rejoined = fixture.owner.bind(chat) { true }
                // The removed chat's recovery is stale, yet its disk work can still reach the rejoined directory.
                val rejoinedDuringRecovery = rejoined.start()
                drain(io)

                assertFalse("recording started while recovery was pending", startedDuringRecovery)
                assertFalse("the rejoined chat recorded beside a running recovery", rejoinedDuringRecovery)
                assertTrue(rejoined.start())
                runCurrent()
                assertTrue(rejoined.isRecording)
            } finally {
                // A running recorder or a held index reload would keep the test from finishing.
                fixture.release()
                loadIndex(io)
            }
        }

    /** A recovery that read the draft before a removal or purge committed never publishes that draft. */
    @Test
    fun aRecoveryOvertakenByRemovalOrPurgeNeverPublishes() =
        runTest {
            val overtakes =
                mapOf<String, suspend (VoiceNoteSessionOwner) -> Unit>(
                    "removal" to { owner -> owner.onTargetRemoved(chat.accountRef, chat.groupIdHex) },
                    "purge" to { owner -> owner.purgeAccountDrafts(chat.accountRef) },
                )
            overtakes.forEach { (name, overtake) ->
                leaveDraft(chat)
                val io = HeldDispatcher()
                val restarted = Fixture(this, io = io)
                restarted.owner.bind(chat) { true }
                runCurrent()
                // The recovery has read the draft and now waits for the main thread to publish it.
                io.runHeld()
                val overtaking = async(start = CoroutineStart.UNDISPATCHED) { overtake(restarted.owner) }
                runCurrent()
                val published = restarted.owner.draft(chat)
                drain(io)
                overtaking.await()
                assertNull("a recovery overtaken by $name published its draft", published)
                restarted.release()
            }
        }

    /** Publishing a recovered draft is not a new capture: an eviction guard taken before or after it stays current. */
    @Test
    fun publishingTheRecoveredDraftKeepsEvictionGuardsCurrent() =
        runTest {
            val draft = leaveDraft(chat)
            val io = HeldDispatcher()
            val restarted = Fixture(this, io = io)
            val recorder = restarted.owner.bind(chat) { true }
            runCurrent()
            val takenDuringRecovery = restarted.owner.captureTargetIsCurrent(chat)
            loadIndex(io)
            val takenAfterPublish = restarted.owner.captureTargetIsCurrent(chat)

            assertEquals(draft, restarted.owner.draft(chat))
            assertTrue("publishing the restored draft invalidated a guard", takenDuringRecovery())
            assertTrue(takenAfterPublish())
            assertTrue(restarted.owner.consume(chat, draft.file))
            assertTrue(recorder.start())
            assertFalse("a new recording must invalidate the guard", takenDuringRecovery())
            assertFalse(takenAfterPublish())
            restarted.release()
            drain(io)
        }

    /**
     * A restored take can publish after the microphone renders but before review adopts it. A press in that window must
     * not record over the take; Record again records once it has discarded the take.
     */
    @Test
    fun aRestoredTakeWaitingForReviewCannotBeRecordedOver() =
        runTest {
            val draft = leaveDraft(chat)
            val io = HeldDispatcher()
            val restarted = Fixture(this, io = io)
            try {
                val recorder = restarted.owner.bind(chat) { true }
                runCurrent()
                loadIndex(io)
                val startedOverRestoredTake = recorder.start()
                runCurrent()

                assertFalse("recording started over the restored take", startedOverRestoredTake)
                assertTrue(draft.file.isFile)
                assertTrue(restarted.owner.consume(chat, draft.file))
                assertTrue("Record again starts after the take is discarded", recorder.start())
            } finally {
                restarted.release()
                drain(io)
            }
        }

    /**
     * Recovery publishes a pending index by renaming it, and a delete that listed the directory first would miss the
     * new name. An account purge requested meanwhile waits for that rename, then removes everything.
     */
    @Test
    fun anAccountPurgeWaitsForTheRecoveryRenamingItsIndex() =
        runTest {
            val draft = leaveDraft(chat)
            val directory = checkNotNull(draft.file.parentFile)
            assertTrue(directory.resolve("take.json").renameTo(directory.resolve("take.pending.json")))
            val accountDirectory = checkNotNull(directory.parentFile)
            val io = HeldDispatcher()
            val restarted = Fixture(this, io = io)
            restarted.owner.bind(chat) { true }
            runCurrent()

            val purge = async { restarted.owner.purgeAccountDrafts(chat.accountRef) }
            runCurrent()
            val keptForRecovery = accountDirectory.isDirectory && !purge.isCompleted
            io.runHeld()
            val renamedDuringPurge = directory.resolve("take.json").isFile
            drain(io)

            assertTrue("the purge deleted files while recovery was renaming them", keptForRecovery)
            assertTrue("recovery published the pending index", renamedDuringPurge)
            assertTrue(purge.await())
            assertFalse(accountDirectory.exists())
            assertNull(restarted.owner.draft(chat))
            restarted.release()
        }

    /** While an account purge waits on one chat's recovery, another chat of that account cannot start recording. */
    @Test
    fun aChatCannotRecordWhileItsAccountPurgeWaitsForARecovery() =
        runTest {
            val io = HeldDispatcher()
            val fixture = Fixture(this, io = io)
            try {
                fixture.owner.bind(chat) { true }
                runCurrent()
                val purge = async { fixture.owner.purgeAccountDrafts(chat.accountRef) }
                runCurrent()
                val recorder = fixture.owner.bind(otherChat) { true }
                val startedDuringPurge = recorder.start()
                runCurrent()
                drain(io)

                assertFalse("a take started in an account whose drafts were being purged", startedDuringPurge)
                assertTrue(purge.await())
                assertFalse(recorder.isRecording)
            } finally {
                fixture.release()
                loadIndex(io)
            }
        }

    /**
     * Chat removal and sign-out clear the take from every surface before they suspend, and delete its files only once
     * the IO dispatcher runs; neither chat can record again until its delete has finished.
     */
    @Test
    fun purgesClearTheTakeAtOnceAndDeleteOnlyOnTheIoDispatcher() =
        runTest {
            val removed = leaveDraft(chat)
            val io = HeldDispatcher()
            val fixture = Fixture(this, io = io)
            try {
                loadIndex(io)
                assertTrue(fixture.owner.hasCaptureOrDraft(chat))
                val recorder = fixture.owner.bind(chat) { true }
                drain(io)

                val removal =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.owner.onTargetRemoved(chat.accountRef, chat.groupIdHex)
                    }
                assertNull(fixture.owner.draft(chat))
                assertFalse(fixture.owner.hasCaptureOrDraft(chat))
                assertTrue("the chat's files were deleted on the caller", removed.file.isFile)
                assertFalse("recorded into a directory being deleted", fixture.owner.bind(chat) { true }.start())
                drain(io)
                assertTrue(removal.await())
                assertFalse(removed.file.exists())
                assertFalse(recorder.isRecording)

                val other = fixture.owner.bind(otherChat) { true }
                drain(io)
                other.start()
                runCurrent()
                other.stop()
                advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
                drain(io)
                val signedOut = checkNotNull(fixture.owner.draft(otherChat))
                fixture.owner.stopAccountCapture(otherChat.accountRef)
                val purge =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.owner.purgeAccountDrafts(otherChat.accountRef)
                    }
                assertNull(fixture.owner.draft(otherChat))
                assertFalse(fixture.owner.hasCaptureOrDraft(otherChat))
                assertTrue("the account's files were deleted on the caller", signedOut.file.isFile)
                drain(io)
                assertTrue(purge.await())
                assertFalse(signedOut.file.exists())
            } finally {
                fixture.release()
                drain(io)
            }
        }

    /** A purge cancelled while its files are being deleted still walks the store again once it ends. */
    @Test
    fun aCancelledPurgeStillReloadsTheDraftIndex() =
        runTest {
            leaveDraft(chat)
            val io = HeldDispatcher()
            val fixture = Fixture(this, io = io)
            try {
                loadIndex(io)
                assertFalse(fixture.owner.hasCaptureOrDraft(otherChat))

                val removal =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        fixture.owner.onTargetRemoved(chat.accountRef, chat.groupIdHex)
                    }
                assertTrue("the index is unknown while the purge runs", fixture.owner.hasCaptureOrDraft(otherChat))
                removal.cancel()
                drain(io)

                assertTrue(removal.isCancelled)
                assertFalse("the index loaded again", fixture.owner.hasCaptureOrDraft(otherChat))
            } finally {
                fixture.release()
                drain(io)
            }
        }

    /** A take cut off more than a day ago is still reported lost: nothing else deletes it before recovery lists it. */
    @Test
    fun anOldCutOffTakeIsReportedLostWhenTheChatFirstBinds() =
        runTest {
            val store = VoiceDraftStore(folder.root)
            val unfinished = store.recordingDirectory(chat).resolve("voice-cut-off.m4a").apply { writeText("audio") }
            assertTrue(unfinished.setLastModified(1L))
            val io = HeldDispatcher()
            val restarted = Fixture(this, io = io)
            restarted.owner.bind(chat) { true }
            runCurrent()
            loadIndex(io)

            assertTrue("the cut-off take was deleted before recovery found it", restarted.owner.hasLostTake(chat))
            assertFalse(unfinished.exists())
            restarted.release()
        }

    /** Discard removes only the draft the owner has published, never a file it has not shown in review. */
    @Test
    fun discardRemovesOnlyThePublishedDraft() =
        runTest {
            val draft = leaveDraft(chat)
            val io = HeldDispatcher()
            val restarted = Fixture(this, io = io)
            restarted.owner.bind(chat) { true }
            runCurrent()
            val discardedUnpublished = restarted.owner.consume(chat, draft.file)
            loadIndex(io)

            assertFalse("Discard removed a take the owner had not published", discardedUnpublished)
            assertTrue(draft.file.isFile)
            assertEquals(draft, restarted.owner.draft(chat))
            assertTrue(restarted.owner.consume(chat, draft.file))
            drain(io)
            assertFalse(draft.file.exists())
            restarted.release()
        }

    /** While a chat's recovery runs, eviction cannot treat its draft as absent, even with the index loaded. */
    @Test
    fun evictionTreatsARecoveringChatsDraftAsUnknown() =
        runTest {
            val io = HeldDispatcher()
            val fixture = Fixture(this, io = io)
            loadIndex(io)
            val absentBeforeBind = !fixture.owner.hasCaptureOrDraft(chat)

            fixture.owner.bind(chat) { true }
            runCurrent()
            val unknownDuringRecovery = fixture.owner.hasCaptureOrDraft(chat)
            io.runHeld()
            runCurrent()

            assertTrue("the loaded index has no draft for the chat", absentBeforeBind)
            assertTrue("a pending recovery may still restore a draft", unknownDuringRecovery)
            assertFalse("the finished recovery found nothing", fixture.owner.hasCaptureOrDraft(chat))
            fixture.release()
        }

    /** Runs held disk work, and whatever it queues next, until nothing is held. */
    private fun TestScope.drain(io: HeldDispatcher) {
        do {
            runCurrent()
            io.runHeld()
            runCurrent()
        } while (io.hasHeld)
    }

    /** Publishes the startup draft index from [io] before the test binds a chat. */
    private fun TestScope.loadIndex(io: HeldDispatcher) {
        runCurrent()
        io.runHeld()
        runCurrent()
    }

    /** Records and stops a take in [key], leaving its finished draft on disk for a later process. */
    private fun TestScope.leaveDraft(key: VoiceNoteKey): VoiceDraft {
        val fixture = Fixture(this)
        val recorder = fixture.owner.bind(key) { true }
        runCurrent()
        recorder.start()
        runCurrent()
        recorder.stop()
        advanceTimeBy(VoiceRecordingController.RECORDING_TAIL_MS)
        runCurrent()
        fixture.owner.unbind(key, recorder)
        val draft = checkNotNull(fixture.owner.draft(key))
        fixture.release()
        return draft
    }

    private inner class Fixture(
        scope: TestScope,
        root: File = folder.root,
        store: VoiceDraftStore = VoiceDraftStore(root),
        io: CoroutineDispatcher = StandardTestDispatcher(scope.testScheduler, name = "draft-index"),
    ) {
        val coordinator = MicrophoneCaptureCoordinator()
        val errors = mutableListOf<Throwable>()
        var elsewhere = 0
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        private val controllers = mutableListOf<VoiceRecordingController>()
        val owner =
            VoiceNoteSessionOwner(
                store = store,
                newController = { _, hooks ->
                    VoiceRecordingController(
                        context = ApplicationProvider.getApplicationContext<Context>(),
                        outputDirectory = hooks.outputDirectory,
                        scope = scope,
                        onPermissionRequest = hooks.onPermissionRequest,
                        onRecordingComplete = hooks.onRecordingComplete,
                        onError = hooks.onError,
                        microphoneCaptures = coordinator,
                        recorderFactory = { _, file, _ -> FakeSession(file) },
                        mainDispatcher = dispatcher,
                        recorderDispatcher = StandardTestDispatcher(scope.testScheduler, name = "voice-io"),
                        elapsedRealtime = { scope.testScheduler.currentTime },
                        onAutomaticStop = hooks.onAutomaticStop,
                    ).also(controllers::add)
                },
                presentError = errors::add,
                presentElsewhere = { elsewhere++ },
                scope = scope,
                io = io,
            )

        fun release() = controllers.forEach { it.release() }
    }

    /** Holds dispatched index walks until the test runs them, so a purge can overtake a finished walk. */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()

        /** Queues the walk instead of running it. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            held += block
        }

        val hasHeld: Boolean
            get() = held.isNotEmpty()

        /** Runs every walk queued so far on the calling thread. */
        fun runHeld() {
            while (held.isNotEmpty()) held.removeFirst().run()
        }
    }

    private class FakeSession(
        private val file: File,
    ) : VoiceRecordingSession {
        private var stopped = false

        override fun start() = file.writeBytes(minimalCleanM4aBytes())

        override fun stop(): VoiceRecordingResult {
            stopped = true
            return VoiceRecordingResult(file, 2_000L)
        }

        override fun cancel() {
            if (!stopped) file.delete()
        }
    }
}
