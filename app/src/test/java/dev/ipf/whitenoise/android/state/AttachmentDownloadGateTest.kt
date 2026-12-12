package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

private const val TEST_HANG_GUARD_MS = 30_000L

class AttachmentDownloadGateTest {
    @Test
    fun smallAlbumDownloadsCanStartTogether() =
        runBlocking {
            withTimeout(TEST_HANG_GUARD_MS) {
                val (maxActive, _) = runConcurrentPermits(parallelism = 3, tasks = 3, barrier = 3)
                assertEquals(3, maxActive)
            }
        }

    @Test
    fun configuredLimitStillBoundsExcessDownloads() =
        runBlocking {
            withTimeout(TEST_HANG_GUARD_MS) {
                val (maxActive, totalStarted) =
                    runConcurrentPermits(parallelism = 2, tasks = 3, barrier = 2) { startedAtBarrier, peak ->
                        assertEquals(2, startedAtBarrier)
                        assertEquals(2, peak)
                    }
                assertEquals(2, maxActive)
                assertEquals(3, totalStarted)
            }
        }

    @Test
    fun retriesTransientFailuresAfterReleasingPermit() =
        runBlocking {
            withTimeout(TEST_HANG_GUARD_MS) {
                val gate = AttachmentDownloadGate(parallelism = 1)
                val events = mutableListOf<String>()
                var attempts = 0
                val result =
                    gate.withRetryingPermit(
                        maxAttempts = 3,
                        initialBackoffMillis = 25,
                        maxBackoffMillis = 100,
                        sleep = { delayMillis ->
                            events += "sleep:$delayMillis"
                            gate.withPermit { events += "sibling" }
                        },
                    ) {
                        attempts += 1
                        events += "attempt:$attempts"
                        if (attempts < 3) error("transient")
                        "ok"
                    }
                assertEquals("ok", result)
                assertEquals(
                    listOf("attempt:1", "sleep:25", "sibling", "attempt:2", "sleep:50", "sibling", "attempt:3"),
                    events,
                )
            }
        }

    @Test
    fun cancellationIsNotRetried() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            var attempts = 0
            try {
                gate.withRetryingPermit(maxAttempts = 3, sleep = { fail("cancellation must not back off") }) {
                    attempts += 1
                    throw CancellationException("gone")
                }
                fail("expected cancellation")
            } catch (_: CancellationException) {
                assertEquals(1, attempts)
            }
        }

    @Test
    fun permanentFailureIsNotRetried() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            var attempts = 0
            try {
                gate.withRetryingPermit(
                    shouldRetry = { false },
                    sleep = { fail("permanent failure must not back off") },
                ) {
                    attempts += 1
                    error("invalid hash")
                }
                fail("expected failure")
            } catch (_: IllegalStateException) {
                assertEquals(1, attempts)
            }
        }

    @Test
    fun attachmentRetryClassifierOnlyAcceptsClearTransientFailures() {
        listOf(
            MarmotKitException.Runtime("request timed out"),
            MarmotKitException.Runtime("download returned HTTP 503"),
            MarmotKitException.Runtime("media host DNS lookup failed"),
            MarmotKitException.StorageBusy("database is locked"),
            MarmotKitException.MediaDownloadFailed("request timed out"),
        ).forEach { assertTrue(isTransientAttachmentDownloadFailure(it)) }
        listOf(
            MarmotKitException.InvalidMediaReference("media decryption failed"),
            MarmotKitException.Runtime("download returned HTTP 404"),
            MarmotKitException.MediaAttachmentRejected(MediaAttachmentRejectionKindFfi.MISSING_FIELD, "no url"),
            MarmotKitException.MediaUnfetchable("no eligible locator"),
            MarmotKitException.MediaDownloadFailed("plaintext hash mismatch"),
            IllegalStateException("unexpected failure"),
        ).forEach { assertFalse(isTransientAttachmentDownloadFailure(it)) }
    }

    @Test
    fun initialRetryBackoffMustBePositive() =
        runBlocking {
            val gate = AttachmentDownloadGate(parallelism = 1)
            try {
                gate.withRetryingPermit(initialBackoffMillis = 0) {
                    fail("zero backoff should be rejected before the first attempt")
                }
                fail("expected IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
            }
        }

    @Test
    fun pendingPermissionIsTransientButPolicyDeferralIsNot() {
        assertTrue(isTransientAttachmentDownloadFailure(AttachmentPermissionPendingException()))
        AutomaticAttachmentHold.entries.forEach { hold ->
            assertFalse(
                isTransientAttachmentDownloadFailure(
                    AttachmentAutomaticPolicyDeferredException(MediaAutoDownloadType.Video, hold),
                ),
            )
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.runConcurrentPermits(
        parallelism: Int,
        tasks: Int,
        barrier: Int,
        atBarrier: (started: Int, maxActive: Int) -> Unit = { _, _ -> },
    ): Pair<Int, Int> {
        val gate = AttachmentDownloadGate(parallelism)
        val active = AtomicInteger(0)
        val started = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val jobs =
            List(tasks) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    gate.withPermit {
                        val now = active.incrementAndGet()
                        val total = started.incrementAndGet()
                        maxActive.updateAndGet { prev -> max(prev, now) }
                        if (total == barrier) reached.complete(Unit)
                        try {
                            release.await()
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                }
            }
        reached.await()
        atBarrier(started.get(), maxActive.get())
        release.complete(Unit)
        jobs.awaitAll()
        return maxActive.get() to started.get()
    }
}
