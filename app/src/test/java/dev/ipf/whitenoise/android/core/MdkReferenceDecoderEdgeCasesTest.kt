package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardSnapshots
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventCardTimelineRecord
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Targeted regression tests for [MdkReferenceDecoder] concurrency edge cases, off-main snapshot
 * warming, and superseded emoji-set search cancellation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MdkReferenceDecoderEdgeCasesTest {
    private val testBackend = JvmTestMdkReferenceBackend()

    /** Verifies a concurrent off-main [MdkReferenceDecoder.decode] cannot leave a Main reader stuck on null. */
    @Test
    fun concurrentDecodeNeverLeavesDecodeCachedOrScheduleWarmStuckOnNull() {
        val observer = SnapshotStateObserver { it() }.apply { start() }
        try {
            MdkReferenceDecoder.withBackendForTest(testBackend::decode) {
                repeat(RACE_ITERATIONS) { idx ->
                    val token = noteForIndex(idx)
                    val invalidations = AtomicInteger()
                    val result = runConcurrentDecodeRace(token, observer, invalidations)
                    assertTrue(
                        "iteration $idx must either return the cached decode or invalidate Compose",
                        result != null || invalidations.get() >= 1,
                    )
                }
            }
        } finally {
            observer.stop()
        }
    }

    /** Verifies a 257th cold warm dropped by the in-flight cap invalidates its bucket once capacity frees. */
    @Test
    fun overflowedWarmBeyondInFlightLimitInvalidatesBucketAndWarmsOnRetry() {
        val entered = CountDownLatch(WARM_FANOUT)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(MAX_IN_FLIGHT)
        val overflowToken = noteForIndex(MAX_IN_FLIGHT)
        val observer = SnapshotStateObserver { it() }.apply { start() }
        try {
            MdkReferenceDecoder.withBackendForTest(
                { reference, context ->
                    if (reference != overflowToken) {
                        entered.countDown()
                        assertTrue(release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    }
                    testBackend.decode(reference, context).also {
                        if (reference != overflowToken) finished.countDown()
                    }
                },
            ) {
                repeat(MAX_IN_FLIGHT) { idx ->
                    MdkReferenceDecoder.decodeCachedOrScheduleWarm(noteForIndex(idx), ReferenceContextFfi.PROSE)
                }
                assertTrue("4 workers must hold the warm semaphore", entered.await(WAIT_SECONDS, TimeUnit.SECONDS))

                val bucketInvalidations = AtomicInteger()
                val proseInvalidations = AtomicInteger()
                var overflowResult: MdkReferenceDecodeResult? = null
                observer.observeReads("overflow", { bucketInvalidations.incrementAndGet() }) {
                    overflowResult =
                        MdkReferenceDecoder.decodeCachedOrScheduleWarm(overflowToken, ReferenceContextFfi.PROSE)
                }
                observer.observeReads("prose", { proseInvalidations.incrementAndGet() }) {
                    MdkReferenceDecoder.observeProseRevision()
                }
                assertNull("257th cold warm is deferred while in-flight cap is full", overflowResult)

                release.countDown()
                assertTrue("all 256 warms must complete", finished.await(WAIT_SECONDS, TimeUnit.SECONDS))
                awaitCondition {
                    ShadowLooper.idleMainLooper()
                    Snapshot.sendApplyNotifications()
                    bucketInvalidations.get() >= 1 && proseInvalidations.get() >= 1
                }

                MdkReferenceDecoder.decodeCachedOrScheduleWarm(overflowToken, ReferenceContextFfi.PROSE)
                awaitCondition {
                    ShadowLooper.idleMainLooper()
                    MdkReferenceDecoder.decodeCached(overflowToken, ReferenceContextFfi.PROSE) != null
                }
                assertNotNull(MdkReferenceDecoder.decodeCached(overflowToken, ReferenceContextFfi.PROSE))
            }
        } finally {
            release.countDown()
            observer.stop()
        }
    }

    /** Verifies [NostrEventCardSnapshots.warm] called on Main never crosses UniFFI on the Main thread. */
    @Test
    fun nostrEventCardSnapshotsWarmNeverInvokesUniFfiOnMainThread() {
        val mainViolations = AtomicInteger()
        val note = noteForIndex(999)
        val record =
            eventCardTimelineRecord(
                messageIdHex = "warm-msg-1",
                plaintext = "nostr:$note",
                contentTokens =
                    MarkdownDocumentFfi(
                        blocks =
                            listOf(
                                MarkdownBlockFfi.Paragraph(
                                    listOf(
                                        MarkdownInlineFfi.NostrUri(
                                            MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, note),
                                        ),
                                    ),
                                ),
                            ),
                        truncated = false,
                        blankLinesBefore = byteArrayOf(0),
                    ),
            )
        val snapshots = NostrEventCardSnapshots()
        MdkReferenceDecoder.withBackendForTest(
            { reference, context ->
                if (MdkReferenceDecoder.isMainThread()) mainViolations.incrementAndGet()
                testBackend.decode(reference, context)
            },
        ) {
            assertTrue("test must start on the Android Main thread", MdkReferenceDecoder.isMainThread())
            val readCount =
                runBlocking {
                    snapshots.warm(listOf(record)) { refs ->
                        refs.map { NostrEventCardState.Loaded(SAMPLE_EVENT.toCardModel()) }
                    }
                }
            assertEquals(1, readCount)
            assertEquals("zero Main-thread UniFFI calls during snapshot warm", 0, mainViolations.get())
        }
    }

    /** Verifies a slow cold `naddr1` search superseded by plain text never opens or previews the stale set. */
    @Test
    fun emojiSetSearchCoordinatorDropsSupersededColdAddressResolution() =
        runTest {
            val gate = CompletableDeferred<String?>()
            val discovered = mutableListOf<String>()
            val previewed = mutableListOf<String>()
            val opened = mutableListOf<String>()
            val scope = TestScope(StandardTestDispatcher(testScheduler))
            val coordinator =
                EmojiSetSearchCoordinator(
                    scope = scope,
                    resolveAddress = { query ->
                        if (query.startsWith("naddr1")) gate.await() else null
                    },
                )

            coordinator.submit(
                query = "naddr1coldaddress",
                onDiscover = { discovered += it },
                onPreview = { previewed += it },
                onOpen = { opened += it },
            )
            scope.advanceUntilIdle()

            coordinator.submit(
                query = "cats",
                onDiscover = { discovered += it },
                onPreview = { previewed += it },
                onOpen = { opened += it },
            )
            scope.advanceUntilIdle()
            assertEquals(listOf("cats"), discovered)

            gate.complete("naddr1coldaddress")
            scope.advanceUntilIdle()
            assertEquals("superseded naddr1 must never navigate to preview", emptyList<String>(), previewed)
            assertEquals("superseded naddr1 must never open", emptyList<String>(), opened)
        }

    /** Runs one concurrent off-main decode vs Main cache-or-warm race and returns the Main call's result. */
    private fun runConcurrentDecodeRace(
        token: String,
        observer: SnapshotStateObserver,
        invalidations: AtomicInteger,
    ): MdkReferenceDecodeResult? {
        val resultRef = arrayOfNulls<MdkReferenceDecodeResult>(1)
        runBlocking {
            val worker =
                launch(Dispatchers.Default) {
                    MdkReferenceDecoder.decode(token, ReferenceContextFfi.PROSE)
                }
            observer.observeReads(token, { invalidations.incrementAndGet() }) {
                resultRef[0] = MdkReferenceDecoder.decodeCachedOrScheduleWarm(token, ReferenceContextFfi.PROSE)
            }
            worker.join()
        }
        if (resultRef[0] == null) {
            awaitCondition {
                ShadowLooper.idleMainLooper()
                Snapshot.sendApplyNotifications()
                invalidations.get() >= 1
            }
        }
        return resultRef[0]
    }

    /** Polls [predicate] briefly until true or fails with an assertion error. */
    private fun awaitCondition(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(POLL_MILLIS)
        }
        assertTrue("timed out waiting for async decoder condition", predicate())
    }

    /** Encodes a deterministic valid `note1` token unique to [index]. */
    private fun noteForIndex(index: Int): String {
        val bytes = MutableList(32) { 0x10 }
        bytes[30] = (index ushr 8) and 0xff
        bytes[31] = index and 0xff
        return nip19("note", bytes)
    }

    private companion object {
        const val RACE_ITERATIONS = 64
        const val MAX_IN_FLIGHT = 256
        const val WARM_FANOUT = 4
        const val WAIT_SECONDS = 10L
        const val POLL_MILLIS = 10L
        val SAMPLE_EVENT =
            NostrEvent(
                id = "11".repeat(32),
                pubkey = "22".repeat(32),
                createdAt = 1_765_000_000,
                kind = 1,
                tags = emptyList(),
                content = "Warm test",
                sig = "0".repeat(128),
            )
    }
}
