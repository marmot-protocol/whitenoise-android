package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.ipf.marmotkit.HostPerformanceOperationFfi as Op
import dev.ipf.marmotkit.HostPerformanceOutcomeFfi as Outcome

class HostPerformanceTelemetryTest {
    @Test
    fun firstTerminalOutcomeWins() {
        var now = 100L
        val samples = mutableListOf<Sample>()
        val attempt = recorder(now = { now }, samples = samples).begin(Op.MEDIA_LOAD)
        now = 145L
        assertTrue(attempt.success())
        assertFalse(attempt.failure())
        assertEquals(listOf(Sample(Op.MEDIA_LOAD, 45L, Outcome.SUCCESS)), samples)
    }

    @Test
    fun staleGenerationCannotReportSuccessIntoReplacementRuntime() {
        var generation = 7
        var now = 10L
        val samples = mutableListOf<Sample>()
        val attempt = recorder(generation = { generation }, now = { now }, samples = samples).begin(Op.ACCOUNT_SWITCH)
        generation = 8
        now = 30L
        attempt.success()
        assertEquals(listOf(Sample(Op.ACCOUNT_SWITCH, 20L, Outcome.CANCELLED)), samples)
    }

    @Test
    fun coldStartSampleReplaysWhenItsRuntimeIsPublished() {
        val samples = mutableListOf<Sample>()
        val recorder = HostPerformanceRecorder(generation = { 4 }, nowMs = { 10L })
        recorder.record(Op.WINDOW_INIT, durationMs = 7L, outcome = Outcome.SUCCESS)
        assertTrue(samples.isEmpty())
        recorder.publishEmitter(owner = Any(), ownerGeneration = 4, emitter = samples.emitter())
        assertEquals(listOf(Sample(Op.WINDOW_INIT, 7L, Outcome.SUCCESS)), samples)
    }

    @Test
    fun coldStartAttemptCompletesAfterItsFirstRuntimePublication() {
        var now = 20L
        val firstRuntimeSamples = mutableListOf<Sample>()
        val replacementSamples = mutableListOf<Sample>()
        val recorder = HostPerformanceRecorder(generation = { 2 }, nowMs = { now })
        val attempt = recorder.begin(Op.FOREGROUND_LOCAL_READY)
        val firstOwner = Any()
        recorder.publishEmitter(firstOwner, ownerGeneration = 2, emitter = firstRuntimeSamples.emitter())
        recorder.clearEmitter(firstOwner)
        recorder.publishEmitter(Any(), ownerGeneration = 2, emitter = replacementSamples.emitter())
        now = 35L
        attempt.success()
        assertEquals(listOf(Sample(Op.FOREGROUND_LOCAL_READY, 15L, Outcome.SUCCESS)), firstRuntimeSamples)
        assertTrue(replacementSamples.isEmpty())
    }

    @Test
    fun unpublishedStaleGenerationIsNotReplayedIntoReplacementRuntime() {
        var generation = 1
        val replacementSamples = mutableListOf<Sample>()
        val recorder = HostPerformanceRecorder(generation = { generation }, nowMs = { 0L })
        recorder.record(Op.SPLASH_READY, durationMs = 5L, outcome = Outcome.SUCCESS)
        generation = 2
        recorder.publishEmitter(Any(), ownerGeneration = 2, emitter = replacementSamples.emitter())
        assertTrue(replacementSamples.isEmpty())
    }

    @Test
    fun deferredSamplesDiscardTheOldestEntryAtTheBound() {
        val samples = mutableListOf<Sample>()
        val recorder = HostPerformanceRecorder(generation = { 1 }, nowMs = { 0L })
        repeat(MAX_DEFERRED_HOST_PERFORMANCE_EMITTERS + 1) { index ->
            recorder.record(Op.WINDOW_INIT, durationMs = index.toLong(), outcome = Outcome.SUCCESS)
        }
        recorder.publishEmitter(Any(), ownerGeneration = 1, emitter = samples.emitter())
        assertEquals(MAX_DEFERRED_HOST_PERFORMANCE_EMITTERS, samples.size)
        assertEquals(1L, samples.first().durationMs)
        assertEquals(MAX_DEFERRED_HOST_PERFORMANCE_EMITTERS.toLong(), samples.last().durationMs)
    }

    @Test
    fun commitMeasuredWorkCancelsANormalReturnWithoutACommit() =
        runTest {
            val samples = mutableListOf<Sample>()
            measureHostPerformanceCommit(recorder(samples = samples).begin(Op.TIMELINE_APPLY)) { "stale" }
            assertEquals(Outcome.CANCELLED, samples.single().outcome)
        }

    @Test
    fun commitMeasuredWorkSucceedsOnlyFromTheCommitCallback() =
        runTest {
            val samples = mutableListOf<Sample>()
            measureHostPerformanceCommit(recorder(samples = samples).begin(Op.TIMELINE_APPLY)) { it() }
            assertEquals(Outcome.SUCCESS, samples.single().outcome)
        }

    @Test
    fun commitMeasuredWorkRecordsAndRethrowsFailures() =
        runTest {
            val samples = mutableListOf<Sample>()
            val attempt = recorder(samples = samples).begin(Op.TIMELINE_APPLY)
            val thrown =
                runCatching { measureHostPerformanceCommit(attempt) { throw IllegalStateException("apply failed") } }
                    .exceptionOrNull()
            assertTrue(thrown is IllegalStateException)
            assertEquals(Outcome.FAILURE, samples.single().outcome)
        }

    @Test
    fun commitMeasuredWorkRecordsAndRethrowsCancellation() =
        runTest {
            val samples = mutableListOf<Sample>()
            val attempt = recorder(samples = samples).begin(Op.TIMELINE_APPLY)
            val thrown =
                runCatching { measureHostPerformanceCommit(attempt) { throw CancellationException("apply cancelled") } }
                    .exceptionOrNull()
            assertTrue(thrown is CancellationException)
            assertEquals(Outcome.CANCELLED, samples.single().outcome)
        }

    @Test
    fun cancellationIsTerminalAndRethrown() =
        runTest {
            val samples = mutableListOf<Sample>()
            val thrown =
                runCatching {
                    recorder(samples = samples).measure(Op.TIMELINE_PAGE) { throw CancellationException("test") }
                }.exceptionOrNull()
            assertTrue(thrown is CancellationException)
            assertEquals(Outcome.CANCELLED, samples.single().outcome)
        }

    @Test
    fun androidCatalogContainsEverySharedStageAndNoLinuxStage() {
        val expected = Op.entries.filterNot { it.name.startsWith("LINUX_") }.toSet()
        assertEquals(expected, ANDROID_HOST_PERFORMANCE_OPERATIONS)
        assertEquals(34, expected.size)
    }

    @Test
    fun conversationMilestonesSucceedExactlyOnceAtRenderedBoundaries() {
        var now = 100L
        val samples = mutableListOf<Sample>()
        val timing = presentationTiming({ now }, recorder(now = { now }, samples = samples))
        timing.begin(receivedAtElapsedMs = 100L, ticket = null)
        timing.timelinePublished()
        now = 125L
        timing.windowVisible()
        timing.windowVisible()
        now = 140L
        timing.composerReady()
        timing.composerReady()
        timing.cancel()
        assertEquals(
            listOf(
                Sample(Op.CONVERSATION_LOCAL_VISIBLE, 25L, Outcome.SUCCESS),
                Sample(Op.CONVERSATION_COMPOSER_READY, 40L, Outcome.SUCCESS),
            ),
            samples,
        )
    }

    @Test
    fun conversationReplacementCancelsOldMilestonesWithoutCompletingTheNewRuntime() {
        var generation = 1
        var now = 50L
        val originalSamples = mutableListOf<Sample>()
        val replacementSamples = mutableListOf<Sample>()
        val recorder = HostPerformanceRecorder(generation = { generation }, nowMs = { now })
        val originalOwner = Any()
        recorder.publishEmitter(originalOwner, ownerGeneration = generation, emitter = originalSamples.emitter())
        val staleTiming = presentationTiming({ now }, recorder)
        staleTiming.begin(receivedAtElapsedMs = now, ticket = null)
        generation = 2
        recorder.clearEmitter(originalOwner)
        recorder.publishEmitter(Any(), ownerGeneration = generation, emitter = replacementSamples.emitter())
        now = 75L
        staleTiming.cancel()
        staleTiming.timelinePublished()
        staleTiming.windowVisible()
        staleTiming.composerReady()
        assertEquals(
            listOf(
                Sample(Op.CONVERSATION_LOCAL_VISIBLE, 25L, Outcome.CANCELLED),
                Sample(Op.CONVERSATION_COMPOSER_READY, 25L, Outcome.CANCELLED),
            ),
            originalSamples,
        )
        assertTrue(replacementSamples.isEmpty())
    }

    @Test
    fun warmForegroundReadySettlesWithoutAComposeCallback() {
        var now = 10L
        val samples = mutableListOf<Sample>()
        val slot = HostPerformanceAttemptSlot()
        slot.replace(recorder(now = { now }, samples = samples).begin(Op.FOREGROUND_LOCAL_READY))
        now = 14L
        assertTrue(slot.successIf(ready = true))
        assertEquals(listOf(Sample(Op.FOREGROUND_LOCAL_READY, 4L, Outcome.SUCCESS)), samples)
    }

    @Test
    fun coldForegroundWaitsForLocalReadiness() {
        var now = 100L
        val samples = mutableListOf<Sample>()
        val slot = HostPerformanceAttemptSlot()
        slot.replace(recorder(now = { now }, samples = samples).begin(Op.FOREGROUND_LOCAL_READY))
        assertFalse(slot.successIf(ready = false))
        assertTrue(samples.isEmpty())
        now = 145L
        assertTrue(slot.success())
        assertEquals(45L, samples.single().durationMs)
    }

    @Test
    fun outboundVisibilityWaitsForTheClaimedRenderedBatch() {
        var now = 20L
        val samples = mutableListOf<Sample>()
        val registry = HostPerformanceAttemptRegistry()
        registry.register("optimistic-1", recorder(now = { now }, samples = samples).begin(Op.OUTBOUND_MESSAGE_VISIBLE))
        val rendered = registry.claimAll()
        assertTrue(samples.isEmpty())
        assertTrue(registry.claimAll().isEmpty)
        now = 35L
        rendered.success()
        assertEquals(Sample(Op.OUTBOUND_MESSAGE_VISIBLE, 15L, Outcome.SUCCESS), samples.single())
    }

    @Test
    fun inboundReplacementCancelsTheSupersededFrameOwner() {
        var now = 0L
        val samples = mutableListOf<Sample>()
        val telemetry = recorder(now = { now }, samples = samples)
        val slot = HostPerformanceAttemptSlot()
        slot.replace(telemetry.begin(Op.INBOUND_MESSAGE_VISIBLE))
        now = 8L
        slot.replace(telemetry.begin(Op.INBOUND_MESSAGE_VISIBLE))
        now = 13L
        slot.success()
        assertEquals(
            listOf(
                Sample(Op.INBOUND_MESSAGE_VISIBLE, 8L, Outcome.CANCELLED),
                Sample(Op.INBOUND_MESSAGE_VISIBLE, 5L, Outcome.SUCCESS),
            ),
            samples,
        )
    }

    @Test
    fun settingsSaveUsesTheDurableCommitResult() {
        val samples = mutableListOf<Sample>()
        completeHostPreferenceCommit(recorder(samples = samples).begin(Op.SETTINGS_SAVE)) { false }
        assertEquals(Outcome.FAILURE, samples.single().outcome)
    }

    private fun presentationTiming(
        now: () -> Long,
        recorder: HostPerformanceRecorder,
    ) = ConversationWindowPresentationTiming(nowMs = now, beginHostAttempt = recorder::begin, emit = { _, _ -> })

    private fun recorder(
        generation: () -> Int = { 1 },
        now: () -> Long = { 0L },
        samples: MutableList<Sample>,
    ) = HostPerformanceRecorder(generation = generation, nowMs = now).also { recorder ->
        recorder.publishEmitter(owner = Any(), ownerGeneration = generation(), emitter = samples.emitter())
    }

    private fun MutableList<Sample>.emitter() =
        HostPerformanceEmitter { operation, durationMs, outcome ->
            this += Sample(operation, durationMs, outcome)
        }

    private data class Sample(
        val operation: Op,
        val durationMs: Long,
        val outcome: Outcome,
    )
}
