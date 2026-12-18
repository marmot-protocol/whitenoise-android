package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.ReferenceContextFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardSnapshots
import dev.ipf.whitenoise.android.ui.conversation.nostr.NostrEventCardState
import dev.ipf.whitenoise.android.ui.conversation.nostr.eventCardTimelineRecord
import dev.ipf.whitenoise.android.ui.conversation.nostr.toCardModel
import dev.ipf.whitenoise.android.ui.linkFixture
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
import org.junit.Assert.assertFalse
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
        val activeWorkers = minOf(WARM_FANOUT, maxOf(2, Runtime.getRuntime().availableProcessors()))
        val entered = CountDownLatch(activeWorkers)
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
                assertTrue(
                    "$activeWorkers workers must hold the warm semaphore",
                    entered.await(WAIT_SECONDS, TimeUnit.SECONDS),
                )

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

    /** Verifies repeat checks with >512 ordinary Markdown links schedule zero decodes and avoid cache thrash. */
    @Test
    fun repeatChecksWithOverFiveHundredOrdinaryLinksQueueZeroDecodesAndWarmColdAliasOnce() {
        val note = noteForIndex(500)
        val nevent = neventForIndex(500)
        val document = documentWithOrdinaryLinks(note, nevent)
        val decodeCalls = AtomicInteger()
        MdkReferenceDecoder.withBackendForTest(
            { reference, context ->
                decodeCalls.incrementAndGet()
                testBackend.decode(reference, context)
            },
        ) {
            val stableId = requireNotNull(NostrEventReferenceDecoder.eventReference(note)?.stableId)
            val represented = setOf(stableId)
            val baselineCalls = decodeCalls.get()

            // Pure repeat checks over 600 ordinary links and a cold alias must queue zero decodes.
            document.blocks.forEach { block ->
                val inlines = (block as MarkdownBlockFfi.Paragraph).inlines
                inlines.onlyRepeatsRepresentedEventsCached(represented)
                inlines.withoutRepeatsOfCached(represented)
            }
            ShadowLooper.idleMainLooper()
            assertEquals("repeat checks must never queue decodes", baselineCalls, decodeCalls.get())

            // Bounded public-event scan warms only the cold alias, never any of the 600 ordinary links.
            nostrEventReferencesCachedOrScheduleWarm(document)
            awaitCondition {
                ShadowLooper.idleMainLooper()
                MdkReferenceDecoder.decodeCached(nevent, ReferenceContextFfi.PROSE) != null
            }
            assertEquals("only the single cold nevent alias should decode", baselineCalls + 1, decodeCalls.get())
            val aliasParagraph = (document.blocks[1] as MarkdownBlockFfi.Paragraph).inlines
            assertTrue(
                "warmed nevent alias paragraph must collapse as a repeat",
                aliasParagraph.onlyRepeatsRepresentedEventsCached(represented),
            )
            assertEquals(emptyList<MarkdownInlineFfi>(), aliasParagraph.withoutRepeatsOfCached(represented))

            val refTokens =
                appModuleSource("src/main/java/dev/ipf/whitenoise/android/core/NostrEventReferenceTokens.kt")
            val repeatLookupBody = refTokens.functionBody("cachedNostrEventStableId")
            assertFalse("repeat lookup must never schedule warms", "ScheduleWarm" in repeatLookupBody)
            assertTrue("repeat lookup must read cache only", "cachedEventReference(" in repeatLookupBody)
        }
    }

    /** Verifies 16 labeled Nostr links cannot starve a trailing card-bearing HTTPS link warm. */
    @Test
    fun labeledNostrLinksCannotStarveCardBearingHttpsLinkWarm() {
        val cardNote = noteForIndex(850)
        val labeledLinkParagraphs =
            (0 until LABELED_NOSTR_LINK_COUNT).map { idx ->
                val aliasNote = noteForIndex(800 + idx)
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        linkFixture(
                            dest = "nostr:$aliasNote",
                            title = null,
                            children = listOf(MarkdownInlineFfi.Text("Reference $idx")),
                            classification = MarkdownLinkDestinationKindFfi.NOSTR,
                        ),
                    ),
                )
            }
        val cardLinkParagraph =
            MarkdownBlockFfi.Paragraph(
                listOf(
                    linkFixture(
                        dest = "https://njump.me/$cardNote",
                        title = null,
                        children = listOf(MarkdownInlineFfi.Text("Open card")),
                        classification = MarkdownLinkDestinationKindFfi.WEB,
                    ),
                ),
            )
        val document =
            MarkdownDocumentFfi(
                blocks = labeledLinkParagraphs + cardLinkParagraph,
                truncated = false,
                blankLinesBefore = ByteArray(labeledLinkParagraphs.size + 1) { 1 },
            )
        val orderedTokens = nostrEventReferenceTokens(document).toList()
        assertEquals("card candidate must be scheduled ahead of repeat aliases", cardNote, orderedTokens.first())
        assertEquals(LABELED_NOSTR_LINK_COUNT + 1, orderedTokens.size)

        MdkReferenceDecoder.withBackendForTest(testBackend::decode) {
            assertNull(MdkReferenceDecoder.decodeCached(cardNote, ReferenceContextFfi.PROSE))
            nostrEventReferencesCachedOrScheduleWarm(document)
            awaitCondition {
                ShadowLooper.idleMainLooper()
                MdkReferenceDecoder.decodeCached(cardNote, ReferenceContextFfi.PROSE) != null
            }
            val resolved = nostrEventReferencesCachedOrScheduleWarm(document)
            assertEquals("trailing HTTPS card candidate must resolve on cold cache", 1, resolved.size)
            assertEquals(cardNote, resolved.single().authoredReference)
        }
    }

    /** Verifies an unexpected non-cancellation backend exception in a background warm is contained cleanly. */
    @Test
    fun backgroundWarmContainsUnexpectedBackendFailureAndReleasesSlot() {
        val failingToken = noteForIndex(701)
        val healthyToken = noteForIndex(702)
        val attempts = AtomicInteger()
        val failedOnce = CountDownLatch(1)
        MdkReferenceDecoder.withBackendForTest(
            { reference, context ->
                if (reference == failingToken && attempts.getAndIncrement() == 0) {
                    failedOnce.countDown()
                    throw IllegalStateException("simulated transient backend failure")
                }
                testBackend.decode(reference, context)
            },
        ) {
            assertNull(MdkReferenceDecoder.decodeCachedOrScheduleWarm(failingToken, ReferenceContextFfi.PROSE))
            assertTrue("failing warm must execute", failedOnce.await(WAIT_SECONDS, TimeUnit.SECONDS))

            // A sibling warm must succeed and not be cancelled by the earlier failure.
            MdkReferenceDecoder.decodeCachedOrScheduleWarm(healthyToken, ReferenceContextFfi.PROSE)
            awaitCondition {
                ShadowLooper.idleMainLooper()
                MdkReferenceDecoder.decodeCached(healthyToken, ReferenceContextFfi.PROSE) != null
            }

            // The failed token's in-flight slot must have been released so a retry succeeds.
            awaitCondition {
                MdkReferenceDecoder.decodeCachedOrScheduleWarm(failingToken, ReferenceContextFfi.PROSE)
                ShadowLooper.idleMainLooper()
                MdkReferenceDecoder.decodeCached(failingToken, ReferenceContextFfi.PROSE) != null
            }
            assertTrue(
                MdkReferenceDecoder.decodeCached(failingToken, ReferenceContextFfi.PROSE) is
                    MdkReferenceDecodeResult.Decoded,
            )
        }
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

    /** Builds a document with a cached [note], a cold [nevent] alias, and [ORDINARY_LINK_COUNT] web links. */
    private fun documentWithOrdinaryLinks(
        note: String,
        nevent: String,
    ): MarkdownDocumentFfi {
        val linkParagraphs =
            (0 until ORDINARY_LINK_COUNT).map { idx ->
                MarkdownBlockFfi.Paragraph(
                    listOf(
                        linkFixture(
                            dest = "https://example.com/article/$idx",
                            title = null,
                            children = listOf(MarkdownInlineFfi.Text("Article $idx")),
                            classification = MarkdownLinkDestinationKindFfi.WEB,
                        ),
                    ),
                )
            }
        return MarkdownDocumentFfi(
            blocks =
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NOTE, note))),
                    ),
                    MarkdownBlockFfi.Paragraph(
                        listOf(MarkdownInlineFfi.NostrUri(MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NEVENT, nevent))),
                    ),
                ) + linkParagraphs,
            truncated = false,
            blankLinesBefore = ByteArray(linkParagraphs.size + 2) { 1 },
        )
    }

    /** Encodes a deterministic valid `note1` token unique to [index]. */
    private fun noteForIndex(index: Int): String {
        val bytes = MutableList(32) { 0x10 }
        bytes[30] = (index ushr 8) and 0xff
        bytes[31] = index and 0xff
        return nip19("note", bytes)
    }

    /** Encodes a deterministic valid `nevent1` alias for the same event id as [noteForIndex]. */
    private fun neventForIndex(index: Int): String {
        val bytes = MutableList(32) { 0x10 }
        bytes[30] = (index ushr 8) and 0xff
        bytes[31] = index and 0xff
        return nip19("nevent", nip19Tlv(0, bytes))
    }

    private companion object {
        const val RACE_ITERATIONS = 64
        const val MAX_IN_FLIGHT = 256
        const val WARM_FANOUT = 4
        const val ORDINARY_LINK_COUNT = 600
        const val LABELED_NOSTR_LINK_COUNT = 16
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
