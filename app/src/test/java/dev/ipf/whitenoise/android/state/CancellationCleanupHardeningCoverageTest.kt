package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import android.media.AudioAttributes
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import androidx.work.Operation
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListAnchorOutcomeFfi
import dev.ipf.marmotkit.ChatListPageDirectionFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSnapshotFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.BackgroundWorkSchedulingGate
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.media.sandbox.AvStreamFrame
import dev.ipf.whitenoise.android.media.sandbox.AvStreamInfo
import dev.ipf.whitenoise.android.media.sandbox.AvStreamProtocol
import dev.ipf.whitenoise.android.media.sandbox.RawAvPlaybackIntent
import dev.ipf.whitenoise.android.media.sandbox.RawAvPlaybackObservation
import dev.ipf.whitenoise.android.media.sandbox.RawAvRenderOwner
import dev.ipf.whitenoise.android.media.sandbox.RawAvRenderSession
import dev.ipf.whitenoise.android.media.sandbox.RawAvStream
import dev.ipf.whitenoise.android.media.sandbox.RawPcmSink
import dev.ipf.whitenoise.android.media.sandbox.RawVideoBitmaps
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end invariant gate for cancellation and cleanup hardening across raw AV playback,
 * chat-upgrade probes, optimistic/pending message edits, chat-list windows, and periodic work scheduling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class CancellationCleanupHardeningCoverageTest : ConversationSendRetryIntegrationFixture() {
    private val upgradeOwners = InviteAcceptanceOwnerFixtures()

    /** Releases any tracked chat-list/conversation owners after each test. */
    @After
    fun releaseUpgradeOwners() = upgradeOwners.release()

    /** Cancelling RawAvRenderSession.run after stream open closes stream/PCM, recycles bitmaps, and never fails. */
    @Test
    fun rawAvRenderSessionRunCancellationAfterStreamOpenCleansUpAndNeverReportsFailure() =
        runBlocking {
            val sink = RecordingPcmSink()
            val owner = RecordingRenderOwner()
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val playbackSuspended = CompletableDeferred<Unit>()
            var readVideo = false
            var readAudio = false
            val stream =
                RecordingRawAvStream(
                    info = AvStreamInfo(2, 2, FUTURE_PTS_US * 2, 0, SAMPLE_RATE, 1),
                    onRead = { track ->
                        when (track) {
                            AvStreamProtocol.VIDEO_TRACK -> {
                                if (!readVideo) {
                                    readVideo = true
                                    AvStreamFrame.Video(bitmap, FUTURE_PTS_US)
                                } else {
                                    AvStreamFrame.VideoEnd
                                }
                            }
                            else -> {
                                if (!readAudio) {
                                    readAudio = true
                                    AvStreamFrame.Audio(ByteArray(PCM_FRAME_BYTES), SAMPLE_RATE, 1, 0L)
                                } else {
                                    playbackSuspended.complete(Unit)
                                    AvStreamFrame.AudioEnd
                                }
                            }
                        }
                    },
                )
            val renderer = rawAvSession(owner, sink, wantVideo = true, wantAudio = true, streamOpener = { stream })

            val job = launch { renderer.run(ACTIVATION) }
            withTimeout(TIMEOUT_MS) { playbackSuspended.await() }
            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            assertTrue("cancellation must not report owner.failed", owner.failures.isEmpty())
            assertEquals("cancelled stream must be closed once", 1, stream.closeCount.get())
            assertEquals("cancelled stream must not be parked", 0, stream.parkCount.get())
            assertTrue("finally must close the active PCM sink", sink.closed)
            assertTrue("held video bitmap must be recycled", bitmap.isRecycled)
            assertEquals(-1L, renderer.activeRun)
            assertEquals(-1L, renderer.appliedSeek)
        }

    /** Non-cancellation playback failures inside RawAvRenderSession.run still report owner.failed and close stream. */
    @Test
    fun rawAvRenderSessionRunRealFailureReportsToOwnerAndClosesStream() =
        runBlocking {
            val sink = RecordingPcmSink()
            val owner = RecordingRenderOwner()
            val stream =
                RecordingRawAvStream(
                    info = AvStreamInfo(0, 0, FUTURE_PTS_US, 0, SAMPLE_RATE, 1),
                    onRead = { throw IOException("decoder failure") },
                )
            val renderer = rawAvSession(owner, sink, streamOpener = { stream })
            renderer.createPcm(AvStreamFrame.Audio(ByteArray(PCM_FRAME_BYTES), SAMPLE_RATE, 1, 0L), 0L, ACTIVATION)

            renderer.run(ACTIVATION)

            assertEquals(1, owner.failures.size)
            assertEquals(ACTIVATION, owner.failures.single().first)
            assertEquals(1, stream.closeCount.get())
            assertEquals(0, stream.parkCount.get())
            assertTrue(sink.closed)
            assertEquals(-1L, renderer.activeRun)
        }

    /** A cancelled preparation future after stop exits RawAvRenderSession.run cleanly without failing playback. */
    @Test
    fun rawAvRenderSessionStoppedFutureCancellationExitsCleanlyWithoutFailure() =
        runBlocking {
            val sink = RecordingPcmSink()
            lateinit var owner: RecordingRenderOwner
            owner =
                RecordingRenderOwner(
                    onAwaitPrepared = {
                        owner.playing = false
                        throw java.util.concurrent.CancellationException("stopped preparation")
                    },
                )
            val renderer = rawAvSession(owner, sink)
            renderer.createPcm(AvStreamFrame.Audio(ByteArray(PCM_FRAME_BYTES), SAMPLE_RATE, 1, 0L), 0L, ACTIVATION)

            renderer.run(ACTIVATION)

            assertTrue(owner.failures.isEmpty())
            assertTrue(sink.closed)
        }

    /** Cancelling a chat-upgrade probe preserves a queued coalesced retry and verifies the successor automatically. */
    @Test
    fun chatUpgradeProbeCancellationPreservesQueuedCoalescedRetry() {
        val app = InviteAcceptanceTestData.appState()
        val chats = upgradeOwners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
        val previousId = "aa11"
        val currentId = "bb22"
        val original = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = previousId)
        val successor = original.copy(groupIdHex = currentId)
        val retired =
            original.copy(
                reinitialized = true,
                successorGroupIdHex = currentId,
                successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
            )
        val firstEntered = CompletableDeferred<Unit>()
        val firstCancel = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        chats.upgrades.read = { _, _ ->
            if (reads.incrementAndGet() == 1) {
                firstEntered.complete(Unit)
                firstCancel.await()
                throw CancellationException("probe cancelled")
            } else {
                successor
            }
        }

        chats.foldGroup(retired)
        awaitChatListCondition { firstEntered.isCompleted }
        // Successor arrives while the first lookup is suspended, setting probe.retry = true.
        chats.foldGroup(successor)
        // Cancelling the first lookup must NOT drop the coalesced retry.
        firstCancel.complete(Unit)
        awaitChatListCondition { chats.upgrades.verified[previousId] == currentId }

        assertEquals(2, reads.get())
        assertEquals(currentId, chats.upgrades.verified[previousId])
    }

    /** Clearing upgrade probes during a cancelled read never resurrects the old probe or blocks a replacement. */
    @Test
    fun chatUpgradeProbeCancellationAfterClearDoesNotResurrectOrBlockReplacement() {
        val app = InviteAcceptanceTestData.appState()
        val chats = upgradeOwners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
        val previousId = "aa11"
        val currentId = "bb22"
        val original = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = previousId)
        val successor = original.copy(groupIdHex = currentId)
        val retired =
            original.copy(
                reinitialized = true,
                successorGroupIdHex = currentId,
                successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
            )
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val firstUnwound = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        chats.upgrades.read = { _, _ ->
            if (reads.incrementAndGet() == 1) {
                firstEntered.complete(Unit)
                try {
                    releaseFirst.await()
                    throw CancellationException("stale probe cancelled")
                } finally {
                    firstUnwound.complete(Unit)
                }
            } else {
                successor
            }
        }

        chats.foldGroup(retired)
        awaitChatListCondition { firstEntered.isCompleted }
        chats.upgrades.clear()
        releaseFirst.complete(Unit)
        awaitChatListCondition { firstUnwound.isCompleted }
        chats.foldGroup(successor)
        assertEquals(1, reads.get())
        assertNull(chats.upgrades.verified[previousId])

        // Re-registering the retired chat creates a fresh probe that succeeds normally.
        chats.foldGroup(retired.copy(name = "Replacement"))
        awaitChatListCondition { chats.upgrades.verified[previousId] == currentId }
        assertEquals(2, reads.get())
    }

    /** Equal-text concurrent wire edits own distinct attempt IDs so cancelling edit 1 never deletes edit 2. */
    @Test
    fun equalTextConcurrentWireEditsKeepIndependentOwnershipOnCancellation() =
        runMainFixtureTest { fixture ->
            val state = appState()
            val published = mutableListOf<Pair<String, String>>()
            val controller = wireEditController(state, fixture) { target, text -> published += target to text }
            val lockEntered = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(releaseLock)
            val lockHolder =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) {
                        lockEntered.complete(Unit)
                        releaseLock.await()
                    }
                }
            lockEntered.await()

            val firstEdit =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.editMessage(CONFIRMED_MESSAGE_ID, "identical edit")
                }
            val secondEdit =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.editMessage(CONFIRMED_MESSAGE_ID, "identical edit")
                }
            firstEdit.cancelAndJoin()

            assertEquals("identical edit", controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.text)
            assertEquals(MessageStatus.Pending, controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.status)

            releaseLock.complete(Unit)
            lockHolder.join()
            secondEdit.join()

            assertEquals(listOf(CONFIRMED_MESSAGE_ID to "identical edit"), published)
            assertEquals(MessageStatus.Sent, controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.status)
        }

    /** Cancelling a queued wire edit B restores live predecessor A and preserves its Sent or Failed outcome. */
    @Test
    fun cancelledWireEditRestoresLivePredecessorAndItsFinalOutcome() =
        runMainFixtureTest { fixture ->
            for (failFirst in listOf(false, true)) {
                val state = appState()
                val firstEntered = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                fixture.releaseOnCleanup(releaseFirst)
                val published = mutableListOf<String>()
                val controller =
                    wireEditController(state, fixture) { _, text ->
                        published += text
                        if (text == "first edit") {
                            firstEntered.complete(Unit)
                            releaseFirst.await()
                            if (failFirst) throw MarmotKitException.Runtime("edit failed")
                        }
                    }
                val editA =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.editMessage(CONFIRMED_MESSAGE_ID, "first edit")
                    }
                firstEntered.await()
                val editB =
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        controller.editMessage(CONFIRMED_MESSAGE_ID, "second edit")
                    }
                assertEquals("second edit", controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.text)

                editB.cancelAndJoin()
                assertEquals("first edit", controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.text)
                assertEquals(MessageStatus.Pending, controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.status)

                releaseFirst.complete(Unit)
                editA.join()
                val expectedStatus = if (failFirst) MessageStatus.Failed else MessageStatus.Sent
                assertEquals(listOf("first edit"), published)
                assertEquals("first edit", controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.text)
                assertEquals(expectedStatus, controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.status)
            }
        }

    /** Cancelling wire edit after dispatch keeps Pending; pre-publish cancellation with no predecessor rolls back. */
    @Test
    fun wireEditPostDispatchCancellationPreservesPendingAndPrePublishRollsBack() =
        runMainFixtureTest { fixture ->
            val state = appState()
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(hold)
            val controller =
                wireEditController(state, fixture) { _, text ->
                    if (text == "in-flight edit") {
                        entered.complete(Unit)
                        hold.await()
                    }
                }

            val lockEntered = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(releaseLock)
            val lockHolder =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) {
                        lockEntered.complete(Unit)
                        releaseLock.await()
                    }
                }
            lockEntered.await()

            val prePublish =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.editMessage(CONFIRMED_MESSAGE_ID, "rolled back edit")
                }
            prePublish.cancelAndJoin()
            assertNull(controller.optimisticEdits[CONFIRMED_MESSAGE_ID])
            assertEquals("hello", controller.displayedText(controller.timeline.single().record))

            releaseLock.complete(Unit)
            lockHolder.join()

            val dispatched =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.editMessage(CONFIRMED_MESSAGE_ID, "in-flight edit")
                }
            entered.await()
            dispatched.cancelAndJoin()
            assertEquals("in-flight edit", controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.text)
            assertEquals(MessageStatus.Pending, controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.status)
        }

    /** Cancelling a queued durable edit restores live predecessor A and preserves failed handoff across ID rename. */
    @Test
    fun durablePendingEditCancellationPreservesLivePredecessorAndHandoffFailedOverlay() =
        runMainFixtureTest { fixture ->
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(releaseFirst)
            val admitted = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditController { _, _, _, text, _ ->
                        admitted += text
                        if (text == "first revision") {
                            firstEntered.complete(Unit)
                            releaseFirst.await()
                            pendingLocalSend(listOf("edit-1"))
                        } else {
                            throw MarmotKitException.Runtime("rejected")
                        }
                    },
                )
            val originalToken = controller.sendAndBeginEdit()
            val first = async(start = CoroutineStart.UNDISPATCHED) { controller.send("first revision") }
            firstEntered.await()

            val second =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.admitPendingEdit(originalToken, originalToken, "cancelled queued revision")
                }
            assertEquals("cancelled queued revision", controller.optimisticEdits[originalToken]?.text)

            second.cancelAndJoin()
            assertEquals("first revision", controller.optimisticEdits[originalToken]?.text)
            assertEquals(MessageStatus.Pending, controller.optimisticEdits[originalToken]?.status)

            releaseFirst.complete(Unit)
            first.await()
            runCurrent()
            assertEquals("edit-1", controller.optimisticEdits[originalToken]?.nativeEditMessageId)
            assertEquals(listOf("first revision"), admitted)
        }

    /** Cancelling a retried durable edit after ID handoff restores the Failed overlay under the confirmed ID. */
    @Test
    fun durableRetryCancellationAfterConfirmedIdHandoffRestoresFailedOverlay() =
        runMainFixtureTest { fixture ->
            val holdMutex = CompletableDeferred<Unit>()
            val mutexEntered = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(holdMutex)
            val controller =
                fixture.track(
                    nativeEditController { _, _, _, text, _ ->
                        if (text == "blocker") {
                            mutexEntered.complete(Unit)
                            holdMutex.await()
                        }
                        throw MarmotKitException.Runtime("failed")
                    },
                )
            val originalToken = controller.sendAndBeginEdit()
            controller.send("failed revision")
            assertEquals(MessageStatus.Failed, controller.optimisticEdits[originalToken]?.status)

            val blocker =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.admitPendingEdit("other-msg", "other-token", "blocker")
                }
            mutexEntered.await()

            val retry =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    controller.retryFailedEdit(originalToken, requireNotNull(controller.optimisticEdits[originalToken]))
                }
            controller.handoffPendingMessageEdit(originalToken, CONFIRMED_MESSAGE_ID, ready = true)
            retry.cancelAndJoin()

            assertNull(controller.optimisticEdits[originalToken])
            assertEquals("failed revision", controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.text)
            assertEquals(MessageStatus.Failed, controller.optimisticEdits[CONFIRMED_MESSAGE_ID]?.status)

            holdMutex.complete(Unit)
            blocker.join()
        }

    /** Cancelling ChatListWindowSet.open or openComplete closes every handle exactly once on ioDispatcher. */
    @Test
    fun chatListWindowOpenCancellationClosesHandlesOnceOnIoDispatcherNeverCallerThread() =
        runBlocking {
            val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, CALLER_THREAD) }
            val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
            val callerThread = resolveExecutorThread(callerExecutor)
            val ioThread = resolveExecutorThread(ioExecutor)
            val callerDispatcher = callerExecutor.asCoroutineDispatcher()
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                val firstHandle = ThreadRecordingWindowHandle(ChatListViewFfi.CHATS)
                val secondOpened = CompletableDeferred<Unit>()
                val openJob =
                    launch(callerDispatcher) {
                        ChatListWindowSet.open("acct", ioDispatcher = ioDispatcher) { _, view ->
                            if (view == ChatListViewFfi.CHATS) {
                                firstHandle
                            } else {
                                secondOpened.complete(Unit)
                                CompletableDeferred<ChatListWindowHandle>().await()
                            }
                        }
                    }
                withTimeout(TIMEOUT_MS) { secondOpened.await() }
                openJob.cancelAndJoin()
                assertTrue(openJob.isCancelled)
                assertClosedOnceOnIo(firstHandle, ioThread, callerThread)

                val completeHandle =
                    ThreadRecordingWindowHandle(
                        ChatListViewFfi.CHATS,
                        onSnapshot = { throw CancellationException("snapshot cancelled") },
                    )
                val outcome =
                    withContext(callerDispatcher) {
                        runCatching {
                            ChatListWindowSet.openComplete("acct", { completeHandle }, ioDispatcher)
                        }.exceptionOrNull()
                    }
                assertTrue(outcome is CancellationException)
                assertClosedOnceOnIo(completeHandle, ioThread, callerThread)
            } finally {
                callerExecutor.shutdownNow()
                ioExecutor.shutdownNow()
            }
        }

    /** Refusal fallback cleanup and live close run handle.close() exactly once on ioDispatcher, never caller. */
    @Test
    fun chatListWindowFallbackAndLiveCloseRunHandleCloseOnceOnIoDispatcherNeverCallerThread() =
        runBlocking {
            val callerExecutor = Executors.newSingleThreadExecutor { Thread(it, CALLER_THREAD) }
            val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, IO_THREAD) }
            val callerThread = resolveExecutorThread(callerExecutor)
            val ioThread = resolveExecutorThread(ioExecutor)
            val callerDispatcher = callerExecutor.asCoroutineDispatcher()
            val ioDispatcher = ioExecutor.asCoroutineDispatcher()
            try {
                val refusedHandle = ThreadRecordingWindowHandle(ChatListViewFfi.CHATS)
                val fallbackHandle = ThreadRecordingWindowHandle(ChatListViewFfi.CHATS)
                val fallbackSet =
                    withContext(callerDispatcher) {
                        ChatListWindowSet.open(
                            account = "acct",
                            openFallback = { fallbackHandle },
                            ioDispatcher = ioDispatcher,
                        ) { _, view ->
                            if (view == ChatListViewFfi.CHATS) {
                                refusedHandle
                            } else {
                                throw MarmotKitException.ChatPresentationNotReady()
                            }
                        }
                    }
                assertClosedOnceOnIo(refusedHandle, ioThread, callerThread)

                withContext(callerDispatcher) { fallbackSet.close() }
                withTimeout(TIMEOUT_MS) { fallbackSet.awaitReleased() }
                assertClosedOnceOnIo(fallbackHandle, ioThread, callerThread)
            } finally {
                callerExecutor.shutdownNow()
                ioExecutor.shutdownNow()
            }
        }

    /** Suspended IO cleanup from a cancelled folder-window open cannot clear a replacement binding's folderWindows. */
    @Test
    fun cancelledFolderWindowCleanupCannotRetireReplacementFolderWindows() {
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val mainThread = Looper.getMainLooper().thread
        val blockedHandle =
            ThreadRecordingWindowHandle(
                ChatListViewFfi.CHATS,
                suspendNext = true,
                onClose = {
                    closeStarted.countDown()
                    check(releaseClose.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                },
            )
        val secondEntered = CompletableDeferred<Unit>()
        val openCalls = AtomicInteger()
        val app = InviteAcceptanceTestData.appState()
        app.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, view -> ThreadRecordingWindowHandle(view, suspendNext = true) },
                openChats = { _, _ -> EmptyChatsSubscriptionHandle() },
                openChatListQueryWindow = { _, query ->
                    when (openCalls.incrementAndGet()) {
                        1 -> blockedHandle
                        2 -> {
                            secondEntered.complete(Unit)
                            CompletableDeferred<ChatListWindowHandle>().await()
                        }
                        else -> ThreadRecordingWindowHandle(query.view, suspendNext = true)
                    }
                },
            )
        val chats = upgradeOwners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
        chats.folderSource.folder.value = pinnedFolderQuery()
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val firstBind = bindScope.launch { chats.bind(ACCOUNT) }
            awaitChatListCondition { secondEntered.isCompleted }
            firstBind.cancel()
            assertTrue(closeStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            // Replacement binding installs its own folder windows while firstBind is blocked closing on IO.
            val secondBind = bindScope.launch { chats.bind(ACCOUNT) }
            awaitChatListCondition { chats.hasFolderWindows() }
            val replacement = requireNotNull(chats.folderWindows)

            releaseClose.countDown()
            awaitChatListCondition { firstBind.isCompleted }

            assertSame(replacement, chats.folderWindows)
            assertFalse(replacement.closed)
            assertTrue(chats.hasFolderWindows())
            assertEquals(1, blockedHandle.closeCount.get())
            assertNotNull(blockedHandle.closedOnThread.get())
            assertNotEquals(mainThread, blockedHandle.closedOnThread.get())
            secondBind.cancel()
            awaitChatListCondition { secondBind.isCompleted }
        } finally {
            releaseClose.countDown()
            bindScope.coroutineContext[Job]?.cancel()
        }
    }

    /** ensurePeriodicWorkScheduled suspends via Operation.await() without blocking and retries after cancellation. */
    @Test
    fun ensurePeriodicWorkScheduledAwaitsNonBlockinglyAndResetsOnPreStartOrActiveCancellation() =
        runBlocking {
            val application = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
            val singleExecutor = Executors.newSingleThreadExecutor { Thread(it, "periodic-work-single-thread") }
            val singleDispatcher = singleExecutor.asCoroutineDispatcher()
            try {
                // 1. Cancel BEFORE coroutine body starts on a queued dispatcher: gate must still reset.
                val queuedScope = TestScope(StandardTestDispatcher())
                val preStartInvocations = AtomicInteger()
                application.ensurePeriodicWorkScheduled(queuedScope) {
                    preStartInvocations.incrementAndGet()
                    emptyList()
                }
                val queuedJob = requireNotNull(queuedScope.coroutineContext[Job])
                queuedJob.cancel()
                queuedScope.advanceUntilIdle()
                assertEquals(0, preStartInvocations.get())

                // 2. Non-blocking await on a single-threaded dispatcher + cancellation during await().
                val pendingFuture = SettableFuture.create<Operation.State.SUCCESS>()
                val scheduledStarted = CompletableDeferred<Unit>()
                val activeScope = CoroutineScope(SupervisorJob() + singleDispatcher)
                application.ensurePeriodicWorkScheduled(activeScope) {
                    scheduledStarted.complete(Unit)
                    listOf(FutureOperation(pendingFuture))
                }
                withTimeout(TIMEOUT_MS) { scheduledStarted.await() }
                val siblingRan = CompletableDeferred<Unit>()
                activeScope.launch { siblingRan.complete(Unit) }
                withTimeout(TIMEOUT_MS) { siblingRan.await() }
                withTimeout(TIMEOUT_MS) { requireNotNull(activeScope.coroutineContext[Job]).cancelAndJoin() }

                // 3. Gate was cleanly released so a fresh retry runs and succeeds.
                val retryRan = CompletableDeferred<Unit>()
                val retryScope = CoroutineScope(SupervisorJob() + singleDispatcher)
                application.ensurePeriodicWorkScheduled(retryScope) {
                    retryRan.complete(Unit)
                    listOf(FutureOperation(Futures.immediateFuture(Operation.SUCCESS)))
                }
                withTimeout(TIMEOUT_MS) { retryRan.await() }
                retryScope.coroutineContext[Job]?.cancelAndJoin()
            } finally {
                singleExecutor.shutdownNow()
            }

            // 4. Token-owned gate reset cannot clear a newer reservation.
            val gate = BackgroundWorkSchedulingGate()
            var firstToken: Any? = null
            assertTrue(gate.start { token -> firstToken = token })
            gate.resetAfterFailure(requireNotNull(firstToken))
            var secondClaimed = false
            assertTrue(gate.start { _ -> secondClaimed = true })
            assertTrue(secondClaimed)
            gate.resetAfterFailure(requireNotNull(firstToken))
            assertFalse("stale token reset must not reopen a newer claim", gate.start { _ -> })

            val source = appModuleSource("src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt")
            val body = source.functionBody("ensurePeriodicWorkScheduled")
            assertTrue("ensurePeriodicWorkScheduled must use suspending operation.await()", "operation.await()" in body)
            assertFalse("ensurePeriodicWorkScheduled must not block on result.get()", "result.get()" in body)
        }

    /** Creates a tracked ConversationController ready for wire-edit tests with one confirmed message. */
    private suspend fun wireEditController(
        state: WhiteNoiseAppState,
        fixture: MainFixtureCleanup,
        publish: suspend (String, String) -> Unit,
    ): ConversationController {
        val controller =
            fixture.track(
                ConversationController(
                    appState = state,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    messageEditPublisher = { _, _, target, text -> publish(target, text) },
                ),
            )
        controller.retryMembers()
        applyProjection(controller, projectedMessage(5uL))
        return controller
    }
}

/** Resolves the single OS thread backing [executor] up front so thread identity assertions are never null. */
private fun resolveExecutorThread(executor: ExecutorService): Thread {
    val future = executor.submit<Thread> { Thread.currentThread() }
    return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
}

/** Asserts [handle] closed exactly once on [expectedIo] and never on [caller]. */
private fun assertClosedOnceOnIo(
    handle: ThreadRecordingWindowHandle,
    expectedIo: Thread,
    caller: Thread,
) {
    assertEquals(1, handle.closeCount.get())
    val actual = handle.closedOnThread.get()
    assertNotNull("handle.close() must record the thread it executed on", actual)
    assertEquals(expectedIo, actual)
    assertNotEquals(caller, actual)
}

/** Empty [ChatsSubscriptionHandle] that suspends in [next] until closed or cancelled. */
private class EmptyChatsSubscriptionHandle : ChatsSubscriptionHandle {
    private val closed = CompletableDeferred<Unit>()

    /** Returns an empty initial group snapshot. */
    override fun snapshot(): List<AppGroupRecordFfi> = emptyList()

    /** Suspends until closed so the live stream stays active during bind tests. */
    override suspend fun next(): AppGroupRecordFfi? {
        closed.await()
        return null
    }

    /** Completes [next] when the subscription closes. */
    override fun close() {
        closed.complete(Unit)
    }
}

/** Builds a smart-folder query matching pinned chats for folder-window lifecycle tests. */
private fun pinnedFolderQuery(): ChatFolderQuery {
    val group = SmartFolderFilter.Group(children = listOf(SmartFolderFilter.Condition(FolderField.PINNED)))
    val rule = ChatFolderRule(smartFilter = SmartFolderCodec.encode(group))
    return requireNotNull(chatFolderQuery(rule, emptySet(), emptySet()))
}

/** Constructs a [RawAvRenderSession] wired to recording fakes for stream and PCM output. */
private fun rawAvSession(
    owner: RawAvRenderOwner,
    sink: RawPcmSink,
    wantVideo: Boolean = false,
    wantAudio: Boolean = true,
    streamOpener: () -> RawAvStream = {
        RecordingRawAvStream(AvStreamInfo(0, 0, FUTURE_PTS_US, 0, SAMPLE_RATE, 1)) { AvStreamFrame.AudioEnd }
    },
): RawAvRenderSession =
    RawAvRenderSession(
        context = RuntimeEnvironment.getApplication(),
        uri = Uri.parse("file:///fixture.mp4"),
        wantVideo = wantVideo,
        wantAudio = wantAudio,
        owner = owner,
        pcmFactory = { _, _, _ -> sink },
        streamOpener = streamOpener,
    )

private const val ACTIVATION = 7L
private const val SAMPLE_RATE = 48_000
private const val PCM_FRAME_BYTES = 192
private const val FUTURE_PTS_US = 5_000_000L
private const val TIMEOUT_MS = 5_000L
private const val TIMEOUT_SECONDS = 5L
private const val CALLER_THREAD = "chat-window-test-caller"
private const val IO_THREAD = "chat-window-test-io"

/** Builds an empty chat-list window snapshot for [view]. */
private fun emptyWindowSnapshot(view: ChatListViewFfi) =
    ChatListWindowSnapshotFfi(
        subscriptionGeneration = "gen",
        sequence = 0uL,
        view = view,
        rows = emptyList(),
        hasMoreBefore = false,
        hasMoreAfter = false,
        anchor = ChatListAnchorOutcomeFfi.Top,
    )

/** Recording [RawAvStream] double that counts closes and parks while driving [RawAvRenderSession.run]. */
private class RecordingRawAvStream(
    override val info: AvStreamInfo,
    private val onRead: (Int) -> AvStreamFrame,
) : RawAvStream {
    val closeCount = AtomicInteger()
    val parkCount = AtomicInteger()

    /** Records readiness observation (unused in cancellation tests). */
    override fun observeReady(
        observation: RawAvPlaybackObservation,
        activation: Long,
    ) = Unit

    /** Delegates decoded frame reads to [onRead]. */
    override fun read(
        track: Int,
        bitmaps: RawVideoBitmaps,
    ): AvStreamFrame = onRead(track)

    /** Accepts stream seeks without side effects. */
    override fun seek(positionUs: Long) = Unit

    /** Records attempts to park the stream for warm resume. */
    override fun park(idleMs: Long) {
        parkCount.incrementAndGet()
    }

    /** Never unparks in single-run tests. */
    override fun unpark(): Boolean = false

    /** Counts explicit stream closures. */
    override fun close() {
        closeCount.incrementAndGet()
    }
}

/** Recording [RawAvRenderOwner] double tracking reported failures and preparation hooks. */
private class RecordingRenderOwner(
    private val onAwaitPrepared: () -> Unit = {},
) : RawAvRenderOwner {
    @Volatile var playing = true
    val failures = mutableListOf<Pair<Long, IOException>>()

    /** Returns the active playback intent for this test activation. */
    override fun intent(): RawAvPlaybackIntent =
        RawAvPlaybackIntent(
            alive = true,
            playing = playing,
            activation = ACTIVATION,
            seek = 1L,
            positionUs = 0L,
            speed = 1f,
            gain = 1f,
            attributes = AudioAttributes.Builder().build(),
        )

    /** Runs the test-provided preparation wait hook. */
    override fun awaitPrepared() = onAwaitPrepared()

    /** Ignores stream-open metadata callbacks. */
    override fun opened(
        info: AvStreamInfo,
        activation: Long,
    ) = Unit

    /** Ignores seek acknowledgements. */
    override fun seeked(
        activation: Long,
        seek: Long,
    ) = Unit

    /** Declines frame adoption so the renderer remains owner of recycled bitmaps. */
    override fun frame(
        bitmap: Bitmap,
        rotation: Int,
        activation: Long,
        seek: Long,
    ): Boolean = false

    /** Ignores end-of-stream notifications. */
    override fun ended(
        activation: Long,
        seek: Long,
        endUs: Long,
    ) = Unit

    /** Records every reported playback failure. */
    override fun failed(
        activation: Long,
        seek: Long?,
        failure: IOException,
    ) {
        failures += activation to failure
    }
}

/** Recording [RawPcmSink] double tracking sink closure. */
private class RecordingPcmSink : RawPcmSink {
    override val sampleRate = SAMPLE_RATE
    override val channels = 1
    var closed = false

    /** Accepts every written PCM byte. */
    override fun write(
        bytes: ByteArray,
        offset: Int,
    ): Int = bytes.size - offset

    /** Starts audio output (no-op). */
    override fun play() = Unit

    /** Pauses audio output (no-op). */
    override fun pause() = Unit

    /** Applies playback speed (no-op). */
    override fun speed(value: Float) = Unit

    /** Applies output volume (no-op). */
    override fun volume(value: Float) = Unit

    /** Reports drained state immediately. */
    override fun drained(): Boolean = true

    /** Reports zero written microseconds. */
    override fun writtenPositionUs(): Long = 0L

    /** Reports zero played microseconds. */
    override fun positionUs(): Long = 0L

    /** Records sink closure. */
    override fun close() {
        closed = true
    }
}

/** Recording [ChatListWindowHandle] double capturing exact close thread and invocation count. */
private class ThreadRecordingWindowHandle(
    private val view: ChatListViewFfi,
    private val onSnapshot: () -> ChatListWindowSnapshotFfi = { emptyWindowSnapshot(view) },
    private val suspendNext: Boolean = false,
    private val onClose: () -> Unit = {},
) : ChatListWindowHandle {
    private val closedSignal = CompletableDeferred<Unit>()
    val closedOnThread = AtomicReference<Thread?>(null)
    val closeCount = AtomicInteger()

    /** Returns the scripted initial snapshot. */
    override fun snapshot(): ChatListWindowSnapshotFfi = onSnapshot()

    /** Suspends until closed when [suspendNext] is true, otherwise terminates immediately. */
    override suspend fun next(): ChatListWindowSnapshotFfi? {
        if (suspendNext) closedSignal.await()
        return null
    }

    /** Returns an empty page snapshot. */
    override suspend fun page(
        sequence: ULong,
        direction: ChatListPageDirectionFfi,
        count: UInt,
    ): ChatListWindowSnapshotFfi = emptyWindowSnapshot(view)

    /** Returns an empty anchor snapshot. */
    override suspend fun setVisibleAnchor(
        sequence: ULong,
        groupIdHex: String,
    ): ChatListWindowSnapshotFfi = emptyWindowSnapshot(view)

    /** Returns an empty top snapshot. */
    override suspend fun returnToTop(sequence: ULong): ChatListWindowSnapshotFfi = emptyWindowSnapshot(view)

    /** Records the calling thread and invocation count, then runs [onClose]. */
    override fun close() {
        closedSignal.complete(Unit)
        closedOnThread.set(Thread.currentThread())
        closeCount.incrementAndGet()
        onClose()
    }
}

/** WorkManager [Operation] backed by a caller-controlled [ListenableFuture]. */
private class FutureOperation(
    private val future: ListenableFuture<Operation.State.SUCCESS>,
) : Operation {
    /** Returns an unused LiveData state holder. */
    override fun getState(): LiveData<Operation.State> = MutableLiveData()

    /** Returns the test-controlled ListenableFuture. */
    override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future
}
