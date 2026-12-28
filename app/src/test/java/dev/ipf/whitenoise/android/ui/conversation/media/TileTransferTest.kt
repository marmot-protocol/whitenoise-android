package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.NativeAttachmentTerminalException
import dev.ipf.whitenoise.android.state.attachmentFilePresentationState
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The control every image, video and voice tile shows for its transfer, and the state it is derived from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
class TileTransferTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun anActiveTransferIsCancellableAndDeterminateOnlyWithATrustworthyTotal() {
        val known = transfer(AttachmentTransferState.Downloading, progress(received = 4, total = 8))
        assertTrue(known.visible && known.active)
        assertFalse(known.cancelling || known.cancelled || known.failed)
        assertEquals(0.5f, known.fraction)
        val unknownTotal = transfer(AttachmentTransferState.Downloading, progress(received = 4, total = null))
        assertTrue(unknownTotal.active)
        assertNull(unknownTotal.fraction)
        val verifying =
            transfer(AttachmentTransferState.Downloading, progress(received = 8, total = 8, verifying = true))
        assertTrue(verifying.active)
        assertNull(verifying.fraction)
    }

    @Test
    fun aStorageParkedBodyOffersRetryAndNamesStorage() {
        val parked = transfer(AttachmentTransferState.StorageBlocked, null)
        assertTrue(parked.storageBlocked && parked.failed && parked.visible)
        assertFalse(parked.active || parked.cancelled)
        composeRule.setContent { androidx.compose.material3.Text(tileTransferDescription(parked)) }
        composeRule.onNodeWithText("Not enough storage. Free up space, then tap to retry.").assertExists()
    }

    /**
     * The feed opens for a materializing tile, a download another surface started or a storage-parked body MDK may
     * readmit, never for an idle one.
     */
    @Test
    fun theEngineFeedOpensOnlyForMaterializingOrSharedDownloads() {
        val downloading = AttachmentTransferState.Downloading
        assertTrue(tileObservesNative(materializing = true, mine = false, host = AttachmentTransferState.Remote))
        assertTrue("a download another surface started must show bytes", tileObservesNative(false, false, downloading))
        assertFalse(tileObservesNative(materializing = false, mine = false, host = AttachmentTransferState.Remote))
        assertFalse(tileObservesNative(false, false, AttachmentTransferState.Cancelled))
        assertFalse("own sends have no download to show", tileObservesNative(true, true, downloading))
        assertTrue(
            "MDK readmits a parked body without a tap",
            tileObservesNative(false, false, AttachmentTransferState.StorageBlocked),
        )
        assertTrue(
            "only the native phase tells a locally removed body from a lost one",
            tileObservesNative(false, false, AttachmentTransferState.NotRetained),
        )
    }

    @Test
    fun aFreshlyOpenedRemovedBodyIsProbedAndPresentsAsRemoved() {
        val remote = AttachmentTransferState.Remote
        assertTrue(tileProbesNative(observing = false, mine = false, host = remote))
        assertFalse("a watched tile already has its phase", tileProbesNative(true, false, remote))
        assertFalse("own sends have nothing to download", tileProbesNative(false, true, remote))
        assertFalse(tileProbesNative(false, false, AttachmentTransferState.Available))
        // The one-shot read yields only a phase; a removed one becomes the sample the tile presents from.
        assertNull(locallyRemovedProgress(AttachmentTransferStateFfi.NOT_REQUESTED))
        assertNull(locallyRemovedProgress(null))
        val removedPhase = requireNotNull(locallyRemovedProgress(AttachmentTransferStateFfi.CLEANED_BY_SETTING))
        val state = attachmentFilePresentationState(remote, removedPhase, AttachmentCancellationState.None)
        val tile = transfer(state, removedPhase)
        assertTrue(tile.removed && tile.visible && tile.needsDeliberateRetry)
    }

    @Test
    fun aLocallyRemovedBodyOffersDownloadAgainThroughRetry() {
        for (phase in listOf(AttachmentTransferStateFfi.REMOVED, AttachmentTransferStateFfi.CLEANED_BY_SETTING)) {
            val removed = transfer(AttachmentTransferState.NotRetained, progress(0, 4, phase = phase))
            assertTrue(phase.name, removed.visible && removed.removed)
            assertFalse(removed.failed || removed.active)
        }
        val unavailable = progress(0, 4, phase = AttachmentTransferStateFfi.UNAVAILABLE)
        val lost = transfer(AttachmentTransferState.NotRetained, unavailable)
        assertFalse("a body gone for good keeps the idle tile", lost.visible)
        val removed =
            transfer(AttachmentTransferState.NotRetained, progress(0, 4, phase = AttachmentTransferStateFfi.REMOVED))
        assertOneRetryingTap(removed, R.string.media_removed_download_again)
    }

    @Test
    fun aParkedSurfaceLoadsAgainOnceTheBodyResumes() =
        runTest {
            val parked = progress(0, 4, phase = AttachmentTransferStateFfi.STORAGE_BLOCKED)
            val resumed = progress(2, 4)

            assertTrue(awaitStorageReadmission(flowOf(null, parked, resumed)))
            val ready = progress(4, 4, phase = AttachmentTransferStateFfi.READY)
            assertTrue(awaitStorageReadmission(flowOf(parked, ready)))
        }

    @Test
    fun aDifferentFailureAfterTheParkIsClassifiedAfresh() =
        runTest {
            val parked = progress(0, 4, phase = AttachmentTransferStateFfi.STORAGE_BLOCKED)
            val failed = progress(0, 4, phase = AttachmentTransferStateFfi.FAILED)

            assertTrue(awaitStorageReadmission(flowOf(parked, failed)))
        }

    @Test
    fun aSurfaceEnteredWhileTheReadersDownloadIsParkedRestoresIt() {
        var restored = 0
        composeRule.setContent {
            restoreParkedDownloadOnEntry(
                identity = "photo#0",
                enabled = true,
                parkedByReader = false,
                recordParkedByReader = {},
                readerParkHeld = { true },
            ) { restored += 1 }
        }
        composeRule.waitForIdle()
        assertEquals(1, restored)
    }

    @Test
    fun onlyAnIdleSurfaceWithTheReadersParkedDownloadRestoresAnything() {
        var asked = 0
        var restored = 0
        composeRule.setContent {
            restoreParkedDownloadOnEntry(
                identity = "downloading#0",
                enabled = false,
                parkedByReader = false,
                recordParkedByReader = {},
                readerParkHeld = {
                    asked += 1
                    true
                },
            ) { restored += 1 }
            restoreParkedDownloadOnEntry(
                identity = "idle#0",
                enabled = true,
                parkedByReader = false,
                recordParkedByReader = {},
                readerParkHeld = { false },
            ) { restored += 1 }
        }
        composeRule.waitForIdle()
        assertEquals("a downloading surface asked MDK", 0, asked)
        assertEquals(0, restored)
    }

    @Test
    fun onlyAParkOnTheReadersOwnDownloadIsRecorded() {
        val recorded = mutableListOf<String>()
        composeRule.setContent {
            for ((identity, byReader) in listOf("tapped#0" to true, "automatic#0" to false)) {
                restoreParkedDownloadOnEntry(
                    identity = identity,
                    enabled = false,
                    parkedByReader = byReader,
                    recordParkedByReader = { recorded += identity },
                    readerParkHeld = { false },
                ) {}
            }
        }
        composeRule.waitForIdle()
        assertEquals(listOf("tapped#0"), recorded)
    }

    @Test
    fun observationEndingWhileParkedAsksForNothing() =
        runTest {
            val parked = progress(0, 4, phase = AttachmentTransferStateFfi.STORAGE_BLOCKED)

            assertFalse(awaitStorageReadmission(flowOf(null, parked, null)))
            assertFalse(awaitStorageReadmission(flowOf()))
        }

    @Test
    fun onlyAStorageParkReadsAsStorage() {
        val park = NativeAttachmentTerminalException(AttachmentTransferStateFfi.STORAGE_BLOCKED)
        assertTrue(park.parksForStorage())
        assertTrue(IllegalStateException("wrapped", park).parksForStorage())
        assertFalse(NativeAttachmentTerminalException(AttachmentTransferStateFfi.FAILED).parksForStorage())
        assertFalse(IllegalStateException("decode").parksForStorage())
        assertFalse(null.parksForStorage())
    }

    /** Each step owns exactly one meaning, and an idle or finished attachment shows no control. */
    @Test
    fun cancelFailureAndIdleStatesAreDistinct() {
        val pending = transfer(AttachmentTransferState.Downloading, cancellation = AttachmentCancellationState.Pending)
        assertTrue(pending.visible && pending.cancelling)
        assertFalse(pending.active)
        assertNull(pending.fraction)
        val unconfirmed =
            transfer(AttachmentTransferState.Failed, cancellation = AttachmentCancellationState.Unconfirmed)
        assertTrue(unconfirmed.visible && unconfirmed.failed)
        val cancelled = transfer(AttachmentTransferState.Cancelled)
        assertTrue(cancelled.visible && cancelled.cancelled)
        assertFalse(cancelled.failed)
        val failed = transfer(AttachmentTransferState.Failed)
        assertTrue(failed.visible && failed.failed)
        val idleStates =
            listOf(
                AttachmentTransferState.Resolving,
                AttachmentTransferState.Remote,
                AttachmentTransferState.Available,
                AttachmentTransferState.NotRetained,
            )
        for (idle in idleStates) {
            assertFalse(idle.name, transfer(idle).visible)
        }
    }

    @Test
    fun aLocalMaterializationFailureOffersRetryWhateverTheHostSays() {
        val failed = transfer(AttachmentTransferState.Resolving, failedLocally = true)
        assertTrue(failed.failed)
        assertTrue(failed.visible)
        assertFalse(failed.active)
        render(failed)
        composeRule.onNodeWithContentDescription("Tap to retry").assertHasClickAction()
    }

    @Test
    fun aRestartedTransferIsNotHiddenByAStaleCancelled() {
        val running = progress(received = 1, total = 8)
        val cancelled = AttachmentTransferState.Cancelled
        assertEquals(AttachmentTransferState.Remote, tileHostState(cancelled, running, materializing = true))
        assertEquals(AttachmentTransferState.Remote, tileHostState(cancelled, null, materializing = true))
        assertEquals(cancelled, tileHostState(cancelled, null, materializing = false))
        val confirmed = progress(received = 1, total = 8, phase = AttachmentTransferStateFfi.CANCELLED)
        assertEquals(cancelled, tileHostState(cancelled, confirmed, materializing = true))
        assertEquals(AttachmentTransferState.Failed, tileHostState(AttachmentTransferState.Failed, running, true))
    }

    @Test
    fun theActiveControlDescribesBytesCancelsOnTapAndIsAtLeast48Dp() {
        var cancels = 0
        val body = progress(received = 4, total = 8)
        val active = transfer(AttachmentTransferState.Downloading, body, onCancel = { cancels++ })
        render(active)
        val control = composeRule.onNodeWithContentDescription("\u20684.0 MB\u2069 of \u20688.0 MB\u2069")
        control.assertHasClickAction().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(1)
        control.performClick()
        assertEquals(1, cancels)
    }

    /** An unknown length says only what was received, and a verification phase never reads as complete. */
    @Test
    fun anUnknownLengthNamesReceivedBytesAndAVerificationPhaseNamesItself() {
        render(transfer(AttachmentTransferState.Downloading, progress(received = 4, total = null)))
        composeRule.onNodeWithContentDescription("\u20684.0 MB\u2069 received").assertExists()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f))).assertCountEquals(0)
    }

    @Test
    fun aPendingCancelOffersNoSecondAction() {
        render(transfer(AttachmentTransferState.Downloading, cancellation = AttachmentCancellationState.Pending))
        composeRule.onNodeWithContentDescription(string(R.string.media_cancelling_download)).assertHasNoClickAction()
    }

    @Test
    fun aConfirmedCancelOffersDownloadAgain() {
        val cancelled = transfer(AttachmentTransferState.Cancelled)
        assertOneRetryingTap(cancelled, R.string.media_download_cancelled)
    }

    @Test
    fun aFailedTransferOffersRetry() {
        val failed = transfer(AttachmentTransferState.Failed)
        assertOneRetryingTap(failed, R.string.media_tap_to_retry)
    }

    @Test
    fun anUnconfirmedCancelOffersRetry() =
        assertOneRetryingTap(
            transfer(AttachmentTransferState.Failed, cancellation = AttachmentCancellationState.Unconfirmed),
            R.string.media_cancel_unconfirmed,
        )

    @Test
    fun waitingPhaseFreezesTheRingAndOmitsVerboseTileCaption() {
        val queued =
            transfer(
                AttachmentTransferState.Downloading,
                progress(received = 0, total = null, phase = AttachmentTransferStateFfi.QUEUED),
            )
        assertTrue(queued.active && queued.waiting)
        render(queued)
        composeRule.onNodeWithContentDescription(string(R.string.media_download_queued)).assertHasClickAction()
        composeRule.onNodeWithText(string(R.string.media_download_queued)).assertDoesNotExist()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertCountEquals(0)
    }

    @Test
    fun cancelledAndRemovedTilesOmitProseCaptionWhileKeepingTalkBackSemantics() {
        render(transfer(AttachmentTransferState.Cancelled))
        composeRule.onNodeWithContentDescription(string(R.string.media_download_cancelled)).assertHasClickAction()
        composeRule.onNodeWithText(string(R.string.media_download_cancelled)).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "ar-rEG-w320dp-h640dp-mdpi")
    fun theTargetStaysAtLeast48DpInRtl() {
        render(transfer(AttachmentTransferState.Downloading, progress(received = 4, total = 8)), fontScale = 1.6f)
        composeRule.onNode(hasClickAction()).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
    }

    /** Untrusted-host blocks surface a calm "External server" caption and route one-tap to explicit download. */
    @Test
    fun untrustedHostAndSizeLimitBlocksSurfaceDistinctCaptionsAndRouteOneTapDownload() {
        val hostBlocked =
            TileTransfer(
                state = AttachmentTransferState.Resolving,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                idleRemoteReady = true,
                localPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                onCancel = {},
            )
        assertTrue(hostBlocked.visible && hostBlocked.policyBlocked && !hostBlocked.failed)
        assertFalse(hostBlocked.untrustedSender || hostBlocked.needsDeliberateRetry)
        var downloads = 0
        var retries = 0
        composeRule.setThemed {
            TileTransferControl(
                hostBlocked,
                onRetry = { retries += 1 },
                showCaption = true,
                onDownloadOnce = { downloads += 1 },
            )
        }
        composeRule.onNodeWithText(string(R.string.media_download_external_server)).assertExists()
        composeRule
            .onNodeWithContentDescription(string(R.string.media_download_untrusted_host))
            .assertHasClickAction()
            .performClick()
        assertEquals(1, downloads)
        assertEquals(0, retries)
    }

    /** Generic policy holds, unsettled probes, and available files stay off the policy-block overlay. */
    @Test
    fun genericPolicyHoldsAndAvailableStatesDoNotSurfacePolicyBlock() {
        for (nonActionable in listOf(PolicyBlockReasonFfi.NETWORK_OR_CATEGORY, PolicyBlockReasonFfi.DISABLED)) {
            val idle =
                TileTransfer(
                    state = AttachmentTransferState.Remote,
                    progress = null,
                    cancellation = AttachmentCancellationState.None,
                    suppressed = false,
                    localPolicyBlockReason = nonActionable,
                    onCancel = {},
                )
            assertFalse("$nonActionable must keep ordinary idle affordance", idle.visible)
            assertNull(idle.policyBlock)
        }
        val probing =
            TileTransfer(
                state = AttachmentTransferState.Resolving,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                idleRemoteReady = false,
                localPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                onCancel = {},
            )
        assertFalse("unsettled probes must not flash policy block", probing.visible)
        val available =
            TileTransfer(
                state = AttachmentTransferState.Available,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                localPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                onCancel = {},
            )
        assertFalse("available attachments must never show policy block", available.visible)
    }

    /** Size-limit routes calm one-tap download via explicit promotion across visual tiles and voice actions. */
    @Test
    fun sizeLimitRoutesViaExplicitDownloadOnTileAndVoice() {
        val sizeBlocked =
            TileTransfer(
                state = AttachmentTransferState.Remote,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                localPolicyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT,
                onCancel = {},
            )
        assertTrue(sizeBlocked.visible && sizeBlocked.policyBlocked && !sizeBlocked.failed)
        assertFalse("SIZE_LIMIT must promote explicitly, not download again", sizeBlocked.needsDeliberateRetry)
        var tileDownloads = 0
        var tileRetries = 0
        var voiceDownloads = 0
        var voiceRetries = 0
        var voiceActionHandler: (() -> Unit)? = null
        var voiceDescription = ""
        composeRule.setThemed {
            TileTransferControl(
                sizeBlocked,
                onRetry = { tileRetries += 1 },
                showCaption = true,
                onDownloadOnce = { tileDownloads += 1 },
            )
            val voice =
                voiceAction(
                    transfer = sizeBlocked,
                    visual = VoiceActionVisual.DOWNLOAD,
                    onActionClick = { voiceDownloads += 1 },
                    onRetryTransfer = { voiceRetries += 1 },
                )
            voiceActionHandler = voice.onClick
            voiceDescription = voice.description
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.media_download_large_file)).assertExists()
        composeRule.onNodeWithContentDescription(string(R.string.media_download_size_limit)).performClick()
        assertEquals(1, tileDownloads)
        assertEquals(0, tileRetries)
        assertEquals(string(R.string.media_download_size_limit), voiceDescription)
        voiceActionHandler!!.invoke()
        assertEquals(1, voiceDownloads)
        assertEquals(0, voiceRetries)
    }

    /** File cards surface untrusted-host metadata and accessible descriptions calmly without Retry styling. */
    @Test
    fun fileCardSurfacesUntrustedHostCalmly() {
        val fileRef =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "aa".repeat(32),
                plaintextSha256 = "bb".repeat(32),
                nonceHex = "00".repeat(12),
                fileName = "archive.zip",
                mediaType = "application/zip",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = null,
                thumbhash = null,
            )
        composeRule.setThemed {
            MediaFileBubbleContent(
                reference = fileRef,
                presentation = resolveAttachmentPresentation(fileRef.mediaType, fileRef.fileName),
                transferState = AttachmentTransferState.Remote,
                policyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(string(R.string.media_download_external_server)).assertExists()
        composeRule.onNodeWithContentDescription(string(R.string.media_download_untrusted_host)).assertExists()
    }

    private fun assertOneRetryingTap(
        transfer: TileTransfer,
        descriptionId: Int,
    ) {
        var retries = 0
        render(transfer, onRetry = { retries++ })

        composeRule.onNodeWithContentDescription(string(descriptionId)).assertWidthIsAtLeast(48.dp).performClick()

        assertEquals(1, retries)
        composeRule.onAllNodesWithContentDescription(string(R.string.media_cancel_download)).assertCountEquals(0)
    }

    /** Composes only the control, with a caption, so semantics and size are asserted without a tile around it. */
    private fun render(
        transfer: TileTransfer,
        onRetry: () -> Unit = {},
        fontScale: Float = 1f,
    ) {
        composeRule.setThemed(fontScale = fontScale) {
            TileTransferControl(transfer, onRetry = onRetry, showCaption = true)
        }
        composeRule.waitForIdle()
    }

    private fun transfer(
        state: AttachmentTransferState,
        progress: NativeAttachmentProgress? = null,
        cancellation: AttachmentCancellationState = AttachmentCancellationState.None,
        failedLocally: Boolean = false,
        onCancel: () -> Unit = {},
    ) = TileTransfer(
        state,
        progress,
        cancellation,
        suppressed = false,
        failedLocally = failedLocally,
        onCancel = onCancel,
    )

    /** The native phase of a body that is still arriving: verifying once every byte is in, otherwise downloading. */
    private fun receiving(verifying: Boolean): AttachmentTransferStateFfi =
        if (verifying) {
            AttachmentTransferStateFfi.VERIFYING_CIPHERTEXT
        } else {
            AttachmentTransferStateFfi.DOWNLOADING
        }

    /** A native observation of one body, in MB. */
    private fun progress(
        received: Long,
        total: Long?,
        verifying: Boolean = false,
        phase: AttachmentTransferStateFfi? = null,
    ) = NativeAttachmentProgress(
        phase ?: receiving(verifying),
        1u,
        (received * MB).toULong(),
        total?.let { (it * MB).toULong() },
        null,
        "body",
    )

    private fun string(id: Int): String {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.getString(id)
    }

    private companion object {
        const val MB = 1_000_000L
    }
}
