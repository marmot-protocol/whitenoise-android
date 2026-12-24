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
import java.util.concurrent.TimeUnit

/** Verifies native revocation across parked target-seek preparation and suspended live projection. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TtsAutoReadParkedRevocationTest {
    @Test
    fun parkedTargetSeekKeepsNativeSubscriptionAliveAndDeletionRevokesBeforeResume() =
        runTest {
            val fixture = Fixture(this, timelinePage(timelineRecord("m1", 0uL, "Secret text.")))
            val gate = CompletableDeferred<Unit>()
            val source = requireNotNull(fixture.session.conversationSource.value)
            assertTrue(
                fixture.session.requestRenderedSentenceSeek(
                    messageIdHex = "m2",
                    timelineAt = 2uL,
                    expectedSource = source,
                    resolveTarget = {
                        gate.await()
                        null
                    },
                    onCommitted = {},
                ),
            )
            runCurrent()
            fixture.engine.complete(0)
            runCurrent()

            assertTrue("parked seek holds Preparing(Speaking)", fixture.controller.state.value is TtsState.Preparing)
            assertEquals("native subscription must stay open while parked", 0, fixture.closes)

            advanceTimeBy(5_000)
            runCurrent()
            assertTrue("deadline settles back to resumable Paused", fixture.controller.state.value is TtsState.Paused)
            assertEquals("native subscription remains open after settlement", 0, fixture.closes)

            val deleted = timelineRecord("m1", 0uL, "Secret text.").copy(deleted = true)
            fixture.publishWindow(timelinePage(deleted))
            runCurrent()

            assertTrue("deletion revokes parked-then-paused queue", fixture.controller.state.value is TtsState.Idle)
            assertTrue(fixture.controller.queuedMessageIds().isEmpty())
            assertEquals(1, fixture.closes)

            val spokenBeforeResume = fixture.engine.spoken.size
            fixture.controller.resume()
            assertTrue(fixture.controller.state.value is TtsState.Idle)
            assertEquals(spokenBeforeResume, fixture.engine.spoken.size)
            gate.complete(Unit)
        }

    @Test
    fun parkedTargetSeekRevokesEditedMessageAfterTimeoutSettlement() =
        runTest {
            val fixture = Fixture(this, timelinePage(timelineRecord("m1", 0uL, "Original body.")))
            val gate = CompletableDeferred<Unit>()
            val source = requireNotNull(fixture.session.conversationSource.value)
            assertTrue(
                fixture.session.requestRenderedSentenceSeek(
                    messageIdHex = "m2",
                    timelineAt = 2uL,
                    expectedSource = source,
                    resolveTarget = {
                        gate.await()
                        null
                    },
                    onCommitted = {},
                ),
            )
            runCurrent()
            fixture.engine.complete(0)
            runCurrent()
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue(fixture.controller.state.value is TtsState.Paused)

            val edited =
                timelineRecord("m1", 0uL, "Edited body.").copy(
                    edit = TimelineEditSummaryFfi(1uL, "edit-m1", 2uL),
                )
            fixture.publishWindow(timelinePage(edited))
            runCurrent()

            assertTrue(fixture.controller.state.value is TtsState.Idle)
            assertTrue(fixture.controller.queuedMessageIds().isEmpty())
            assertEquals(1, fixture.closes)
            val spokenBeforeResume = fixture.engine.spoken.size
            fixture.controller.resume()
            assertEquals(spokenBeforeResume, fixture.engine.spoken.size)
            gate.complete(Unit)
        }

    @Test
    fun initialStartupPreparationStillClosesPriorContinuationSubscription() =
        runTest {
            val fixture =
                Fixture(
                    scope = this,
                    initial = timelinePage(timelineRecord("m1", 0uL, "Original body.")),
                    preparationDispatcher = Dispatchers.IO,
                )
            assertEquals(0, fixture.closes)

            val hold = fixture.engine.holdNextLanguageChange()
            val startJob =
                backgroundScope.launch {
                    fixture.controller.speakAsync(
                        entries = listOf(entry("m2", "Replacement.")),
                        locale = Locale.US,
                    ) { true }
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
            val fixture = Fixture(this, timelinePage(m1))
            val projectionStarted = CompletableDeferred<Unit>()
            val releaseProjection = CompletableDeferred<Unit>()
            fixture.onProject = { record ->
                if (record.messageIdHex == "m2" && record.plaintext == "Superseded draft.") {
                    projectionStarted.complete(Unit)
                    releaseProjection.await()
                }
            }

            val m2Draft = timelineRecord("m2", 1uL, "Superseded draft.")
            fixture.publishWindow(timelinePage(m1, m2Draft))
            runCurrent()
            projectionStarted.await()

            // Sender edits m2 while m2's draft is suspended inside native projection.
            val m2Edited =
                timelineRecord("m2", 1uL, "Final edited body.").copy(
                    edit = TimelineEditSummaryFfi(1uL, "edit-m2", 2uL),
                )
            fixture.publishWindow(timelinePage(m1, m2Edited))
            releaseProjection.complete(Unit)
            runCurrent()

            val spokenTexts = fixture.engine.spoken.map { it.text }
            assertFalse("superseded live body must never reach the engine", spokenTexts.any { "Superseded" in it })
            assertTrue("edited live body should be appended cleanly", spokenTexts.any { "Final edited body." in it })
            assertEquals("take-once snapshot must not be re-invoked", 1, fixture.snapshotCalls)
            fixture.controller.stop()
            runCurrent()
        }

    @Test
    fun deletedLiveMessageDuringSuspendedNativeProjectionNeverReachesEngine() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val fixture = Fixture(this, timelinePage(m1))
            val projectionStarted = CompletableDeferred<Unit>()
            val releaseProjection = CompletableDeferred<Unit>()
            fixture.onProject = { record ->
                if (record.messageIdHex == "m2") {
                    projectionStarted.complete(Unit)
                    releaseProjection.await()
                }
            }

            val m2 = timelineRecord("m2", 1uL, "Deleted while projecting.")
            fixture.publishWindow(timelinePage(m1, m2))
            runCurrent()
            projectionStarted.await()

            fixture.publishWindow(timelinePage(m1, m2.copy(deleted = true)))
            releaseProjection.complete(Unit)
            runCurrent()

            assertEquals(listOf("m1"), fixture.controller.queuedMessageIds())
            assertFalse(fixture.engine.spoken.any { "Deleted while projecting." in it.text })
            assertEquals("take-once snapshot must not be re-invoked", 1, fixture.snapshotCalls)
            fixture.controller.stop()
            runCurrent()
        }

    @Test
    fun missingRecordFromInstalledWindowIsRejectedBeforeAppend() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val fixture = Fixture(this, timelinePage(m1))
            val projectionStarted = CompletableDeferred<Unit>()
            val releaseProjection = CompletableDeferred<Unit>()
            fixture.onProject = { record ->
                if (record.messageIdHex == "m2") {
                    projectionStarted.complete(Unit)
                    releaseProjection.await()
                }
            }

            val m2 = timelineRecord("m2", 1uL, "Disappeared while projecting.")
            fixture.publishWindow(timelinePage(m1, m2))
            runCurrent()
            projectionStarted.await()

            // A newer installed window omits m2 completely; absence must fail closed rather than trust stale body.
            fixture.publishWindow(timelinePage(m1))
            releaseProjection.complete(Unit)
            runCurrent()

            assertEquals(listOf("m1"), fixture.controller.queuedMessageIds())
            assertFalse(fixture.engine.spoken.any { "Disappeared while projecting." in it.text })
            assertEquals(1, fixture.snapshotCalls)
            fixture.controller.stop()
            runCurrent()
        }

    @Test
    fun deferredContinuationReconcilesAgainstInstalledWindowWithTakeOnceSnapshot() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val fixture = Fixture(this, timelinePage(m1))
            val gate = CompletableDeferred<Unit>()
            // Trigger real history edge deferral via nextMessage() (rendered seeks deliberately do not defer append).
            fixture.pager.failNextNewerLoads = 1
            fixture.pager.loadNewerGate = gate
            val newerAppRecord = TimelineProjector.toAppMessageRecord(timelineRecord("m2", 1uL, "Newer."))
            fixture.pager.newerPages.addLast(listOf(newerAppRecord))
            fixture.session.nextMessage()
            runCurrent()
            assertTrue("history edge load must defer live appends", fixture.session.liveAppendDeferred)

            val m2 = timelineRecord("m2", 1uL, "Arrived while deferred.")
            fixture.publishWindow(timelinePage(m1, m2))
            runCurrent()
            assertEquals(
                "deferred window must wait until edge deferral settles",
                listOf("m1"),
                fixture.controller.queuedMessageIds(),
            )

            gate.complete(Unit)
            runCurrent()
            assertFalse(fixture.session.liveAppendDeferred)
            assertEquals(listOf("m1", "m2"), fixture.controller.queuedMessageIds())
            assertEquals("take-once snapshot must stay consumed only once", 1, fixture.snapshotCalls)
            fixture.controller.stop()
            runCurrent()
        }

    /**
     * An IO worker installing a deletion while the final validation/append holds the window lock is observed
     * blocked on that lock, and the deletion it installs afterwards revokes the appended speech.
     */
    @Test
    fun concurrentWindowInstallIsSerializedWithFinalValidationAndAppend() =
        runTest {
            val m1 = timelineRecord("m1", 0uL, "First.")
            val fixture = Fixture(this, timelinePage(m1))
            val m2 = timelineRecord("m2", 1uL, "Arriving.")
            val enteredLock = java.util.concurrent.CountDownLatch(1)
            val installerBlocked =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val installerDone = java.util.concurrent.CountDownLatch(1)
            fixture.onEnterWindowLock = {
                enteredLock.countDown()
                // Prove an IO worker installing a deletion cannot slip inside the validation/append critical section.
                val installer =
                    Thread {
                        fixture.publishWindowBlocking(timelinePage(m1, m2.copy(deleted = true)))
                        installerDone.countDown()
                    }
                installer.start()
                if (awaitBlocked(installer)) installerBlocked.set(true)
            }

            fixture.publishWindow(timelinePage(m1, m2))
            runCurrent()
            assertTrue(enteredLock.await(5, TimeUnit.SECONDS))
            assertTrue(installerDone.await(5, TimeUnit.SECONDS))
            runCurrent()
            assertTrue(installerBlocked.get())
            assertTrue(
                "serialized deletion must revoke appended speech",
                fixture.controller.state.value is TtsState.Idle,
            )
            assertTrue(fixture.controller.queuedMessageIds().isEmpty())
            assertEquals(1, fixture.snapshotCalls)
        }

    private class Fixture(
        scope: TestScope,
        initial: TimelinePageFfi,
        preparationDispatcher: CoroutineDispatcher? = null,
    ) : TtsAutoReadContinuationHost {
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val engine = FakeSessionEngine()
        val focus = FakeSessionFocus()
        override val controller =
            TtsController(
                audioFocus = focus,
                maxChunkLength = 4_000,
                preparationDispatcher = preparationDispatcher ?: dispatcher,
                clock = { scope.testScheduler.currentTime },
            )
        val pager = FakeHistoryPager()
        val session =
            TtsHistorySession(
                controller = controller,
                scope = CoroutineScope(dispatcher + SupervisorJob()),
                resolvePager = { _, _ -> pager },
                preparationDispatcher = dispatcher,
            )
        private val handle =
            ParkedRevocationHandle(
                initialPage = initial,
                onClose = { closes += 1 },
                onEnterLock = { onEnterWindowLock?.invoke() },
            )
        var onProject: suspend (TimelineMessageRecordFfi) -> Unit = {}
        var onEnterWindowLock: (() -> Unit)? = null
        var closes = 0
            private set
        val snapshotCalls: Int get() = handle.snapshotCalls

        suspend fun publishWindow(page: TimelinePageFfi) = handle.publish(page)

        fun publishWindowBlocking(page: TimelinePageFfi) = handle.publishBlocking(page)

        init {
            pager.loaded.addAll(initial.messages.map(TimelineProjector::toAppMessageRecord))
            controller.attachEngine(engine)
            val firstText = initial.messages.first().plaintext
            controller.speak(listOf(entry("m1", firstText)), Locale.US)
            session.onConversationSessionStarted("account", "group")
            TtsAutoReadContinuation(this, scope.backgroundScope, dispatcher).start("account", "group", Locale.US)
            scope.runCurrent()
        }

        override fun owns(
            account: String,
            group: String,
            session: Long,
        ): Boolean = controller.state.value.sessionId == session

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
            return projectTtsSpeakableEntry(
                message = TimelineProjector.toAppMessageRecord(record),
                editedText = null,
                senderDisplayName = "Alice",
                parseMarkdown = { record.contentTokens },
            )
        }

        override suspend fun open(
            account: String,
            group: String,
        ): ConversationTimelineSubscriptionHandle = handle
    }

    private companion object {
        private const val BLOCKED_DEADLINE_MILLIS = 5_000L

        /**
         * Waits, up to a bounded deadline, until [thread] is blocked on a monitor. The hook that calls this
         * holds the window lock, and the installer's first monitor is that lock, so a blocked installer is
         * contending for it. Returns false when it never blocked, so the caller fails instead of passing
         * without proving contention.
         */
        fun awaitBlocked(thread: Thread): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BLOCKED_DEADLINE_MILLIS)
            while (System.nanoTime() < deadline && thread.isAlive) {
                if (thread.state == Thread.State.BLOCKED) return true
                Thread.yield()
            }
            return false
        }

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
        synchronized(windowLock) {
            installed = InstalledConversationWindow(page, frame)
        }
        windows.send(page)
    }

    fun publishBlocking(page: TimelinePageFfi) {
        synchronized(windowLock) {
            installed = InstalledConversationWindow(page, frame)
        }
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
            synchronized(windowLock) {
                installed = InstalledConversationWindow(page, frame)
            }
        }

    override val installedWindowLock: Any get() = windowLock

    /**
     * Runs the hook before taking the fake's own lock, so an installer the hook starts can only be blocked by
     * a lock production already holds around this read, not by this fake.
     */
    override fun latestInstalledWindow(): InstalledConversationWindow? {
        onEnterLock()
        return synchronized(windowLock) { installed }
    }

    override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = unchanged()

    override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = unchanged()

    override suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome = ConversationJumpOutcome.Missing

    override fun close() = onClose()

    private fun unchanged(): TimelinePageOutcome =
        TimelinePageOutcome.Unchanged(
            ConversationWindowUnchangedReason.TERMINAL,
            installed?.page ?: initialPage,
        )
}
