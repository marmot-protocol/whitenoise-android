package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.AttachmentOpenDestination
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaPng
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import java.io.IOException

/**
 * Invariant gate for foreground automatic image admission (#5428):
 * single-image bubbles and album tiles evaluate the live [dev.ipf.whitenoise.android.state.AutomaticAttachmentPolicy]
 * and wait for applied [dev.ipf.whitenoise.android.state.NativeAttachmentPermissions] before starting automatic
 * network fetches, stay pending through temporary refusals, resume automatically in an open chat when permission
 * applies, preserve cached rendering, manual downloads, and accepted-chat/sender/trusted-people checks, and keep
 * transfer failures and preview decode failures distinguishable in diagnostics.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForegroundImageAutomaticAdmissionCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    @Before
    fun setUp() {
        ShadowLog.clear()
        fixture =
            MediaDownloadIntegrationFixture(
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = ACCOUNT_ID)),
            )
        fixture.enforceNativePermission = true
        controller = fixture.groupController()
        fixture.state.attachmentOpens.setDestination(
            AttachmentOpenDestination(
                accountRef = ACCOUNT,
                groupIdHex = GROUP,
                navigationGeneration = 1L,
            ),
        )
    }

    @After
    fun tearDown() {
        fixture.state.runtimeMirrors.trustedFetch
            .stop()
        fixture.close()
    }

    /** Single image on pre-validation Wi-Fi avoids MDK refusal/Retry and loads automatically once Wi-Fi validates. */
    @Test
    fun singleImageOnPreValidationWifiLoadsAutomaticallyOnceValidated() {
        verifyPreValidationWifiRecovery(grid = false)
    }

    /** Album tile shares the same pre-validation Wi-Fi hold and automatic recovery in an open chat. */
    @Test
    fun albumTileOnPreValidationWifiLoadsAutomaticallyOnceValidated() {
        verifyPreValidationWifiRecovery(grid = true)
    }

    private fun verifyPreValidationWifiRecovery(grid: Boolean) {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = false)
        applyPermissions()
        mountImage(grid = grid)
        composeRule.waitForIdle()
        assertEquals("pre-validation Wi-Fi must not issue automatic demands", 0, fixture.automaticDemands.get())
        assertNoRetry()

        composeRule.runOnIdle {
            setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(1, fixture.automaticDemands.get())
    }

    /** Single image and album tile hold under Battery Saver and load automatically once Battery Saver turns off. */
    @Test
    fun singleImageAndAlbumRecoverAfterBatterySaverTurnsOff() {
        verifySystemSaverRecovery(grid = false, meteredDataSaver = false)
    }

    @Test
    fun albumTileRecoversAfterBatterySaverTurnsOff() {
        verifySystemSaverRecovery(grid = true, meteredDataSaver = false)
    }

    @Test
    fun singleImageRecoversAfterMeteredDataSaverTurnsOff() {
        verifySystemSaverRecovery(grid = false, meteredDataSaver = true)
    }

    @Test
    fun albumTileRecoversAfterMeteredDataSaverTurnsOff() {
        verifySystemSaverRecovery(grid = true, meteredDataSaver = true)
    }

    private fun verifySystemSaverRecovery(
        grid: Boolean,
        meteredDataSaver: Boolean,
    ) {
        if (meteredDataSaver) {
            fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Mobile, true)
            fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.Metered, true)
            setNetwork(
                types = setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered),
                validated = true,
                systemSaverRestricted = true,
            )
        } else {
            setNetwork(
                types = setOf(MediaAutoDownloadNetwork.WiFi),
                validated = true,
                systemSaverRestricted = true,
            )
        }
        applyPermissions()
        mountImage(grid = grid)
        composeRule.waitForIdle()
        assertEquals("system saver must hold automatic demands", 0, fixture.automaticDemands.get())
        assertNoRetry()

        composeRule.runOnIdle {
            fixture.state.network.noteSystemSaverRestricted(false)
        }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(1, fixture.automaticDemands.get())
    }

    /** On validated Wi-Fi, foreground images wait pending until native permission applies rather than hitting MDK. */
    @Test
    fun singleImageOnValidatedWifiWaitsPendingForAppliedPermission() {
        verifyValidatedWifiPermissionWait(grid = false)
    }

    @Test
    fun albumTileOnValidatedWifiWaitsPendingForAppliedPermission() {
        verifyValidatedWifiPermissionWait(grid = true)
    }

    private fun verifyValidatedWifiPermissionWait(grid: Boolean) {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
        mountImage(grid = grid)
        composeRule.waitForIdle()
        assertEquals("unapplied native permission must hold MDK demand", 0, fixture.automaticDemands.get())
        assertNoRetry()

        composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(1, fixture.automaticDemands.get())
    }

    /** A temporary refusal during a permission revocation window stays pending and recovers once permission lands. */
    @Test
    fun temporaryPolicyRefusalDuringPermissionChangeResumesSingleImage() {
        verifyTemporaryRefusalRecovery(grid = false, refusal = AttachmentTransferStateFfi.POLICY_BLOCKED)
    }

    @Test
    fun temporaryNotAdmittedRefusalDuringPermissionChangeResumesAlbumTile() {
        verifyTemporaryRefusalRecovery(grid = true, refusal = AttachmentTransferStateFfi.NOT_REQUESTED)
    }

    private fun verifyTemporaryRefusalRecovery(
        grid: Boolean,
        refusal: AttachmentTransferStateFfi,
    ) {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        fixture.automaticRefusal = refusal
        fixture.automaticPolicyBlocks.set(1)
        fixture.onAutomaticPolicyBlock = { fixture.state.refreshNativeAttachmentPermissions() }
        mountImage(grid = grid)
        awaitSingleTransfer()
        assertNoRetry()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(2, fixture.automaticDemands.get())
    }

    /** Cached images still render immediately under pre-validation Wi-Fi and Battery Saver with zero network calls. */
    @Test
    fun cachedImageRendersImmediatelyWhenAutomaticDownloadsAreHeld() {
        fixture.disk.put(request(0).cacheKey(), imageBytes())
        fixture.reopenDisk()
        setNetwork(
            types = setOf(MediaAutoDownloadNetwork.WiFi),
            validated = false,
            systemSaverRestricted = true,
            triggerRefresh = false,
        )
        mountImage(grid = false)
        awaitLoaded()
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(0, fixture.explicitDemands.get())
        assertEquals(0, fixture.calls.size)
    }

    /** Explicit manual tap bypasses pre-validation Wi-Fi, Battery Saver, and denied native permission. */
    @Test
    fun manualTapDownloadsImmediatelyWhenSystemSaverOrPreValidationHoldsAutoDownload() {
        setNetwork(
            types = setOf(MediaAutoDownloadNetwork.WiFi),
            validated = false,
            systemSaverRestricted = true,
        )
        applyPermissions()
        mountImage(grid = false)
        val downloadLabel = appString(R.string.media_tap_to_download)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(downloadLabel).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(downloadLabel).performClick()
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(1, fixture.explicitDemands.get())
    }

    /** Pending invites, blocked senders, and untrusted senders block automatic image fetches on validated Wi-Fi. */
    @Test
    fun acceptedChatBlockedSenderAndTrustedPeopleChecksRemainEnforced() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        val pendingController =
            ConversationController(
                appState = fixture.state,
                initialGroup =
                    conversationTimelineTestGroup().copy(
                        groupIdHex = GROUP,
                        pendingConfirmation = true,
                    ),
            )
        val untrustedSender = "dd".repeat(32)
        val blockedSender = "ee".repeat(32)
        fixture.state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(0uL, listOf(BlockedUserFfi(blockedSender, isPrivate = false, createdAtMs = 1L))),
            accountRef = ACCOUNT,
        )
        fixture.state.runtimeMirrors.trustedFetch.installForTest(
            accountRef = ACCOUNT,
            senderAudience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trustedSenders = emptySet(),
        )
        assertTrue(pendingController.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = "aa".repeat(32)))
        assertTrue(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = blockedSender))
        assertTrue(controller.automaticEncryptedAttachmentDownloadsPaused(senderPubkeyHex = untrustedSender))
        mountImage(grid = false, sender = untrustedSender)
        composeRule.waitForIdle()
        assertEquals(0, fixture.automaticDemands.get())
        assertNoRetry()
    }

    /** Real transfer failures still offer Retry and log the transfer failure stage. */
    @Test
    fun realTransferFailureOffersRetryAndLogsTransferStage() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        mountImage(grid = false)
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("relay timeout")) }
        val retry = appString(R.string.media_tap_to_retry)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(retry).assertIsDisplayed()
        val transferLogs =
            ShadowLog.getLogsForTag("MediaImageBubble").filter { "stage=transfer" in it.msg }
        assertTrue("expected stage=transfer diagnostic log", transferLogs.isNotEmpty())
        assertTrue(
            "transfer failure must not log preview_decode",
            ShadowLog.getLogsForTag("MediaImageBubble").none { "stage=preview_decode" in it.msg },
        )
    }

    /** Undecodable downloaded bytes fail at preview decode and log stage=preview_decode, distinct from transfer. */
    @Test
    fun previewDecodeFailureOffersRetryAndLogsDistinctPreviewDecodeStage() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        mountImage(grid = false)
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(byteArrayOf(0x00, 0x01, 0x02, 0x03)) }
        val retry = appString(R.string.media_tap_to_retry)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(retry).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(retry).assertIsDisplayed()
        val decodeLogs =
            ShadowLog.getLogsForTag("MediaImageBubble").filter { "stage=preview_decode" in it.msg }
        assertTrue("expected stage=preview_decode diagnostic log", decodeLogs.isNotEmpty())
        assertTrue(
            "preview decode failure must not log stage=transfer",
            ShadowLog.getLogsForTag("MediaImageBubble").none { "stage=transfer" in it.msg },
        )
        val thrownResult =
            runBlocking {
                measureImagePreviewDecode(fixture.state) {
                    throw IllegalArgumentException("corrupt frame header")
                }
            }
        assertTrue(thrownResult is ImagePreviewDecodeResult.Failed)
        val thrownCause = (thrownResult as ImagePreviewDecodeResult.Failed).cause
        val thrownLine = imagePreviewDecodeFailureLogMessage(thrownCause)
        assertTrue("stage=preview_decode" in thrownLine)
        assertTrue("type=IllegalArgumentException" in thrownLine)
        assertFalse("stage=transfer" in thrownLine)
    }

    /** A permission refresh advancing to a new allowing revision restarts a previously refused idle image load. */
    @Test
    fun nativePermissionRevisionChangeRestartsPreviouslyRefusedImageWithoutTap() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        // First refusal occurs under an unchanged approval, leaving the bubble idle (not Retry).
        fixture.automaticPolicyBlocks.set(1)
        mountImage(grid = false)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.automaticDemands.get() == 1
        }
        composeRule.waitForIdle()
        assertNoRetry()
        assertEquals(0, fixture.calls.size)

        // When native permission refreshes to a new allowing revision, the open chat resumes automatically.
        composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(2, fixture.automaticDemands.get())
    }

    /** Both single-image bubbles and album tiles share the foreground admission and decode-classification wiring. */
    @Test
    fun singleImageAndAlbumShareForegroundAdmissionAndDecodeDiagnosticsWiring() {
        val bubbles =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaImageBubbles.kt")
        assertTrue("rememberImageLoadState(" in bubbles.functionBody("MediaImageBubble"))
        assertTrue("rememberImageLoadState(" in bubbles.functionBody("MediaImageGridTile"))
        val loader = bubbles.functionBody("rememberImageLoadState")
        assertTrue("rememberForegroundImageAdmissionPolicy(" in loader)
        assertTrue("ReAdmitOnNativePermissionChangeEffect(" in loader)
        assertTrue("foregroundImageAttachmentBytes(" in loader)
        assertTrue("measureImagePreviewDecode(" in loader)
        assertTrue("logAndFailImagePreviewDecode(" in loader)
    }

    private fun mountImage(
        grid: Boolean,
        sender: String = "aa".repeat(32),
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                if (grid) {
                    GridTile(sender = sender)
                } else {
                    Bubble(sender = sender)
                }
            }
        }
    }

    @Composable
    private fun Bubble(sender: String) {
        MediaImageBubble(
            item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex).copy(sender = sender)),
            reference = reference(0),
            attachmentIndex = 0,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
        )
    }

    @Composable
    private fun GridTile(sender: String) {
        MediaImageGridTile(
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0),
            controller = controller,
            appState = fixture.state,
            mine = false,
            onTap = {},
            overflowCount = 0,
            modifier = Modifier.size(160.dp),
            sender = sender,
        )
    }

    private fun setNetwork(
        types: Set<MediaAutoDownloadNetwork>,
        validated: Boolean,
        systemSaverRestricted: Boolean = false,
        triggerRefresh: Boolean = true,
    ) {
        val network = fixture.state.network
        network.hasActiveNetworkSnapshot = true
        network.activeNetworkTypesSnapshot = types
        network.systemSaverRestrictedSnapshot = systemSaverRestricted
        network.validatedInternetNetworks.update(1L, available = validated)
        if (triggerRefresh) {
            network.noteUsableValidatedInternetSnapshot()
        }
    }

    private fun applyPermissions() {
        val permissions = fixture.state.attachmentPermissionRefresh.permissions
        fixture.state.refreshNativeAttachmentPermissions()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            permissions.appliedRevision(ACCOUNT) != null
        }
    }

    private fun awaitSingleTransfer() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
    }

    private fun awaitLoaded() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(reference(0).fileName).assertIsDisplayed()
        assertNoRetry()
    }

    private fun assertNoRetry() {
        composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
    }

    private fun imageBytes() = msgMediaPng { it.eraseColor(0xff286a9a.toInt()) }

    private companion object {
        const val ACCOUNT_ID = "synthetic-account-id"
        const val WAIT_MILLIS = 15_000L
    }
}
