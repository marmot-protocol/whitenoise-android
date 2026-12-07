package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
            fixture.awaitExplicitDemands(1)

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

    /** Downloads [index] as a visible bubble does, or as a tap with [priority] Interactive. */
    private suspend fun download(
        index: Int,
        priority: AttachmentDownloadPriority = AttachmentDownloadPriority.Automatic,
    ) = fixture.state.downloadAttachmentPlaintext(
        request(index),
        reference(index),
        priority,
        persistInteractiveIntent = false,
    )

    /** Distinct bounded payloads catch accidental cross-attachment result reuse. */
    private fun bytes(name: String): ByteArray = ByteArray(64 * 1024) { (name.hashCode() + it).toByte() }
}
