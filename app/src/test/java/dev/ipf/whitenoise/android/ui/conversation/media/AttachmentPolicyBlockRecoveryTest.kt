package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.NativeAttachmentTerminalException
import dev.ipf.whitenoise.android.state.NativeTransferOutcome
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.attachmentFilePresentationState
import dev.ipf.whitenoise.android.state.attachmentNativeOutcome
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.promoteActiveAttachmentDownload
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaPng
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * End-to-end and unit regressions for automatic attachment policy-block persistence, idle status recovery, background
 * local availability reconciliation, file-card permission/reference recovery, and race-free interactive promotion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentPolicyBlockRecoveryTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Opens a visible conversation with native permission enforced and image/document auto-download on Wi-Fi. */
    @Before
    fun setUp() {
        fixture =
            MediaDownloadIntegrationFixture(
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = "synthetic-account-id")),
            )
        fixture.enforceNativePermission = true
        controller = fixture.groupController()
        fixture.markConversationVisible()
        fixture.state.runtimeMirrors.trustedFetch.installForTest(
            accountRef = ACCOUNT,
            senderAudience = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
        )
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, true)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.WiFi, true)
    }

    /** Stops the trusted-fetch mirror and releases the fixture. */
    @After
    fun tearDown() {
        fixture.state.runtimeMirrors.trustedFetch
            .stop()
        fixture.close()
    }

    /** An idle tile opened with auto-download OFF surfaces persisted SIZE_LIMIT and recovers via explicit promotion. */
    @Test
    fun idleTileProbesPersistedSizeLimitBlockAndRecoversOnTap() {
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, false)
        fixture.setNativePhase(0, AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.SIZE_LIMIT)
        mountSingleImage()

        val sizeDesc = appString(R.string.media_download_size_limit)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(sizeDesc).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(appString(R.string.media_download_large_file)).assertIsDisplayed()
        assertEquals(0, fixture.automaticDemands.get())

        composeRule.onNodeWithContentDescription(sizeDesc).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle { fixture.calls.single().succeed(pngBytes()) }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(0, fixture.retryDemands.get())
        assertEquals(1, fixture.explicitDemands.get())
    }

    /** Background local bytes + mediaCacheRevision clear a retained policy block and render without a tap. */
    @Test
    fun backgroundLocalAvailabilityClearsRetainedPolicyBlockAndRendersWithoutTap() {
        applyWifiPermission()
        fixture.automaticPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST
        fixture.automaticPolicyBlocks.set(1)
        mountSingleImage()

        val hostDesc = appString(R.string.media_download_untrusted_host)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(hostDesc).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(appString(R.string.media_download_external_server)).assertIsDisplayed()

        composeRule.runOnIdle { fixture.state.cacheMediaPlaintext(request(0).cacheKey(), pngBytes()) }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText(appString(R.string.media_download_external_server)).assertCountEquals(0)
        assertEquals(0, fixture.explicitDemands.get())
    }

    /** Native-only durable completion clears a retained policy block and renders without writing Android L1/L2. */
    @Test
    fun nativeOnlyBackgroundCompletionClearsRetainedPolicyBlockAndRendersWithoutTap() {
        applyWifiPermission()
        fixture.automaticPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST
        fixture.automaticPolicyBlocks.set(1)
        mountSingleImage()

        val hostDesc = appString(R.string.media_download_untrusted_host)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(hostDesc).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(appString(R.string.media_download_external_server)).assertIsDisplayed()

        // Run durable work that closes the MDK-retained lease without touching Android's L1 or L2 plaintext caches.
        fixture.setNativePhase(0, AttachmentTransferStateFfi.NOT_REQUESTED)
        val durableJob =
            fixture.state.mutationsScope.launch(Dispatchers.IO) {
                fixture.state.downloadAttachmentForDurableWork(request(0), AttachmentDownloadPriority.Interactive)
            }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        composeRule.runOnIdle { fixture.calls.single().succeed(pngBytes()) }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            durableJob.isCompleted &&
                composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onAllNodesWithText(appString(R.string.media_download_external_server)).assertCountEquals(0)
    }

    /** Cached idle native outcomes are scoped to the authoritative reference and invalidated on fresh admission. */
    @Test
    fun idleOutcomeCacheScopesToReferenceAndInvalidatesAcrossRefusalChanges() =
        runBlocking {
            val message =
                localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = "aa".repeat(32)))
            controller.timeline = listOf(message)
            fixture.setNativePhase(0, AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_HOST)
            assertEquals(
                PolicyBlockReasonFfi.UNTRUSTED_HOST,
                controller.attachmentNativeOutcome(request(0).messageIdHex, 0, "1:aa")?.policyBlockReason,
            )

            // Same slot with a replacement reference misses the old reference's cached outcome immediately.
            fixture.setNativePhase(0, AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.SIZE_LIMIT)
            assertEquals(
                PolicyBlockReasonFfi.SIZE_LIMIT,
                controller.attachmentNativeOutcome(request(0).messageIdHex, 0, "1:bb")?.policyBlockReason,
            )

            // Superseding via attachmentTransferSlotKey (without epoch) discards stale PAUSED/hold probes cleanly.
            fixture.setNativePhase(0, AttachmentTransferStateFfi.PAUSED, PolicyBlockReasonFfi.NETWORK_OR_CATEGORY)
            assertEquals(
                AttachmentTransferStateFfi.PAUSED,
                controller.attachmentNativeOutcome(request(0).messageIdHex, 0, "1:cc")?.state,
            )
            fixture.setNativePhase(0, AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_HOST)
            controller.attachmentTransfers.supersedeNativeOutcomeRead("${request(0).messageIdHex}#0")
            assertEquals(
                PolicyBlockReasonFfi.UNTRUSTED_HOST,
                controller.attachmentNativeOutcome(request(0).messageIdHex, 0, "1:cc")?.policyBlockReason,
            )
        }

    /** Stale positive local-availability hints must not loop automatic admission back out of Idle after refusal. */
    @Test
    fun stalePositiveLocalHintDoesNotLoopReAdmissionAfterPolicyRefusal() {
        val admission =
            ForegroundImageAdmissionPolicy(
                policy =
                    ImageMaterializationPolicy(
                        cancelledByReader = false,
                        automaticNetworkAllowed = true,
                        policyAllowsMaterialization = true,
                    ),
                appliedAllowingRevision = 1L,
                hasLocalBytes = true,
                tracker = ForegroundImageAdmissionTracker(),
            )
        assertNull(
            "unchanged stale true hint must not re-admit",
            admission.reconcileLocalOrCancelIntent(
                intent = AttachmentMaterializationIntent.Idle,
                failed = false,
                becameLocal = false,
            ),
        )
        assertEquals(
            AttachmentMaterializationIntent.Automatic to true,
            admission.reconcileLocalOrCancelIntent(
                intent = AttachmentMaterializationIntent.Idle,
                failed = false,
                becameLocal = true,
            ),
        )
    }

    /** Mounted file cards recover persisted SIZE_LIMIT via explicit promotion and clear it on a reference swap. */
    @Test
    fun fileCardRecoversPersistedSizeLimitAndClearsOnReferenceSwap() {
        applyWifiPermission()
        fixture.automaticPolicyBlockReason = PolicyBlockReasonFfi.SIZE_LIMIT
        fixture.automaticPolicyBlocks.set(1)
        val initialRef = pdfReference("aa".repeat(32))
        var activeRef by mutableStateOf(initialRef)
        mountFileCard { activeRef }

        val sizeDesc = appString(R.string.media_download_size_limit)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(sizeDesc).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(appString(R.string.media_download_large_file)).assertIsDisplayed()

        // Replacing the reference on the same message slot immediately clears the old reference's retained block.
        fixture.automaticPolicyBlockReason = null
        fixture.setNativePhase(0, AttachmentTransferStateFfi.NOT_REQUESTED)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Document, MediaAutoDownloadNetwork.WiFi, false)
        composeRule.runOnIdle { activeRef = pdfReference("cc".repeat(32)) }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            val nodes = composeRule.onAllNodesWithText(appString(R.string.media_download_large_file))
            nodes.fetchSemanticsNodes().isEmpty()
        }

        // Switching back to the original reference restores its retained block and recovers persisted SIZE_LIMIT.
        fixture.setNativePhase(0, AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.SIZE_LIMIT)
        composeRule.runOnIdle { activeRef = initialRef }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            val nodes = composeRule.onAllNodesWithText(appString(R.string.media_download_large_file))
            nodes.fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(fileAttachmentCardTestTag(request(0).messageIdHex, 0)).performClick()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        assertEquals(0, fixture.retryDemands.get())
        assertEquals(1, fixture.explicitDemands.get())
        composeRule.runOnIdle { fixture.calls.single().succeed(byteArrayOf(1, 2, 3, 4)) }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            val nodes = composeRule.onAllNodesWithText(appString(R.string.media_download_large_file))
            nodes.fetchSemanticsNodes().isEmpty()
        }
    }

    /** A newer allowing permission revision automatically re-admits a refused mounted file card. */
    @Test
    fun fileCardReAdmitsAutomaticallyOnNewerAllowingPermissionRevision() {
        applyWifiPermission()
        fixture.automaticPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST
        fixture.automaticPolicyBlocks.set(1)
        val fileRef = pdfReference("dd".repeat(32))
        mountFileCard { fileRef }

        val hostDesc = appString(R.string.media_download_untrusted_host)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(hostDesc).fetchSemanticsNodes().isNotEmpty()
        }
        fixture.automaticPolicyBlockReason = null
        composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        assertEquals(2, fixture.automaticDemands.get())
    }

    /** Guards NotRetained, non-actionable live holds, interactive suppression, and cancelled tile precedence. */
    @Test
    fun fileAndTilePolicyBlockPrecedenceHolds() {
        val sizeProgress =
            NativeAttachmentProgress(
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                1uL,
                0uL,
                null,
                null,
                "body",
                PolicyBlockReasonFfi.SIZE_LIMIT,
            )
        assertNull(
            "NotRetained file card must never surface policy-block copy",
            effectiveFilePolicyBlock(
                progress = sizeProgress,
                host = AttachmentTransferState.NotRetained,
                untrustedSenderBlocked = true,
                policyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
            ),
        )
        val disabledProgress = sizeProgress.copy(policyBlockReason = PolicyBlockReasonFfi.DISABLED)
        assertNull(
            "explicit non-actionable live hold must supersede an older retained reason",
            effectiveFilePolicyBlock(
                progress = disabledProgress,
                host = AttachmentTransferState.Remote,
                untrustedSenderBlocked = false,
                policyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
            ),
        )
        assertNull(sizeProgress.suppressStalePolicyBlock(interactive = true))
        val downloading = sizeProgress.copy(phase = AttachmentTransferStateFfi.DOWNLOADING, policyBlockReason = null)
        assertEquals(downloading, downloading.suppressStalePolicyBlock(interactive = true))

        val suppressedTile =
            TileTransfer(
                state = AttachmentTransferState.Resolving,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = true,
                untrustedSenderBlocked = true,
                idleRemoteReady = true,
                localPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                onCancel = {},
            )
        assertNull("cancelled/suppressed tile must not show policy-block action", suppressedTile.policyBlock)
        assertFalse(suppressedTile.visible)
    }

    /** Guards idle status projection and rejects late automatic refusals after interactive promotion. */
    @Test
    fun probedTileProgressAndLateAutomaticFailureFencesHold() {
        assertEquals(
            AttachmentTransferStateFfi.CANCELLED,
            probedTileProgress(NativeTransferOutcome(AttachmentTransferStateFfi.CANCELLED))?.phase,
        )
        assertEquals(
            PolicyBlockReasonFfi.UNTRUSTED_HOST,
            probedTileProgress(
                NativeTransferOutcome(AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_HOST),
            )?.policyBlockReason,
        )
        val disabledProbed =
            probedTileProgress(
                NativeTransferOutcome(AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.DISABLED),
            )
        assertEquals(PolicyBlockReasonFfi.DISABLED, disabledProbed?.policyBlockReason)
        val pausedNetworkProbed =
            probedTileProgress(
                NativeTransferOutcome(AttachmentTransferStateFfi.PAUSED, PolicyBlockReasonFfi.NETWORK_OR_CATEGORY),
            )
        assertEquals(AttachmentTransferStateFfi.POLICY_BLOCKED, pausedNetworkProbed?.phase)
        assertEquals(PolicyBlockReasonFfi.NETWORK_OR_CATEGORY, pausedNetworkProbed?.policyBlockReason)
        val idleWithNonActionableProbe =
            TileTransfer(
                state = AttachmentTransferState.Remote,
                progress = pausedNetworkProbed,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                untrustedSenderBlocked = true,
                idleRemoteReady = true,
                localPolicyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                onCancel = {},
            )
        assertNull(
            "non-actionable idle probe must supersede stale fallback labels",
            idleWithNonActionableProbe.policyBlock,
        )
        assertFalse("non-actionable idle probe keeps ordinary idle arrow", idleWithNonActionableProbe.visible)
    }

    /** Guards explicit hard-ceiling presentation, pre-approval refusal markers, and late automatic failure fences. */
    @Test
    fun explicitHardCeilingAndLateAutomaticFailureFencesHold() {
        val explicitHardCeilingProgress =
            NativeAttachmentProgress(
                AttachmentTransferStateFfi.POLICY_BLOCKED,
                0uL,
                0uL,
                null,
                null,
                null,
                PolicyBlockReasonFfi.SIZE_LIMIT,
            )
        assertEquals(
            AttachmentTransferState.Failed,
            attachmentFilePresentationState(
                host = AttachmentTransferState.Failed,
                native = explicitHardCeilingProgress,
                cancellation = AttachmentCancellationState.None,
            ),
        )
        val preApprovalRefusal = AutomaticRefusalMarker(appliedRevision = null)
        assertFalse(preApprovalRefusal.appliedRevision == 1L)
        val firstIntent = attachmentIntentIdentity(controller, 1, "m#0", "aa".repeat(32))
        val secondIntent = attachmentIntentIdentity(controller, 1, "m#0", "bb".repeat(32))
        assertFalse("replacement ciphertext must get a fresh intent identity", firstIntent == secondIntent)

        var recorded: PolicyBlockReasonFfi? = PolicyBlockReasonFfi.SIZE_LIMIT
        var failed = false
        val afterSupersededFailure =
            AttachmentMaterializationIntent.Automatic.afterMaterializationFailure(
                cause =
                    NativeAttachmentTerminalException(
                        AttachmentTransferStateFfi.POLICY_BLOCKED,
                        policyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
                    ),
                onPolicyBlocked = { recorded = it },
                currentIntent = AttachmentMaterializationIntent.Interactive,
            ) { failed = true }
        assertEquals(AttachmentMaterializationIntent.Interactive, afterSupersededFailure)
        assertEquals(PolicyBlockReasonFfi.SIZE_LIMIT, recorded)
        assertFalse("late automatic refusal must not fail a newer interactive tap", failed)
    }

    /** Promoting an active paused acquisition issues explicit demand immediately without waiting for pause release. */
    @Test
    fun promoteActiveAttachmentDownloadIssuesExplicitDemandOnPausedAcquisition() {
        applyWifiPermission()
        val message = localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = "aa".repeat(32)))
        controller.timeline = listOf(message)
        fixture.onDownload = { call -> call.paused = true }
        val activeJob =
            controller.requestAttachmentTransfer(
                request(0).messageIdHex,
                0,
                reference(0),
                priority = dev.ipf.whitenoise.android.state.AttachmentDownloadPriority.Automatic,
            )
        awaitOnMainLooper(WAIT_MILLIS) { fixture.calls.size == 1 && fixture.calls.single().paused }
        controller.promoteActiveAttachmentDownload(request(0).messageIdHex, 0)
        awaitOnMainLooper(WAIT_MILLIS) { fixture.explicitDemands.get() == 1 }
        fixture.calls.single().paused = false
        fixture.calls.single().succeed(pngBytes())
        awaitOnMainLooper(WAIT_MILLIS) { activeJob.isCompleted }
        runBlocking { activeJob.await() }
    }

    /** Promoting an already-interactive acquisition never sends a duplicate explicit demand to MDK. */
    @Test
    fun promoteActiveAttachmentDownloadDoesNotDuplicateExplicitDemandOnInteractiveOwner() {
        val message =
            localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = "aa".repeat(32)))
        controller.timeline = listOf(message)
        val activeJob =
            controller.requestAttachmentTransfer(
                request(0).messageIdHex,
                0,
                reference(0),
                priority = AttachmentDownloadPriority.Interactive,
            )
        awaitOnMainLooper(WAIT_MILLIS) { fixture.calls.size == 1 && fixture.explicitDemands.get() == 1 }
        controller.promoteActiveAttachmentDownload(request(0).messageIdHex, 0)
        // Drain Main/IO work so any spurious promotion would have already run before completing the call.
        awaitOnMainLooper(WAIT_MILLIS) { fixture.state.hasActiveAttachmentAcquisition(request(0).cacheKey()) }
        fixture.calls.single().succeed(pngBytes())
        awaitOnMainLooper(WAIT_MILLIS) { activeJob.isCompleted }
        runBlocking { activeJob.await() }
        assertEquals(1, fixture.explicitDemands.get())
    }

    /** Selects validated Wi-Fi and waits until the native automatic permission applies. */
    private fun applyWifiPermission() {
        val network = fixture.state.network
        network.hasActiveNetworkSnapshot = true
        network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        network.systemSaverRestrictedSnapshot = false
        network.validatedInternetNetworks.update(1L, available = true)
        network.noteUsableValidatedInternetSnapshot()
        val permissions = fixture.state.attachmentPermissionRefresh.permissions
        fixture.state.refreshNativeAttachmentPermissions()
        awaitOnMainLooper(WAIT_MILLIS) { permissions.appliedRevision(ACCOUNT) != null }
    }

    /** Mounts one received single-image bubble for attachment 0. */
    private fun mountSingleImage() {
        val message = localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = "aa".repeat(32)))
        controller.timeline = listOf(message)
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaImageBubble(
                    item = message,
                    reference = reference(0),
                    attachmentIndex = 0,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = {},
                    mine = false,
                )
            }
        }
    }

    /** Mounts one received file card whose reference [refProvider] can swap. */
    private fun mountFileCard(refProvider: () -> MediaAttachmentReferenceFfi) {
        val message = localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = "aa".repeat(32)))
        controller.timeline = listOf(message)
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaFileBubble(
                    messageIdHex = request(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = refProvider(),
                    controller = controller,
                    appState = fixture.state,
                    mine = false,
                    senderKey = "aa".repeat(32),
                    senderDisplayName = "Peer",
                )
            }
        }
    }

    /** A PDF reference for attachment 0 with [ciphertextSha256] as its identity. */
    private fun pdfReference(ciphertextSha256: String) =
        reference(0).copy(
            ciphertextSha256 = ciphertextSha256,
            fileName = "report.pdf",
            mediaType = "application/pdf",
        )

    /** A small decodable PNG. */
    private fun pngBytes() = msgMediaPng { it.eraseColor(0xff286a9a.toInt()) }

    /** Reads an English app string. */
    private fun appString(id: Int): String {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.getString(id)
    }

    private companion object {
        const val WAIT_MILLIS = 5_000L
    }
}
