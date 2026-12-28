package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AttachmentTransferStateFfi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FailedInPlaceDownloadsTest {
    private val request = MediaDownloadIntegrationFixture.request(0)
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var openRequest: AttachmentOpenRequest

    /** Shows the attachment's chat, so a tap arms a durable in-place download for it. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.state.attachmentOpens.setDestination(
            AttachmentOpenDestination(request.accountRef, request.groupIdHex, navigationGeneration = 1L),
        )
        openRequest = checkNotNull(fixture.state.attachmentOpens.openRequest(request))
    }

    /** Releases the fixture's native boundary. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** A hard failure of the reader's own download retires its in-place and interactive intents. */
    @Test
    fun failedReaderDownloadRetiresItsIntents() {
        fixture.state.attachmentOpens.requestDownload(request)
        failInteractively(retryBeforeCleanup = false)
        assertFalse(fixture.state.attachmentOpens.hasDownloadIntent(openRequest))
        assertFalse(fixture.state.hasInteractive(request))
    }

    /** A Retry accepted after the owner failed, but before its waiter cleans up, keeps the intents it armed. */
    @Test
    fun retryAcceptedBeforeTheFailedWaiterCleansUpKeepsItsIntents() {
        fixture.state.attachmentOpens.requestDownload(request)
        failInteractively(retryBeforeCleanup = true)
        assertTrue(fixture.state.attachmentOpens.hasDownloadIntent(openRequest))
        assertTrue(fixture.state.hasInteractive(request))
    }

    /** A tile tap that only re-arms the interactive demand in the gap keeps it, though it opened no in-place intent. */
    @Test
    fun interactiveTapInTheGapKeepsItsDemand() {
        fixture.state.attachmentOpens.requestDownload(request)
        failInteractively(retryBeforeCleanup = false) {
            fixture.state.enqueueAttachmentDownload(request, AttachmentDownloadPriority.Interactive)
        }
        assertTrue(fixture.state.hasInteractive(request))
    }

    /** Runs one interactive acquisition whose owner fails with MDK's `FAILED`, with optional taps in the gap. */
    private fun failInteractively(
        retryBeforeCleanup: Boolean,
        inGap: () -> Unit = {},
    ) {
        runBlocking {
            runCatching {
                fixture.state.retiringFailedInPlaceDownload(
                    request,
                    priority = { AttachmentDownloadPriority.Interactive },
                    persistInteractiveIntent = true,
                ) { markOwnerFailed ->
                    markOwnerFailed()
                    if (retryBeforeCleanup) fixture.state.attachmentOpens.requestDownload(request)
                    inGap()
                    throw NativeAttachmentTerminalException(AttachmentTransferStateFfi.FAILED)
                }
            }
        }
    }
}
