package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.toByteArrayWithin
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Integration assertions at the production Android/native boundary, not HTTP timing claims. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaDownloadHostRegressionTest {
    /** Retained Open stays usable while every acquisition slot is occupied by unrelated files. */
    @Test
    fun canonicalRetainedReadDoesNotWaitForSaturatedAcquisitionGate() =
        runTest(dispatcher) {
            val first = async { download(0) }
            val completed = fixture.entered.receive()
            val expected = bytes(reference(0).fileName)
            completed.succeed(expected)
            assertArrayEquals(expected, first.await())

            val backlog = (1..4).map { index -> async { download(index) } }
            val held = List(4) { fixture.entered.receive() }
            assertEquals(4, fixture.active.get())
            try {
                val retained = async { download(0, AttachmentDownloadPriority.Interactive) }
                // Timeout is only a deadlock guard. All four permits remain held until after this read.
                assertArrayEquals(
                    expected,
                    withContext(Dispatchers.Default) { withTimeout(5_000L) { retained.await() } },
                )
                assertEquals(4, fixture.active.get())
                assertEquals(0, fixture.explicitDemands.get())
                assertEquals(5, fixture.calls.size)
            } finally {
                held.forEach { it.succeed(bytes(it.reference.fileName)) }
                backlog.awaitAll()
            }
        }

    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Installs a deterministic main dispatcher and a private encrypted test cache. */
    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = MediaDownloadIntegrationFixture()
    }

    /** Releases only this test's work, files, and dispatcher. */
    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.closeAndDrain(dispatcher)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** With every slot held, a visible bubble's request is admitted before durable work that queued earlier. */
    @Test
    fun aVisibleBubbleRequestGoesAheadOfEarlierDurableWork() =
        runTest(dispatcher) {
            val held = (0 until 4).map { index -> async { download(index) } }
            val holders = List(4) { fixture.entered.receive() }
            val durable = async { observe(4) }
            fixture.awaitOwners(5)
            runCurrent()
            val visible = async { download(5) }
            fixture.awaitOwners(6)
            runCurrent()
            holders.first().succeed(bytes(holders.first().reference.fileName))
            val next = fixture.entered.receive()
            assertEquals(reference(5), next.reference)
            next.succeed(bytes(next.reference.fileName))
            holders[1].succeed(bytes(holders[1].reference.fileName))
            val afterVisible = fixture.entered.receive()
            assertEquals("durable work still runs once a slot frees", reference(4), afterVisible.reference)
            (holders.drop(2) + afterVisible).forEach { it.succeed(bytes(it.reference.fileName)) }
            (held + visible).awaitAll()
            durable.await()
        }

    /** Sixteen distinct cold references share four slots; a late explicit request gets the next slot. */
    @Test
    fun distinctImageBacklogIsBoundedAndAnExplicitTapJoinsAndPromotesItsOwner() =
        runTest(dispatcher) {
            val owners = List(16) { index -> async { download(index) } }
            val first = List(4) { fixture.entered.receive() }
            fixture.awaitOwners(16)
            assertEquals(4, fixture.active.get())
            assertTrue(fixture.entered.tryReceive().isFailure)
            val tappedIndex = (0 until 16).last { index -> first.none { it.reference == reference(index) } }
            val tapped =
                async { download(tappedIndex, AttachmentDownloadPriority.Interactive) }
            runCurrent()
            first.first().succeed(bytes(first.first().reference.fileName))
            val next = fixture.entered.receive()
            assertEquals(reference(tappedIndex), next.reference)
            assertEquals(4, fixture.active.get())
            (first.drop(1) + next).forEach { it.succeed(bytes(it.reference.fileName)) }
            repeat(11) {
                val call = fixture.entered.receive()
                call.succeed(bytes(call.reference.fileName))
            }
            owners.awaitAll().forEachIndexed { index, result ->
                assertArrayEquals(bytes(reference(index).fileName), result)
            }
            assertArrayEquals(bytes(reference(tappedIndex).fileName), tapped.await())
            assertEquals(4, fixture.peak.get())
            assertEquals(0, fixture.active.get())
            assertEquals(16, fixture.calls.size)
            assertEquals(
                16,
                fixture.calls
                    .map { it.reference }
                    .distinct()
                    .size,
            )
        }

    /** A delayed native result keeps other slots useful; Android never restarts the native operation. */
    @Test
    fun delayedNativeResultDoesNotBlockHealthySiblingsOrRenewTheOperation() =
        runTest(dispatcher) {
            val delayed = async { download(0) }
            val stalled = fixture.entered.receive()
            val healthy = List(15) { offset -> async { download(offset + 1) } }
            repeat(15) {
                val call = fixture.entered.receive()
                call.succeed(bytes(call.reference.fileName))
            }
            healthy.awaitAll()
            assertFalse(delayed.isCompleted)
            assertEquals(1, fixture.calls.count { it.reference == reference(0) })
            stalled.succeed(bytes(reference(0).fileName))
            assertArrayEquals(bytes(reference(0).fileName), delayed.await())
            assertTrue(fixture.peak.get() <= 4)
        }

    /** Composition disappearance cancels a waiter, not the shared producer used by a returning consumer. */
    @Test
    fun leavingAndReturningWhileLoadingReusesTheProducerAndCompletedPlaintext() =
        runTest(dispatcher) {
            val leaving = async { download(0) }
            val call = fixture.entered.receive()
            leaving.cancelAndJoin()
            val returning = async { download(0) }
            val sourceConsumer =
                async {
                    fixture.state.downloadAttachmentPlaintextSource(
                        request(0),
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                    )
                }
            runCurrent()
            val expected = bytes(reference(0).fileName)
            call.succeed(expected)
            assertArrayEquals(expected, returning.await())
            sourceConsumer.await().use {
                assertArrayEquals(expected, it.toByteArrayWithin(ATTACHMENT_PRESENTATION_MAX_BYTES))
            }
            assertArrayEquals(expected, download(0))
            assertEquals(1, fixture.calls.size)
        }

    /** The extracted request entry retires its UI waiter without cancelling the app's native acquisition. */
    @Test
    fun attachmentPresentationReplacementJoinsTheNativeAcquisitionAfterDisposal() =
        runTest(dispatcher) {
            val request = qualifiedRequest()
            val presentation = attachmentPresentation(request)
            val replacement = attachmentPresentation(request)
            try {
                val observed =
                    presentation.attachmentTransferState(request.messageIdHex, 0, initiallyAvailable = false)
                val departing =
                    presentation.requestAttachmentTransfer(
                        request.messageIdHex,
                        0,
                        reference(0),
                        priority = AttachmentDownloadPriority.Automatic,
                    )
                val nativeCall = fixture.entered.receive()
                assertEquals(AttachmentTransferState.Downloading, observed.value)

                presentation.releaseAttachmentTransferState(request.messageIdHex, 0)
                presentation.dispose()
                runCurrent()
                assertTrue(departing.isCancelled)
                assertFalse(nativeCall.result.isCancelled)
                assertFalse(fixture.cancellationObserved.isCompleted)

                val replacementState =
                    replacement.attachmentTransferState(request.messageIdHex, 0, initiallyAvailable = false)
                val returning =
                    replacement.requestAttachmentTransfer(
                        request.messageIdHex,
                        0,
                        reference(0),
                        priority = AttachmentDownloadPriority.Automatic,
                    )
                runCurrent()
                val expected = bytes(reference(0).fileName)
                nativeCall.succeed(expected)
                assertArrayEquals(expected, returning.await())
                assertEquals(AttachmentTransferState.Available, replacementState.value)
                assertEquals(1, fixture.calls.size)
                assertEquals(1, fixture.automaticDemands.get())
                assertFalse(fixture.cancellationObserved.isCompleted)
            } finally {
                presentation.dispose()
                replacement.dispose()
            }
        }

    /** Uses the shipping owner and existing native fixture without adding a production test seam. */
    private fun attachmentPresentation(request: AttachmentTransferRequest) =
        ConversationAttachmentPresentation(
            appState = fixture.state,
            accountRef = request.accountRef,
            groupIdHex = request.groupIdHex,
            sourceMessageId = { request.sourceMessageIdHex },
        )

    /** A deliberate tap upgrades native demand while retaining the one shared acquisition owner. */
    @Test
    fun interactiveTapJoinsSuspendedAutomaticNativeAcquisition() =
        runTest(dispatcher) {
            val request = qualifiedRequest()
            val automatic =
                async {
                    fixture.state.downloadAttachmentPlaintext(
                        request,
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                        persistInteractiveIntent = false,
                    )
                }
            val nativeCall = fixture.entered.receive()

            val interactive =
                async {
                    fixture.state.downloadAttachmentPlaintext(
                        request,
                        reference(0),
                        AttachmentDownloadPriority.Interactive,
                        persistInteractiveIntent = false,
                    )
                }
            fixture.awaitExplicitDemands(1)
            assertFalse(interactive.isCompleted)

            val expected = bytes(reference(0).fileName)
            nativeCall.succeed(expected)
            assertArrayEquals(expected, automatic.await())
            assertArrayEquals(expected, interactive.await())
            assertEquals(1, fixture.calls.size)
            assertEquals(1, fixture.automaticDemands.get())
            assertEquals(1, fixture.explicitDemands.get())
            assertEquals(0, fixture.retryDemands.get())
        }

    /** Failed priority escalation still joins the healthy automatic owner instead of failing the tap. */
    @Test
    fun failedPromotionDoesNotOverrideSharedAutomaticAcquisition() =
        runTest(dispatcher) {
            val request = qualifiedRequest()
            val automatic =
                async {
                    fixture.state.downloadAttachmentPlaintext(
                        request,
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                        persistInteractiveIntent = false,
                    )
                }
            val nativeCall = fixture.entered.receive()
            fixture.explicitDemandFailure = java.io.IOException("synthetic promotion failure")
            val interactive =
                async {
                    fixture.state.downloadAttachmentPlaintext(
                        request,
                        reference(0),
                        AttachmentDownloadPriority.Interactive,
                        persistInteractiveIntent = false,
                    )
                }
            fixture.awaitExplicitDemands(1)

            val expected = bytes(reference(0).fileName)
            nativeCall.succeed(expected)

            assertArrayEquals(expected, automatic.await())
            assertArrayEquals(expected, interactive.await())
            assertEquals(1, fixture.calls.size)
        }

    /** An explicit stop cancels the Android waiter and separately persists native cancellation. */
    @Test
    fun explicitCancellationStopsSharedNativeAcquisition() =
        runTest(dispatcher) {
            val request = request(0)
            val download = async { runCatching { download(0, AttachmentDownloadPriority.Interactive) } }
            fixture.entered.receive()

            fixture.state.cancelAttachmentDownload(request)
            // Pump Main without skipping the cancellation deadline while real IO is pending.
            runBlocking {
                withTimeout(10_000) {
                    while (!download.isCompleted || !fixture.cancellationObserved.isCompleted) {
                        runCurrent()
                        delay(1)
                    }
                }
            }

            assertTrue(download.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
            fixture.cancellationObserved.await()
            assertEquals(0, fixture.active.get())
            assertNull(fixture.state.cachedMediaPlaintext(request.cacheKey()))
            assertNull(withContext(Dispatchers.IO) { fixture.disk.get(request.cacheKey()) })
        }

    /**
     * A fetch of either priority reads the native snapshot only before its demand and never polls it while the
     * transfer runs. An interactive demand's own admission check reads it once more on each side of its request.
     */
    @Test
    fun fetchReadsTheNativeSnapshotOnceBeforeItsDemand() =
        runTest(dispatcher) {
            val automatic = AttachmentDownloadPriority.Automatic
            assertEquals(listOf(0), demandsAtEachSnapshot(fixture, automatic) { download(0, automatic) })
            val interactive = AttachmentDownloadPriority.Interactive
            assertEquals(listOf(0, 0, 1), demandsAtEachSnapshot(fixture, interactive) { download(1, interactive) })
        }

    /** A production fetch records its request, the native pre-demand snapshot and each later transfer update. */
    @Test
    fun productionFetchRecordsItsRequestAndNativeTransferUpdates() =
        runTest(dispatcher) {
            PerformanceDiagnostics.stop()
            assumeTrue(PerformanceDiagnostics.start().active)
            try {
                val fetched = async { download(0) }
                val call = fixture.entered.receive()
                call.observed.await()
                call.succeed(bytes(call.reference.fileName))
                fetched.await()

                val phases =
                    PerformanceDiagnostics
                        .exportLines()
                        .filter { " op=attachment_fetch " in it }
                        .map { line ->
                            line.substringAfter(" phase=").substringBefore(' ') +
                                line.substringAfter(" attachment_state=", "").let { if (it.isEmpty()) "" else ":$it" }
                        }
                // The pre-demand snapshot and the feed's opening snapshot each report the state they read.
                assertEquals(
                    listOf(
                        "attachment_requested",
                        "attachment_memory_lookup",
                        "attachment_disk_lookup",
                        "attachment_acquisition_start",
                        "attachment_native_snapshot",
                        "attachment_transfer_update:not_requested",
                        "attachment_transfer_update:not_requested",
                        "attachment_native_demand",
                        "attachment_transfer_update:downloading",
                        "attachment_transfer_update:ready",
                        "attachment_plaintext_ready",
                    ),
                    phases,
                )
            } finally {
                PerformanceDiagnostics.stop()
            }
        }

    /** Session teardown stops observing in-flight fetches of either priority without cancelling their native jobs. */
    @Test
    fun sessionTeardownLeavesTheNativeJobRunning() =
        runTest(dispatcher) {
            val automatic = async { runCatching { download(0) } }
            val automaticCall = fixture.entered.receive()
            automaticCall.observed.await()
            val interactive = async { runCatching { download(1, AttachmentDownloadPriority.Interactive) } }
            val interactiveCall = fixture.entered.receive()
            interactiveCall.observed.await()

            fixture.state.downloads.cancelAll()

            listOf(automatic, interactive).forEach {
                assertTrue(it.await().exceptionOrNull() is kotlinx.coroutines.CancellationException)
            }
            assertFalse("teardown cancelled a native job", fixture.cancellationObserved.isCompleted)
        }

    /** Timeout and integrity failures terminate once, leave both caches empty, and allow a later explicit retry. */
    @Test
    fun failedNativeOperationDoesNotPublishOrLoopBeforeAnExplicitRetry() =
        runTest(dispatcher) {
            listOf(
                MarmotKitException.Runtime("request timed out"),
                MarmotKitException.InvalidMediaReference("synthetic integrity failure"),
            ).forEachIndexed { index, failure ->
                val failed = async { runCatching { download(index) } }
                val call = fixture.entered.receive()
                call.observed.await()
                call.fail(failure)
                assertEquals(failure, failed.await().exceptionOrNull())
                runCurrent()
                assertEquals(index + 1, fixture.calls.size)
                assertNull(fixture.state.cachedMediaPlaintext(request(index).cacheKey()))
                assertNull(withContext(Dispatchers.IO) { fixture.disk.get(request(index).cacheKey()) })
                val repeated = runCatching { download(index) }.exceptionOrNull()
                assertTrue(repeated is NativeAttachmentTerminalException)
                assertEquals(index + 1, fixture.calls.size)
            }
            val retry =
                async {
                    fixture.state.requestAttachmentRetry(request(0))
                    download(0, AttachmentDownloadPriority.Interactive)
                }
            val expected = bytes(reference(0).fileName)
            fixture.entered.receive().succeed(expected)
            assertArrayEquals(expected, retry.await())
            assertEquals(3, fixture.calls.size)
            assertEquals(1, fixture.retryDemands.get())
        }

    /** Immediate terminal snapshots and later observation errors remain distinct native outcomes. */
    @Test
    fun immediateAndExternallyCompletedNativeFailuresUseContinuationDelivery() =
        runTest(dispatcher) {
            val immediateFailure = MarmotKitException.Runtime("immediate synthetic failure")
            fixture.onDownload = { it.fail(immediateFailure) }
            val immediate = async { runCatching { download(20) } }
            val immediateCall = fixture.entered.receive()
            assertEquals(reference(20), immediateCall.reference)
            assertEquals(
                dev.ipf.marmotkit.AttachmentTransferStateFfi.FAILED,
                (immediate.await().exceptionOrNull() as NativeAttachmentTerminalException).state,
            )

            fixture.onDownload = {}
            val externalFailure = MarmotKitException.InvalidMediaReference("external synthetic failure")
            val externallyCompleted = async { runCatching { download(21) } }
            val externalCall = fixture.entered.receive()
            externalCall.observed.await()
            externalCall.fail(externalFailure)
            assertSame(externalFailure, externallyCompleted.await().exceptionOrNull())
            assertEquals(0, fixture.active.get())
        }

    /** A cold encrypted index still serves verified bytes without invoking the native boundary. */
    @Test
    fun encryptedDiskHitAndOtherAccountUseTheirOwnDownloadPaths() =
        runTest(dispatcher) {
            val expected = bytes(reference(0).fileName)
            withContext(Dispatchers.IO) { fixture.disk.put(request(0).cacheKey(), expected) }
            fixture.reopenDisk()
            assertArrayEquals(expected, download(0))
            assertEquals(0, fixture.calls.size)
            val other =
                async {
                    fixture.state.downloadAttachmentPlaintext(
                        request(0, "other-synthetic-account"),
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                    )
                }
            val call = fixture.entered.receive()
            assertEquals("other-synthetic-account", call.account)
            assertEquals(MediaDownloadIntegrationFixture.GROUP, call.group)
            call.succeed(byteArrayOf(9))
            assertArrayEquals(byteArrayOf(9), other.await())
            assertArrayEquals(expected, download(0))
        }

    /**
     * A retained image above the caller's budget is rejected before any array is allocated and its lease is deleted,
     * while the verified bytes stay retained for file-backed consumers and explicit reads, without a second transfer.
     */
    @Test
    fun oversizedPlaintextIsRejectedBeforeAllocationAndStaysRetainedForFileConsumers() =
        runTest(dispatcher) {
            val oversized = ByteArray(SMALL_BUDGET_BYTES + 1) { it.toByte() }
            // The failure is captured inside the child so the rejection cannot fail the test scope itself.
            val preview =
                async {
                    runCatching {
                        fixture.state.downloadAttachmentPlaintext(
                            request(0),
                            reference(0),
                            AttachmentDownloadPriority.Automatic,
                            persistInteractiveIntent = false,
                            maxBytes = SMALL_BUDGET_BYTES.toLong(),
                        )
                    }
                }
            val call = fixture.entered.receive()
            call.succeed(oversized)

            val failure = preview.await().exceptionOrNull()
            assertTrue(
                "expected a typed too-large failure, got $failure",
                failure is AttachmentTooLargeToPresentException,
            )
            failure as AttachmentTooLargeToPresentException
            assertEquals(oversized.size.toLong(), failure.declaredBytes)
            assertEquals(SMALL_BUDGET_BYTES.toLong(), failure.limitBytes)
            assertEquals("the oversized body was copied before it was refused", 0, fixture.nativeAssetReads.get())
            assertEquals("the rejected lease was not deleted", emptyList<String>(), leaseFileNames())

            fixture.state
                .downloadAttachmentPlaintextSource(request(0), reference(0), AttachmentDownloadPriority.Automatic)
                .use { source ->
                    assertTrue("a file-backed read did not get a lease", source.leaseFileForTesting()?.isFile == true)
                    assertEquals(oversized.size.toLong(), source.size)
                    assertArrayEquals(oversized, source.toByteArrayWithin(oversized.size.toLong()))
                }
            assertTrue("a file-backed read did not copy the body", fixture.nativeAssetReads.get() > 0)
            assertEquals(emptyList<String>(), leaseFileNames())
            assertEquals(1, fixture.calls.size)
        }

    /**
     * Opening a file card whose body MarmotKit already retains refuses an over-budget read from the declared size
     * alone: no chunk is read, no lease file is written and no transfer starts, while the explicit request is still
     * settled exactly as for any retained source.
     */
    @Test
    fun alreadyRetainedOversizedBodyIsRefusedWithoutCopyingIt() =
        runTest(dispatcher) {
            fixture.retainNatively(0, ByteArray(SMALL_BUDGET_BYTES + 1) { it.toByte() })
            intents().setInteractive(request(0), interactive = true)

            val failure =
                runCatching {
                    fixture.state.downloadAttachmentPlaintext(
                        request(0),
                        reference(0),
                        AttachmentDownloadPriority.Interactive,
                        maxBytes = SMALL_BUDGET_BYTES.toLong(),
                    )
                }.exceptionOrNull()

            assertTrue(
                "expected a typed too-large failure, got $failure",
                failure is AttachmentTooLargeToPresentException,
            )
            failure as AttachmentTooLargeToPresentException
            assertEquals(SMALL_BUDGET_BYTES + 1L, failure.declaredBytes)
            assertEquals(SMALL_BUDGET_BYTES.toLong(), failure.limitBytes)
            assertEquals("the oversized body was copied before it was refused", 0, fixture.nativeAssetReads.get())
            assertEquals(emptyList<String>(), leaseFileNames())
            assertEquals("a retained body started a transfer", 0, fixture.calls.size)
            assertFalse("the explicit request was left pending", fixture.state.hasInteractive(request(0)))
        }

    /** Forwarding a retained body over the forward's cap is refused from its declared size, never copied first. */
    @Test
    fun forwardOfARetainedBodyOverTheCapIsRefusedWithoutCopyingIt() =
        runTest(dispatcher) {
            fixture.retainNatively(0, ByteArray(ConversationController.MEDIA_RETAINED_MAX_BYTES.toInt() + 1))

            val failure =
                runCatching {
                    fixture.state.materializeAttachmentPlaintextIsolated(request(0), reference(0))
                }.exceptionOrNull()

            assertTrue("expected the forward's cap refusal, got $failure", failure is ForwardPayloadTooLargeException)
            assertEquals("the oversized body was copied before it was refused", 0, fixture.nativeAssetReads.get())
            assertEquals(emptyList<String>(), leaseFileNames())
        }

    /** A budgeted native open returns the declared-size refusal, and an unbudgeted one still copies the whole body. */
    @Test
    fun nativeOpenOnlyCopiesWhenTheBodyFitsTheCallersBudget() =
        runTest(dispatcher) {
            val body = ByteArray(SMALL_BUDGET_BYTES + 1) { (it * 5).toByte() }
            fixture.retainNatively(0, body)

            fixture.state.openNativeAttachment(request(0), maxBytes = SMALL_BUDGET_BYTES.toLong()).use { refused ->
                assertTrue("expected a declared-size refusal, got $refused", refused is AttachmentPlaintext.Oversized)
                assertEquals(body.size.toLong(), refused?.size)
            }
            assertEquals(0, fixture.nativeAssetReads.get())
            assertEquals(emptyList<String>(), leaseFileNames())

            fixture.state.openNativeAttachment(request(0), maxBytes = body.size.toLong()).use { fits ->
                assertArrayEquals(body, checkNotNull(fits).toByteArrayWithin(body.size.toLong()))
            }
            fixture.state.openNativeAttachment(request(0)).use { whole ->
                assertTrue(checkNotNull(whole).leaseFileForTesting()?.isFile == true)
            }
            assertEquals(emptyList<String>(), leaseFileNames())
        }

    /** Exactly the caller's budget is still read whole, so the boundary is inclusive. */
    @Test
    fun plaintextExactlyAtTheBudgetIsRead() =
        runTest(dispatcher) {
            val exact = ByteArray(SMALL_BUDGET_BYTES) { (it * 3).toByte() }
            val preview =
                async {
                    fixture.state.downloadAttachmentPlaintext(
                        request(0),
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                        persistInteractiveIntent = false,
                        maxBytes = SMALL_BUDGET_BYTES.toLong(),
                    )
                }
            fixture.entered.receive().succeed(exact)
            assertArrayEquals(exact, preview.await())
            assertEquals(emptyList<String>(), leaseFileNames())
        }

    /** The state's durable intent store, where an explicit download request is recorded. */
    private fun intents(): AttachmentDownloadIntentStore =
        WhiteNoiseAppState::class.java
            .getDeclaredField("attachmentDownloadIntents")
            .apply { isAccessible = true }
            .get(fixture.state) as AttachmentDownloadIntentStore

    /** Names of the native plaintext leases currently on disk, which must be empty between reads. */
    private fun leaseFileNames(): List<String> =
        java.io
            .File(fixture.disk.siblingCacheRoot(), MediaCacheDirs.NATIVE_ATTACHMENT_LEASES)
            .listFiles()
            .orEmpty()
            .map { it.name }

    /** Calls the production path with durable scheduling disabled only for synthetic explicit requests. */
    private suspend fun download(
        index: Int,
        priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Automatic,
    ) = fixture.state.downloadAttachmentPlaintext(
        request(index),
        reference(index),
        priority,
        persistInteractiveIntent = false,
    )

    /** Fetches [index] the way durable background work does: automatic demand that only observes native work. */
    private suspend fun observe(index: Int) =
        fixture.state
            .downloadAttachmentPlaintextSource(
                request(index),
                reference(index),
                AttachmentDownloadPriority.Automatic,
                persistInteractiveIntent = false,
                demandIntent = AttachmentDemandIntent.Observe,
            ).use { }

    /** Distinct bounded payloads catch accidental cross-attachment result reuse. */
    private fun bytes(name: String): ByteArray = ByteArray(64 * 1024) { (name.hashCode() + it).toByte() }

    private companion object {
        /** A small explicit budget keeps the boundary tests fast while exercising the production read path. */
        const val SMALL_BUDGET_BYTES = 4 * 1024
    }
}

/** Runs [fetch] to completion through [fixture] and returns [priority]'s demand count at each native snapshot read. */
private suspend fun TestScope.demandsAtEachSnapshot(
    fixture: MediaDownloadIntegrationFixture,
    priority: AttachmentDownloadPriority,
    fetch: suspend () -> Unit,
): List<Int> {
    val demands =
        if (priority == AttachmentDownloadPriority.Automatic) fixture.automaticDemands else fixture.explicitDemands
    val counts = java.util.concurrent.CopyOnWriteArrayList<Int>()
    fixture.onNativeSnapshot = { counts += demands.get() }
    val fetched = async { fetch() }
    val call = fixture.entered.receive()
    call.observed.await()
    call.succeed(ByteArray(1024) { it.toByte() })
    fetched.await()
    fixture.onNativeSnapshot = {}
    return counts.toList()
}
