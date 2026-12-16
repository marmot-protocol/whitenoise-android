package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCancellationState
import dev.ipf.whitenoise.android.state.AttachmentTransferState
import dev.ipf.whitenoise.android.state.AutomaticAttachmentHold
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.NativeAttachmentProgress
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticAttachmentHoldForMessage
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Covers untrusted-sender blocked placeholders across image, video, voice, and document paths (#3375):
 * blocked automatic attachments stay calm with an explicit "Download once" action instead of error styling,
 * and already-local files remain available.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentUntrustedPlaceholderTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun string(id: Int): String {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return context.getString(id)
    }

    /** Native `POLICY_BLOCKED` + `UNTRUSTED_SENDER` renders a calm "Download once" tile, never a failed tile. */
    @Test
    fun imageAndVideoTileShowsCalmDownloadOncePlaceholderForUntrustedSender() {
        val progress =
            NativeAttachmentProgress(
                phase = AttachmentTransferStateFfi.POLICY_BLOCKED,
                attempt = 1uL,
                received = 0uL,
                total = 4096uL,
                retryAt = null,
                reference = "body",
                policyBlockReason = PolicyBlockReasonFfi.UNTRUSTED_SENDER,
            )
        var downloadOnceCount = 0
        var retryCount = 0
        val tile =
            TileTransfer(
                state = AttachmentTransferState.Remote,
                progress = progress,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                failedLocally = false,
                onCancel = {},
            )
        assertTrue(tile.visible)
        assertTrue(tile.untrustedSender)
        assertFalse(tile.failed)
        assertFalse(tile.active)

        composeRule.setThemed {
            TileTransferControl(
                tile,
                onRetry = { retryCount += 1 },
                showCaption = true,
                onDownloadOnce = { downloadOnceCount += 1 },
            )
        }
        val desc = string(R.string.media_download_untrusted_sender)
        composeRule.onNodeWithContentDescription(desc).assertHasClickAction().performClick()
        assertEquals(1, downloadOnceCount)
        assertEquals(0, retryCount)
    }

    /** Cold idle `Resolving` tiles show "Download once" only once local probes settle without local bytes. */
    @Test
    fun coldIdleResolvingTileShowsDownloadOnceOnlyAfterLocalProbesSettle() {
        val probing =
            TileTransfer(
                state = AttachmentTransferState.Resolving,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                untrustedSenderBlocked = true,
                idleRemoteReady = false,
                onCancel = {},
            )
        assertFalse(probing.untrustedSender)
        assertFalse(probing.visible)

        val settled =
            TileTransfer(
                state = AttachmentTransferState.Resolving,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                untrustedSenderBlocked = true,
                idleRemoteReady = true,
                onCancel = {},
            )
        assertTrue(settled.visible && settled.untrustedSender)
        assertFalse(settled.failed)
        composeRule.setContent { Text(tileTransferDescription(settled)) }
        composeRule.onNodeWithText(string(R.string.media_download_untrusted_sender)).assertExists()
    }

    /** Voice notes blocked by sender trust keep secondary container color (not error) and offer "Download once". */
    @Test
    fun voiceActionUsesCalmSecondaryContainerAndDownloadOnceClickLabel() {
        val tile =
            TileTransfer(
                state = AttachmentTransferState.Remote,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                failedLocally = false,
                onCancel = {},
                untrustedSenderBlocked = true,
            )
        val visual =
            voiceActionVisual(
                loading = false,
                failed = false,
                startDownload = false,
                localFileAvailable = false,
                isPlaying = false,
            )
        assertEquals(VoiceActionVisual.DOWNLOAD, visual)

        var resolvedContainer = Color.Unspecified
        var expectedSecondary = Color.Unspecified
        var resolvedClickLabel: String? = null
        var resolvedDescription = ""
        var actionClicks = 0
        var retryClicks = 0
        var clickHandler: (() -> Unit)? = null
        composeRule.setThemed {
            expectedSecondary = MaterialTheme.colorScheme.secondaryContainer
            val action =
                voiceAction(
                    transfer = tile,
                    visual = visual,
                    onActionClick = { actionClicks += 1 },
                    onRetryTransfer = { retryClicks += 1 },
                )
            resolvedContainer = voiceActionContainerColor(action, visual)
            resolvedClickLabel = action.clickLabel
            resolvedDescription = action.description
            clickHandler = action.onClick
        }
        composeRule.waitForIdle()
        assertEquals(expectedSecondary, resolvedContainer)
        assertEquals(string(R.string.media_download_once), resolvedClickLabel)
        assertEquals(string(R.string.media_download_untrusted_sender), resolvedDescription)
        // Download once routes to ordinary interactive download, never deliberate retry (preserves quarantine).
        clickHandler!!.invoke()
        assertEquals(1, actionClicks)
        assertEquals(0, retryClicks)
    }

    /** Document bubbles show "Download once" when blocked by sender trust, and keep already-local files available. */
    @Test
    fun documentBubbleShowsDownloadOnceAndKeepsLocalFilesAvailable() {
        val reference =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "aa".repeat(32),
                plaintextSha256 = "bb".repeat(32),
                nonceHex = "00".repeat(12),
                fileName = "report.pdf",
                mediaType = "application/pdf",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = null,
                thumbhash = null,
            )
        val presentation = resolveAttachmentPresentation(reference.mediaType, reference.fileName)
        composeRule.setThemed {
            MediaFileBubbleContent(
                reference = reference,
                presentation = presentation,
                transferState = AttachmentTransferState.Remote,
                untrustedSenderBlocked = true,
            )
        }
        composeRule.onNodeWithText(string(R.string.media_download_once)).assertExists()
        composeRule.onNodeWithText(string(R.string.media_tap_to_retry)).assertDoesNotExist()

        // Already-local files stay available even when sender is untrusted.
        val availableTile =
            TileTransfer(
                state = AttachmentTransferState.Available,
                progress = null,
                cancellation = AttachmentCancellationState.None,
                suppressed = false,
                failedLocally = false,
                onCancel = {},
                untrustedSenderBlocked = true,
            )
        assertFalse(availableTile.visible)
        assertFalse(availableTile.untrustedSender)
    }

    /**
     * Encrypted attachment policy blocks untrusted senders while exempting trusted/self, whereas remote GIFs /
     * JPEG link previews (`automaticAttachmentDownloadsPaused`) and explicit video exports remain unaffected.
     */
    @Test
    fun encryptedAttachmentPolicySeparatesTrustFromRemotePreviewsAndExplicitExports() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("untrusted-placeholder-test", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val selfHex = "11".repeat(32)
        val trustedHex = "aa".repeat(32)
        val untrustedHex = "bb".repeat(32)
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account("account-a", selfHex)),
                activeAccountRef = "account-a",
                preferences = prefs,
            )
        try {
            appState.runtimeMirrors.blocks.install(
                dev.ipf.marmotkit.BlockListSnapshotFfi(0uL, emptyList()),
                accountRef = "account-a",
            )
            appState.runtimeMirrors.trustedFetch.installForTest(
                accountRef = "account-a",
                senderAudience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
                trustedSenders = setOf(trustedHex),
            )
            val initialGroup =
                dev.ipf.whitenoise.android.state
                    .testGroupMutationResult(listOf(selfHex, trustedHex, untrustedHex), emptyList())
                    .details
                    .group
                    .copy(groupIdHex = "01".repeat(16), pendingConfirmation = false)
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = initialGroup,
                )
            // Encrypted message attachments honor trusted-people restriction.
            assertTrue(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = untrustedHex))
            assertFalse(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = trustedHex))
            assertFalse(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = selfHex))
            // Remote GIFs / inline JPEG link previews keep their own settings.
            assertFalse(controller.automaticAttachmentDownloadsPaused(senderPubkeyHex = untrustedHex))
            // Automatic attachment hold blocks untrusted senders; explicit video export excludes trust hold.
            assertEquals(
                AutomaticAttachmentHold.UntrustedSender,
                controller.automaticAttachmentHoldForMessage("msg-1", senderPubkeyHex = untrustedHex),
            )
            assertEquals(
                null,
                controller.automaticAttachmentHoldForMessage(
                    "msg-1",
                    senderPubkeyHex = untrustedHex,
                    includeTrustedSenderPolicy = false,
                ),
            )
            assertAccountMismatchFailsClosed(appState, controller, selfHex, trustedHex)
        } finally {
            appState.runtimeMirrors.trustedFetch.stop()
            appState.mutationsScope.cancel()
        }
    }

    private fun assertAccountMismatchFailsClosed(
        appState: WhiteNoiseAppState,
        controller: ConversationController,
        selfHex: String,
        peerHex: String,
    ) {
        appState.runtimeMirrors.trustedFetch.installForTest(
            accountRef = "account-other",
            senderAudience = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
        )
        assertTrue(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = peerHex))
        assertFalse(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = selfHex))
        assertEquals(
            AutomaticAttachmentHold.TrustPolicyUnavailable,
            controller.automaticAttachmentHoldForMessage("msg-1", senderPubkeyHex = peerHex),
        )
    }

    /** An uncached image mounted while trust policy is Loading starts downloading once Ready permits All senders. */
    @Test
    fun mountedImageBubbleStartsAutomaticDownloadOnceLoadingTrustPolicyPermitsAllSenders() {
        assertMountedImageResumesAfterTrustLoad(
            audience = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
            trustedSenders = emptySet(),
        )
    }

    /** An uncached image mounted while trust policy is Loading starts downloading once Ready permits a trusted peer. */
    @Test
    fun mountedImageBubbleStartsAutomaticDownloadOnceLoadingTrustPolicyPermitsTrustedSender() {
        val senderHex = "cc".repeat(32)
        assertMountedImageResumesAfterTrustLoad(
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trustedSenders = setOf(senderHex),
            senderHex = senderHex,
        )
    }

    private fun assertMountedImageResumesAfterTrustLoad(
        audience: AutoFetchSenderAudienceFfi,
        trustedSenders: Set<String>,
        senderHex: String = "cc".repeat(32),
    ) {
        val fixture = MediaDownloadIntegrationFixture()
        try {
            fixture.state.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
            val controller = fixture.groupController()
            val accountRef = requireNotNull(controller.boundAccountRef)
            fixture.state.runtimeMirrors.trustedFetch.installForTest(
                accountRef = accountRef,
                status = TrustedFetchLoadStatus.Loading,
            )
            val message =
                localTimelineMessage(
                    timelineAppMessage(request(0).messageIdHex).copy(sender = senderHex),
                )
            controller.timeline = listOf(message)
            composeRule.setContent {
                WhiteNoiseTheme {
                    MediaImageBubble(
                        item = message,
                        reference = reference(0).copy(),
                        attachmentIndex = 0,
                        controller = controller,
                        appState = fixture.state,
                        onOpenConversationMedia = {},
                        mine = false,
                    )
                }
            }
            composeRule.waitForIdle()
            assertEquals(0, fixture.calls.size)

            composeRule.runOnIdle {
                fixture.state.runtimeMirrors.trustedFetch.installForTest(
                    accountRef = accountRef,
                    status = TrustedFetchLoadStatus.Ready,
                    senderAudience = audience,
                    trustedSenders = trustedSenders,
                )
            }
            composeRule.waitUntil(5_000L) {
                composeRule.waitForIdle()
                fixture.calls.size == 1
            }
            assertEquals(1, fixture.calls.size)
        } finally {
            fixture.state.runtimeMirrors.trustedFetch
                .stop()
            fixture.close()
        }
    }
}
