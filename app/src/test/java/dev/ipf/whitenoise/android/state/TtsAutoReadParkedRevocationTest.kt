package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.audio.tts.FakeHistoryPager
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.FakeSessionFocus
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsHistorySession
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.projectTtsSpeakableEntry
import dev.ipf.whitenoise.android.core.TimelineProjector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Verifies native revocation across parked target-seek preparation and suspended live projection. */
@OptIn(ExperimentalCoroutinesApi::class)
class TtsAutoReadParkedRevocationTest {
    @Test
    fun parkedTargetSeekKeepsNativeSubscriptionAliveAndDeletionRevokesBeforeResume() =
        runTest {
            val fixture = Fixture(this, timelinePage(timelineRecord("m1", 0uL, "Secret text.")))
            val gate = fixture.parkTargetSeek(this)
            assertTrue("parked seek holds Preparing(Speaking)", fixture.controller.state.value is TtsState.Preparing)
            assertEquals("native subscription must stay open while parked", 0, fixture.closes)

            advanceTimeBy(5_000)
            runCurrent()
            assertTrue("deadline settles back to resumable Paused", fixture.controller.state.value is TtsState.Paused)
            assertEquals("native subscription remains open after settlement", 0, fixture.closes)

            fixture.publishWindow(timelinePage(timelineRecord("m1", 0uL, "Secret text.").copy(deleted = true)))
            runCurrent()
            assertRevokedAndUnresumable(fixture, "deletion revokes parked-then-paused queue")
            gate.complete(Unit)
        }

    @Test
    fun parkedTargetSeekRevokesEditedMessageAfterTimeoutSettlement() =
        runTest {
            val fixture = Fixture(this, timelinePage(timelineRecord("m1", 0uL, "Original body.")))
            val gate = fixture.parkTargetSeek(this)
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(fixture.controller.state.value is TtsState.Paused)

            val edit = TimelineEditSummaryFfi(1uL, "edit-m1", 2uL)
            val edited = timelineRecord("m1", 0uL, "Edited body.").copy(edit = edit)
            fixture.publishWindow(timelinePage(edited))
            runCurrent()
            assertRevokedAndUnresumable(fixture, "edit revokes parked-then-paused queue")
            gate.complete(Unit)
        }

    @Test
    fun initialStartupPreparationStillClosesPriorContinuationSubscription() =
        runTest {
            val fixture = Fixture(this, timelinePage(timelineRecord("m1", 0uL, "Original body.")), Dispatchers.IO)
            assertEquals(0, fixture.closes)
            val hold = fixture.engine.holdNextLanguageChange()
            val startJob =
                backgroundScope.launch {
                    fixture.controller.speakAsync(listOf(entry("m2", "Replacement.")), Locale.US) { true }
                }
            try {
                runCurrent()
                assertTrue(hold.started.await(5, TimeUnit.SECONDS))
                runCurrent()
                assertTrue(fixture.controller.state.value is TtsState.Preparing)
                assertEquals("replacement Preparing(Idle) must end prior subscription", 1, fixture.closes)
            } finally {
                hold.release.countDown()
            }
            startJob.join()
        }

    @Test
    fun editedLiveMessageDuringSuspendedNativeProjectionNeverReachesEngine() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val m2Draft = timelineRecord("m2", 1uL, "Superseded draft.")
            val m2Edited =
                timelineRecord("m2", 1uL, "Final edited body.").copy(edit = TimelineEditSummaryFfi(1uL, "edit-m2", 2uL))
            val fixture =
                suspendProjectionAndReplace(m1, m2Draft, timelinePage(m1, m2Edited)) {
                    it.messageIdHex == "m2" && it.plaintext == "Superseded draft."
                }
            val spokenTexts = fixture.engine.spoken.map { it.text }
            assertFalse("superseded live body must never reach the engine", spokenTexts.any { "Superseded" in it })
            assertTrue("edited live body should be appended cleanly", spokenTexts.any { "Final edited body." in it })
            assertEquals("take-once snapshot must not be re-invoked", 1, fixture.snapshotCalls)
            fixture.stopAndFlush(this)
        }

    @Test
    fun deletedLiveMessageDuringSuspendedNativeProjectionNeverReachesEngine() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val m2 = timelineRecord("m2", 1uL, "Deleted while projecting.")
            val deletedPage = timelinePage(m1, m2.copy(deleted = true))
            val fixture = suspendProjectionAndReplace(m1, m2, deletedPage) { it.messageIdHex == "m2" }
            assertEquals(listOf("m1"), fixture.controller.queuedMessageIds())
            assertFalse(fixture.engine.spoken.any { "Deleted while projecting." in it.text })
            assertEquals("take-once snapshot must not be re-invoked", 1, fixture.snapshotCalls)
            fixture.stopAndFlush(this)
        }

    @Test
    fun missingRecordFromInstalledWindowIsRejectedBeforeAppend() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val m2 = timelineRecord("m2", 1uL, "Disappeared while projecting.")
            val fixture = suspendProjectionAndReplace(m1, m2, timelinePage(m1)) { it.messageIdHex == "m2" }
            assertEquals(listOf("m1"), fixture.controller.queuedMessageIds())
            assertFalse(fixture.engine.spoken.any { "Disappeared while projecting." in it.text })
            assertEquals(1, fixture.snapshotCalls)
            fixture.stopAndFlush(this)
        }

    @Test
    fun deferredContinuationReconcilesAgainstInstalledWindowWithTakeOnceSnapshot() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val fixture = Fixture(this, timelinePage(m1))
            val gate = CompletableDeferred<Unit>()
            fixture.pager.failNextNewerLoads = 1
            fixture.pager.loadNewerGate = gate
            val newer = TimelineProjector.toAppMessageRecord(timelineRecord("m2", 1uL, "Newer."))
            fixture.pager.newerPages.addLast(listOf(newer))
            fixture.session.nextMessage()
            runCurrent()
            assertTrue("history edge load must defer live appends", fixture.session.liveAppendDeferred)

            fixture.publishWindow(timelinePage(m1, timelineRecord("m2", 1uL, "Arrived while deferred.")))
            runCurrent()
            val queued = fixture.controller.queuedMessageIds()
            assertEquals("deferred window must wait until edge deferral settles", listOf("m1"), queued)
            gate.complete(Unit)
            runCurrent()
            assertFalse(fixture.session.liveAppendDeferred)
            assertEquals(listOf("m1", "m2"), fixture.controller.queuedMessageIds())
            assertEquals("take-once snapshot must stay consumed only once", 1, fixture.snapshotCalls)
            fixture.stopAndFlush(this)
        }

    @Test
    fun concurrentWindowInstallIsSerializedWithFinalValidationAndAppend() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val m2 = timelineRecord("m2", 1uL, "Arriving.")
            val fixture = Fixture(this, timelinePage(m1))
            val enteredLock = CountDownLatch(1)
            val installerBlocked = AtomicBoolean(false)
            val installerDone = CountDownLatch(1)
            fixture.onEnterWindowLock = {
                enteredLock.countDown()
                Thread {
                    installerBlocked.set(true)
                    fixture.publishWindowBlocking(timelinePage(m1, m2.copy(deleted = true)))
                    installerDone.countDown()
                }.start()
                Thread.sleep(30)
            }
            fixture.publishWindow(timelinePage(m1, m2))
            runCurrent()
            assertTrue(enteredLock.await(5, TimeUnit.SECONDS))
            assertTrue(installerDone.await(5, TimeUnit.SECONDS))
            runCurrent()
            assertTrue(installerBlocked.get())
            val state = fixture.controller.state.value
            assertTrue("serialized deletion must revoke appended speech", state is TtsState.Idle)
            assertTrue(fixture.controller.queuedMessageIds().isEmpty())
            assertEquals(1, fixture.snapshotCalls)
        }

    private fun assertRevokedAndUnresumable(
        fixture: Fixture,
        idleMessage: String,
    ) {
        assertTrue(idleMessage, fixture.controller.state.value is TtsState.Idle)
        assertTrue(fixture.controller.queuedMessageIds().isEmpty())
        assertEquals(1, fixture.closes)
        val spokenBefore = fixture.engine.spoken.size
        fixture.controller.resume()
        assertTrue(fixture.controller.state.value is TtsState.Idle)
        assertEquals(spokenBefore, fixture.engine.spoken.size)
    }

    private suspend fun TestScope.suspendProjectionAndReplace(
        m1: TimelineMessageRecordFfi,
        m2: TimelineMessageRecordFfi,
        replacement: TimelinePageFfi,
        holdWhen: (TimelineMessageRecordFfi) -> Boolean,
    ): Fixture {
        val fixture = Fixture(this, timelinePage(m1))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.onProject = { record ->
            if (holdWhen(record)) {
                started.complete(Unit)
                release.await()
            }
        }
        fixture.publishWindow(timelinePage(m1, m2))
        runCurrent()
        started.await()
        fixture.publishWindow(replacement)
        release.complete(Unit)
        runCurrent()
        return fixture
    }

    private class Fixture(
        scope: TestScope,
        initial: TimelinePageFfi,
        preparationDispatcher: CoroutineDispatcher? = null,
    ) : TtsAutoReadContinuationHost {
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val engine = FakeSessionEngine()
        override val controller =
            TtsController(
                audioFocus = FakeSessionFocus(),
                maxChunkLength = 4_000,
                preparationDispatcher = preparationDispatcher ?: dispatcher,
                clock = { scope.testScheduler.currentTime },
            )
        val pager = FakeHistoryPager()
        val session =
            TtsHistorySession(controller, CoroutineScope(dispatcher + SupervisorJob()), { _, _ -> pager }, dispatcher)
        private val handle = ParkedRevocationHandle(initial, { closes += 1 }) { onEnterWindowLock?.invoke() }
        var onProject: suspend (TimelineMessageRecordFfi) -> Unit = {}
        var onEnterWindowLock: (() -> Unit)? = null
        var closes = 0
            private set
        val snapshotCalls: Int get() = handle.snapshotCalls

        suspend fun publishWindow(page: TimelinePageFfi) = handle.publish(page)

        fun publishWindowBlocking(page: TimelinePageFfi) = handle.publishBlocking(page)

        fun stopAndFlush(scope: TestScope) {
            controller.stop()
            scope.runCurrent()
        }

        fun parkTargetSeek(scope: TestScope): CompletableDeferred<Unit> {
            val gate = CompletableDeferred<Unit>()
            val source = requireNotNull(session.conversationSource.value)
            assertTrue(session.requestRenderedSentenceSeek("m2", 2uL, source, { gate.await().let { null } }) {})
            scope.runCurrent()
            engine.complete(0)
            scope.runCurrent()
            return gate
        }

        init {
            pager.loaded.addAll(initial.messages.map(TimelineProjector::toAppMessageRecord))
            controller.attachEngine(engine)
            controller.speak(listOf(entry("m1", initial.messages.first().plaintext)), Locale.US)
            session.onConversationSessionStarted("account", "group")
            TtsAutoReadContinuation(this, scope.backgroundScope, dispatcher).start("account", "group", Locale.US)
            scope.runCurrent()
        }

        override fun owns(
            account: String,
            group: String,
            session: Long,
        ) = controller.state.value.sessionId == session

        override val appendDeferred: Boolean get() = session.liveAppendDeferred

        override suspend fun awaitAppendReadiness() {
            session.edgeState.first { !appendDeferred }
        }

        override suspend fun awaitTailAttachment() {
            session.edgeState.first { !appendDeferred && allowsAppend() }
        }

        override fun allowsAppend(): Boolean = session.allowsLiveAppend(reconciledNativeWindow = true)

        override suspend fun project(record: TimelineMessageRecordFfi): TtsSpeakableEntry? {
            onProject(record)
            val msg = TimelineProjector.toAppMessageRecord(record)
            return projectTtsSpeakableEntry(msg, null, "Alice", parseMarkdown = { record.contentTokens })
        }

        override suspend fun open(
            account: String,
            group: String,
        ): ConversationTimelineSubscriptionHandle = handle
    }

    private companion object {
        fun entry(
            id: String,
            text: String,
        ) = TtsSpeakableEntry("alice", "Alice", text, messageIdHex = id, sourceText = text)
    }
}

private class ParkedRevocationHandle(
    private val initialPage: TimelinePageFfi,
    private val onClose: () -> Unit,
    private val onEnterLock: () -> Unit = {},
) : ConversationTimelineSubscriptionHandle {
    private val windowLock = Any()
    private val windows = Channel<TimelinePageFfi>(Channel.UNLIMITED)
    private val frame = MarmotWindowTestFakes.conversationFrame("Group")
    private var snapshotTaken = false
    private var installed: InstalledConversationWindow? = null

    var snapshotCalls = 0
        private set

    suspend fun publish(page: TimelinePageFfi) {
        synchronized(windowLock) { installed = InstalledConversationWindow(page, frame) }
        windows.send(page)
    }

    fun publishBlocking(page: TimelinePageFfi) {
        synchronized(windowLock) { installed = InstalledConversationWindow(page, frame) }
        check(windows.trySend(page).isSuccess)
    }

    override fun snapshot(): TimelinePageFfi? =
        synchronized(windowLock) {
            snapshotCalls += 1
            if (snapshotTaken) {
                null
            } else {
                snapshotTaken = true
                installed = InstalledConversationWindow(initialPage, frame)
                initialPage
            }
        }

    override suspend fun nextWindow(): TimelinePageFfi? =
        windows.receiveCatching().getOrNull()?.also { page ->
            synchronized(windowLock) { installed = InstalledConversationWindow(page, frame) }
        }

    override val installedWindowLock: Any get() = windowLock

    override fun latestInstalledWindow(): InstalledConversationWindow? =
        synchronized(windowLock) {
            onEnterLock()
            installed
        }

    override suspend fun paginateBackwards(count: UInt) = unchanged()

    override suspend fun paginateForwards(count: UInt) = unchanged()

    override suspend fun jumpToMessage(messageIdHex: String) = ConversationJumpOutcome.Missing

    override fun close() = onClose()

    private fun unchanged(): TimelinePageOutcome {
        val page = installed?.page ?: initialPage
        return TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TERMINAL, page)
    }
}
