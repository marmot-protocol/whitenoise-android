package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #3819: a paused visible download frees its slot, and taps still reach MDK while paused or queuing. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PausedDownloadSlotRegressionTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = MediaDownloadIntegrationFixture()
    }

    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.closeAndDrain(dispatcher)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aPausedVisibleDownloadFreesItsSlotUntilThePauseEnds() =
        runTest(dispatcher) {
            val (visible, held, waiting) = fillSlotsWithWaiting()
            assertTrue("all four slots are held", fixture.entered.tryReceive().isFailure)
            val paused = held.first().apply { pause() }
            val next = awaitEntered()
            assertEquals("the paused download's slot went to the next one", reference(4), next.reference)
            (held.drop(1) + next).forEach { it.succeed(bytes(it.reference.fileName)) }
            paused.succeed(bytes(paused.reference.fileName))
            (visible + waiting).awaitAll().forEachIndexed { index, result ->
                assertArrayEquals(bytes(reference(index).fileName), result)
            }
            assertEquals(5, fixture.calls.size)
        }

    @Test
    fun tappingAPausedDownloadStillAsksMdkForIt() =
        runTest(dispatcher) {
            verifyTapOnPausedDownload(expectTotalCalls = 5)
        }

    @Test
    fun tappingAResumedDownloadQueuingForASlotStillAsksMdkForIt() =
        runTest(dispatcher) {
            verifyTapOnPausedDownload(resumeBeforeTap = true, expectTotalCalls = 5)
        }

    @Test
    fun tappingAResumedDownloadAfterAutomaticDownloadsStopStillAsksMdkForIt() =
        runTest(dispatcher) {
            verifyTapOnPausedDownload(resumeBeforeTap = true, stopAutomaticBeforeTap = true)
        }

    @Test
    fun aDownloadWaitingOutARetryFreesItsSlot() =
        runTest(dispatcher) {
            val (visible, held, waiting) = fillSlotsWithWaiting(waitingAccount = OTHER_ACCOUNT)
            held.forEach { it.pause(AttachmentTransferStateFfi.RETRY_SCHEDULED) }
            val next = awaitEntered()
            assertEquals("a retrying download's slot went to the ready one", reference(4), next.reference)
            next.succeed(bytes(next.reference.fileName))
            held.forEach { it.succeed(bytes(it.reference.fileName)) }
            (visible + waiting).awaitAll().forEachIndexed { index, result ->
                assertArrayEquals(bytes(reference(index).fileName), result)
            }
        }

    private suspend fun TestScope.verifyTapOnPausedDownload(
        resumeBeforeTap: Boolean = false,
        stopAutomaticBeforeTap: Boolean = false,
        expectTotalCalls: Int? = null,
    ) {
        val (visible, held, waiting) = fillSlotsWithWaiting()
        val paused = held.single { it.reference == reference(0) }.apply { pause() }
        val next = awaitEntered()
        if (resumeBeforeTap) {
            paused.resume()
            val key = qualifiedRequest(0).cacheKey()
            awaitGateQueued(key, queued = true)
            if (stopAutomaticBeforeTap) {
                fixture.state.stopAutomaticAttachmentDownloads()
                awaitGateQueued(key, queued = false)
            }
        }
        val tapped = async { download(0, AttachmentDownloadPriority.Interactive) }
        runCurrent()
        fixture.awaitExplicitDemands(1)
        (held - paused + next).forEach { it.succeed(bytes(it.reference.fileName)) }
        paused.succeed(bytes(paused.reference.fileName))
        assertArrayEquals(bytes(reference(0).fileName), tapped.await())
        (visible + waiting).awaitAll()
        if (expectTotalCalls != null) assertEquals(expectTotalCalls, fixture.calls.size)
    }

    private suspend fun TestScope.fillSlotsWithWaiting(
        waitingAccount: String = MediaDownloadIntegrationFixture.ACCOUNT,
    ): Triple<List<Deferred<ByteArray>>, List<MediaDownloadIntegrationFixture.Call>, Deferred<ByteArray>> {
        val visible = (0 until 4).map { index -> async { download(index) } }
        val held = List(4) { fixture.entered.receive() }
        val waiting = async { download(4, account = waitingAccount) }
        runCurrent()
        return Triple(visible, held, waiting)
    }

    private suspend fun awaitEntered() =
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { fixture.entered.receive() }
        }

    private suspend fun awaitGateQueued(
        key: String,
        queued: Boolean,
    ) {
        val gate = fixture.state.downloads.attachmentDownloadGate
        withContext(Dispatchers.Default) {
            withTimeout(5_000L) { while (gate.isQueuedForTest(key) != queued) delay(1) }
        }
    }

    private suspend fun download(
        index: Int,
        priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Automatic,
        account: String = MediaDownloadIntegrationFixture.ACCOUNT,
    ) = fixture.state.downloadAttachmentPlaintext(
        request(index, account),
        reference(index),
        priority,
        persistInteractiveIntent = false,
    )

    private fun bytes(name: String): ByteArray = ByteArray(64 * 1024) { (name.hashCode() + it).toByte() }

    private companion object {
        const val OTHER_ACCOUNT = "synthetic-account-2"
    }
}
