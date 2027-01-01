package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi.NOT_REQUESTED
import dev.ipf.marmotkit.AttachmentTransferStateFfi.POLICY_BLOCKED
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tap on an attachment whose automatic download is already under way, queued or running, asks MDK for it
 * explicitly (#4901). An automatic request can be refused by policy or paused; an explicit one is not.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AttachmentDownloadEscalationTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Installs a deterministic main dispatcher and a private encrypted test cache. */
    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = MediaDownloadIntegrationFixture()
    }

    /** Receipt can own a video by the time batch cache checks return, even after its network permission is revoked. */
    @Test
    fun galleryBatchLeavesTheAutomaticOwnerAloneAfterItsCacheMiss() =
        runTest(dispatcher) {
            val afterProbe = CompletableDeferred<Unit>()
            val allowAdmission = CompletableDeferred<Unit>()
            val batch =
                async {
                    runCatching {
                        fixture.state
                            .downloadAttachmentPlaintextSource(
                                request(0),
                                reference(0),
                                persistInteractiveIntent = false,
                                demandIntent = AttachmentDemandIntent.BatchJoin,
                                readBudget = 0L,
                                onCacheMiss = {
                                    afterProbe.complete(Unit)
                                    allowAdmission.await()
                                },
                                allowNativeDemand = { false },
                            ).close()
                    }.exceptionOrNull()
                }

            afterProbe.await()
            val receipt = async { download(0) }
            val transfer = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
            allowAdmission.complete(Unit)
            val skipped = withContext(Dispatchers.Default) { withTimeoutOrNull(5_000L) { batch.await() } }

            assertEquals(0, fixture.explicitDemands.get())
            assertTrue(
                "the batch must leave the occupied slot immediately",
                skipped is AttachmentAcquisitionAlreadyOwnedException,
            )
            assertFalse("the original transfer stays active", receipt.isCompleted)
            transfer.succeed(bytes(reference(0).fileName))
            assertArrayEquals(bytes(reference(0).fileName), receipt.await())
        }

    /** A receipt that joined a queued gallery slot can take its own permit after that gallery stops. */
    @Test
    fun automaticReceiptReacquiresWhenTheQueuedGalleryOwnerStops() =
        runTest(dispatcher) {
            val occupants = (1..4).map { index -> async { download(index) } }
            val occupying = List(4) { fixture.entered.receive() }
            val allowed = AtomicBoolean(true)
            val batch =
                async {
                    runCatching {
                        fixture.state
                            .downloadAttachmentPlaintextSource(
                                request(0),
                                reference(0),
                                persistInteractiveIntent = false,
                                demandIntent = AttachmentDemandIntent.BatchJoin,
                                readBudget = 0L,
                                allowNativeDemand = allowed::get,
                            ).close()
                    }.exceptionOrNull()
                }
            val gate = fixture.state.downloads.attachmentDownloadGate
            withContext(Dispatchers.IO) {
                withTimeout(5_000L) { while (!gate.isQueuedForTest(request(0).cacheKey())) delay(1) }
            }
            val joined = AtomicInteger()
            val receipt = async { download(0, misses = joined) }
            withContext(Dispatchers.IO) { withTimeout(5_000L) { while (joined.get() == 0) delay(1) } }
            runCurrent()
            assertFalse("receipt is waiting for the same queued slot", receipt.isCompleted)
            allowed.set(false)
            occupying.first().succeed(bytes(occupying.first().reference.fileName))

            assertTrue(batch.await() is NativeBatchAdmissionRevokedException)
            val reacquired = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
            assertEquals(reference(0), reacquired.reference)
            assertEquals(5, fixture.automaticDemands.get())
            assertEquals(0, fixture.explicitDemands.get())
            val expected = bytes(reference(0).fileName)
            reacquired.succeed(expected)
            occupying.drop(1).forEach { it.succeed(bytes(it.reference.fileName)) }
            assertArrayEquals(expected, receipt.await())
            occupants.awaitAll()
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

    /**
     * A tap on an automatic download still queuing for a slot asks MDK for it explicitly once it gets one, instead of
     * running the automatic request it queued with.
     */
    @Test
    fun tappingAQueuedAutomaticDownloadAsksMdkForItOnceItGetsASlot() =
        runTest(dispatcher) {
            val visible = (0 until 4).map { index -> async { download(index) } }
            val held = List(4) { fixture.entered.receive() }
            val queued = async { download(4) }
            fixture.awaitOwners(5)
            runCurrent()
            val tapped = async { download(4, AttachmentDownloadPriority.Interactive) }
            runCurrent()
            assertEquals("the tapped download is still queued", 0, fixture.explicitDemands.get())

            held.first().succeed(bytes(held.first().reference.fileName))
            val admitted = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
            // The tap's own promotion asks again, harmlessly, when it reaches the owner after the slot was granted.
            withContext(Dispatchers.IO) {
                withTimeout(10_000L) { while (fixture.explicitDemands.get() < 1) delay(1) }
            }

            assertEquals(reference(4), admitted.reference)
            assertEquals("only the four that never queued asked automatically", 4, fixture.automaticDemands.get())
            (held.drop(1) + admitted).forEach { it.succeed(bytes(it.reference.fileName)) }
            assertArrayEquals(bytes(reference(4).fileName), tapped.await())
            (visible + queued).awaitAll()
        }

    /**
     * A file bubble tapped while its automatic download runs joins that transfer, and the tap still asks MDK for it
     * explicitly instead of only waiting on the automatic request.
     */
    @Test
    fun tappingAFileBubbleDuringItsAutomaticDownloadAsksMdkForIt() =
        runTest(dispatcher) {
            val request = qualifiedRequest()
            val presentation =
                ConversationAttachmentPresentation(
                    appState = fixture.state,
                    accountRef = request.accountRef,
                    groupIdHex = request.groupIdHex,
                    sourceMessageId = { request.sourceMessageIdHex },
                )
            try {
                val automatic =
                    presentation.requestAttachmentTransfer(
                        request.messageIdHex,
                        0,
                        reference(0),
                        priority = AttachmentDownloadPriority.Automatic,
                    )
                val running = fixture.entered.receive()

                val tapped = presentation.requestAttachmentTransfer(request.messageIdHex, 0, reference(0))
                runCurrent()
                fixture.awaitExplicitDemands(1)

                running.succeed(bytes(reference(0).fileName))
                assertArrayEquals(bytes(reference(0).fileName), tapped.await())
                assertArrayEquals(bytes(reference(0).fileName), automatic.await())
                assertEquals("one transfer served both requests", 1, fixture.calls.size)
            } finally {
                presentation.dispose()
            }
        }

    /**
     * A file bubble tapped while its automatic transfer is still probing the caches, before it has asked for any
     * download, joins that transfer, and the transfer then acquires as the tap's own, asking MDK explicitly.
     */
    @Test
    fun tappingAFileBubbleWhileItsTransferProbesTheCachesAsksMdkForIt() =
        runTest(dispatcher) {
            val request = qualifiedRequest()
            val probing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.onLocalAssetProbe = {
                probing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val presentation =
                ConversationAttachmentPresentation(
                    appState = fixture.state,
                    accountRef = request.accountRef,
                    groupIdHex = request.groupIdHex,
                    sourceMessageId = { request.sourceMessageIdHex },
                )
            try {
                val automatic =
                    presentation.requestAttachmentTransfer(
                        request.messageIdHex,
                        0,
                        reference(0),
                        priority = AttachmentDownloadPriority.Automatic,
                    )
                runCurrent()
                withContext(Dispatchers.IO) { probing.await(5, TimeUnit.SECONDS) }

                val tapped = presentation.requestAttachmentTransfer(request.messageIdHex, 0, reference(0))
                fixture.onLocalAssetProbe = {}
                release.countDown()
                val running = fixture.entered.receive()
                fixture.awaitExplicitDemands(1)

                assertEquals("the tapped transfer never asked automatically", 0, fixture.automaticDemands.get())
                running.succeed(bytes(reference(0).fileName))
                assertArrayEquals(bytes(reference(0).fileName), tapped.await())
                assertArrayEquals(bytes(reference(0).fileName), automatic.await())
            } finally {
                release.countDown()
                presentation.dispose()
            }
        }

    /**
     * A Cancel made while a tap's explicit request is still reaching MDK waits for that request, then cancels the
     * download it started, so a confirmed Cancel is never followed by that download (#4901).
     */
    @Test
    fun cancellingWhileATapsRequestReachesMdkCancelsTheDownloadItStarts() =
        runTest(dispatcher) {
            val inDemand = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.onExplicitDemand = {
                inDemand.countDown()
                release.await()
            }
            try {
                val tapped = async { runCatching { download(0, AttachmentDownloadPriority.Interactive) } }
                val demandStarted = withContext(Dispatchers.IO) { inDemand.await(5, TimeUnit.SECONDS) }
                assertTrue("the explicit request reached MDK", demandStarted)

                val cancelReads = AtomicInteger()
                fixture.onNativeSnapshot = { cancelReads.incrementAndGet() }
                fixture.state.cancelAttachmentDownload(qualifiedRequest(0))
                runCurrent()
                // A Cancel that does not wait reads MDK within this time; one that waits reads nothing until release.
                withContext(Dispatchers.Default) { delay(CANCEL_READ_WINDOW_MILLIS) }
                runCurrent()
                assertEquals("Cancel reads nothing from MDK while the request is held", 0, cancelReads.get())
                assertFalse("native cancellation waits for the request", fixture.cancellationObserved.isCompleted)
                fixture.onNativeSnapshot = {}

                fixture.onExplicitDemand = {}
                // Cancel's bounded wait runs on the test clock, which jumps ahead whenever this scheduler is idle, even
                // while MDK answers on a real thread. Keeping one task always runnable holds the clock still, so the
                // native cancel lands before its bound instead of racing it.
                val clock = backgroundScope.launch { while (isActive) yield() }
                try {
                    release.countDown()
                    withContext(Dispatchers.Default) {
                        withTimeout(5_000L) { fixture.cancellationObserved.await() }
                    }
                } finally {
                    clock.cancel()
                }
                val started = fixture.calls.single()
                assertTrue("the download the request started was cancelled", started.result.isCancelled)
                tapped.await()
            } finally {
                release.countDown()
            }
        }

    /**
     * A Cancel made while a direct request still probes the caches ends that request: once the probe misses, it never
     * asks MDK for the download, and a fresh request afterwards still downloads (#4901).
     */
    @Test
    fun aCancelWhileARequestProbesTheCachesEndsIt() =
        runTest(dispatcher) {
            val probing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.onLocalAssetProbe = {
                probing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            try {
                val direct = async { runCatching { download(0, AttachmentDownloadPriority.Interactive) } }
                runCurrent()
                withContext(Dispatchers.IO) { probing.await(5, TimeUnit.SECONDS) }
                fixture.onLocalAssetProbe = {}
                fixture.state.cancelAttachmentDownload(qualifiedRequest(0))
                runCurrent()
                release.countDown()
                val outcome = withContext(Dispatchers.Default) { withTimeoutOrNull(5_000L) { direct.await() } }

                assertEquals("the cancelled request asks MDK for nothing", 0, fixture.explicitDemands.get())
                val failure = outcome?.exceptionOrNull()
                assertTrue("ended as cancelled: $failure", failure is AttachmentTransferCancelledByUserException)
                val fresh = async { download(0, AttachmentDownloadPriority.Interactive) }
                val running = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
                running.succeed(bytes(reference(0).fileName))
                assertArrayEquals(bytes(reference(0).fileName), fresh.await())
            } finally {
                release.countDown()
            }
        }

    /**
     * A request a Cancel superseded while it probed the caches leaves no shared download behind. With every slot busy,
     * a fresh request for the same attachment gets its own download once a slot frees, instead of joining one that
     * ends cancelled with the old request (#4901).
     */
    @Test
    fun aCancelledRequestLeavesNoQueuedDownloadForAFreshOne() =
        runTest(dispatcher) {
            (1..4).forEach { index -> async { download(index, AttachmentDownloadPriority.Interactive) } }
            val busy =
                List(4) { withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } } }
            val probing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.onLocalAssetProbe = {
                probing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            try {
                val stale = async { runCatching { download(0, AttachmentDownloadPriority.Interactive) } }
                runCurrent()
                withContext(Dispatchers.IO) { probing.await(5, TimeUnit.SECONDS) }
                fixture.onLocalAssetProbe = {}
                fixture.state.cancelAttachmentDownload(qualifiedRequest(0))
                runCurrent()
                release.countDown()
                val key = qualifiedRequest(0).cacheKey()
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) {
                        while (!stale.isCompleted && !fixture.state.hasActiveAttachmentAcquisition(key)) delay(5)
                    }
                }

                val fresh = async { download(0, AttachmentDownloadPriority.Interactive) }
                runCurrent()
                busy.first().succeed(bytes(reference(1).fileName))
                val running = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
                running.succeed(bytes(reference(0).fileName))

                assertArrayEquals(bytes(reference(0).fileName), fresh.await())
                val failure = stale.await().exceptionOrNull()
                assertTrue("ended as cancelled: $failure", failure is AttachmentTransferCancelledByUserException)
            } finally {
                release.countDown()
                busy.drop(1).forEach { it.succeed(bytes("busy")) }
            }
        }

    /**
     * A request a Cancel superseded while it probed the caches changes nothing it meets afterwards: it neither queues
     * its caller's durable work again nor makes the fresh automatic download queued since its own, so that one still
     * asks MDK automatically and stays subject to the automatic policy (#4901).
     */
    @Test
    fun aCancelledRequestNeitherEscalatesNorRequeuesAFreshDownload() =
        runTest(dispatcher) {
            (1..4).forEach { index -> async { download(index) } }
            val busy =
                List(4) { withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } } }
            val probing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.onLocalAssetProbe = {
                probing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val misses = AtomicInteger()
            try {
                val stale = async { runCatching { download(0, AttachmentDownloadPriority.Interactive, misses) } }
                runCurrent()
                withContext(Dispatchers.IO) { probing.await(5, TimeUnit.SECONDS) }
                fixture.onLocalAssetProbe = {}
                fixture.state.cancelAttachmentDownload(qualifiedRequest(0))
                fixture.state.attachmentDownloadIntents.restoreAutomatic(qualifiedRequest(0))
                val fresh = async { download(0) }
                val key = qualifiedRequest(0).cacheKey()
                withContext(Dispatchers.Default) {
                    withTimeout(5_000L) { while (!fixture.state.hasActiveAttachmentAcquisition(key)) delay(5) }
                }
                release.countDown()
                val outcome = withContext(Dispatchers.Default) { withTimeout(5_000L) { stale.await() } }
                val failure = outcome.exceptionOrNull()

                assertTrue("ended as cancelled: $failure", failure is AttachmentTransferCancelledByUserException)
                assertEquals("the stale request queues no durable work", 0, misses.get())
                assertFalse("the fresh download stays automatic", fixture.state.downloads.acquisitionEscalated(key))
                busy.first().succeed(bytes("busy"))
                val running = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
                running.succeed(bytes(reference(0).fileName))
                assertArrayEquals(bytes(reference(0).fileName), fresh.await())
                assertEquals("nothing asked MDK explicitly", 0, fixture.explicitDemands.get())
            } finally {
                release.countDown()
                busy.drop(1).forEach { it.succeed(bytes("busy")) }
            }
        }

    /**
     * A file bubble tapped while MDK is refusing its automatic download by policy still downloads: once the automatic
     * request is refused, the tap asks MDK itself, explicitly, instead of taking the refusal (#4901).
     */
    @Test
    fun aTapOnADownloadMdkRefusesAutomaticallyStillDownloadsIt() = tapRecoversAutomaticRefusal(POLICY_BLOCKED)

    /** Likewise for an automatic request MDK never admitted, which ends without any transfer update (#4901). */
    @Test
    fun aTapOnADownloadMdkNeverAdmittedAutomaticallyStillDownloadsIt() = tapRecoversAutomaticRefusal(NOT_REQUESTED)

    /** Taps a file bubble while MDK refuses its automatic request as [refusal], and requires the tap to download it. */
    private fun tapRecoversAutomaticRefusal(refusal: AttachmentTransferStateFfi) =
        runTest(dispatcher) {
            val request = qualifiedRequest()
            val refusing = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.automaticRefusal = refusal
            fixture.automaticPolicyBlocks.set(1)
            fixture.onAutomaticPolicyBlock = {
                refusing.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val presentation =
                ConversationAttachmentPresentation(
                    appState = fixture.state,
                    accountRef = request.accountRef,
                    groupIdHex = request.groupIdHex,
                    sourceMessageId = { request.sourceMessageIdHex },
                )
            try {
                val automatic =
                    presentation.requestAttachmentTransfer(
                        request.messageIdHex,
                        0,
                        reference(0),
                        priority = AttachmentDownloadPriority.Automatic,
                    )
                runCurrent()
                withContext(Dispatchers.IO) { refusing.await(5, TimeUnit.SECONDS) }

                val tapped = presentation.requestAttachmentTransfer(request.messageIdHex, 0, reference(0))
                runCurrent()
                fixture.onAutomaticPolicyBlock = {}
                release.countDown()
                val running = withContext(Dispatchers.Default) { withTimeout(5_000L) { fixture.entered.receive() } }
                running.succeed(bytes(reference(0).fileName))

                assertArrayEquals(bytes(reference(0).fileName), tapped.await())
                assertArrayEquals(bytes(reference(0).fileName), automatic.await())
                assertTrue("the tap asked MDK explicitly", fixture.explicitDemands.get() >= 1)
            } finally {
                release.countDown()
                presentation.dispose()
            }
        }

    /** Downloads [index] as a visible bubble does, or as a tap with [priority] Interactive, counting its [misses]. */
    private suspend fun download(
        index: Int,
        priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Automatic,
        misses: AtomicInteger = AtomicInteger(),
    ) = fixture.state.downloadAttachmentPlaintext(
        request(index),
        reference(index),
        priority,
        persistInteractiveIntent = false,
        onCacheMiss = { misses.incrementAndGet() },
    )

    /** Distinct bounded payloads catch accidental cross-attachment result reuse. */
    private fun bytes(name: String): ByteArray = ByteArray(64 * 1024) { (name.hashCode() + it).toByte() }

    private companion object {
        /** Real time a Cancel that does not wait has to read MDK while the test holds the tap's request. */
        const val CANCEL_READ_WINDOW_MILLIS = 300L
    }
}
