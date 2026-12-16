package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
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
import dev.ipf.whitenoise.android.state.AttachmentPermissionPendingException
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForegroundAutomaticAdmissionGuards
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.NativeAttachmentPausedException
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.awaitForegroundAutomaticAdmission
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.cancelAttachmentTransfer
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.runForegroundAutomaticAttachmentDownload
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
 * network fetches, stay pending through temporary refusals and joined pause timeouts, resume automatically in an
 * open chat when permission applies, honor reader Cancel and source/trust checks, preserve cached rendering and
 * manual downloads, and keep transfer failures and preview decode failures distinguishable in diagnostics.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForegroundImageAutomaticAdmissionCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    /** Installs a signed-in account and native-permission-enforcing fixture for each scenario. */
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

    /** Stops mirrors and releases fixture coroutines and temporary caches. */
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

    /** Single image holds under Battery Saver and loads automatically once Battery Saver turns off. */
    @Test
    fun singleImageRecoversAfterBatterySaverTurnsOff() {
        verifySystemSaverRecovery(grid = false, meteredDataSaver = false)
    }

    /** Album tile holds under Battery Saver and loads automatically once Battery Saver turns off. */
    @Test
    fun albumTileRecoversAfterBatterySaverTurnsOff() {
        verifySystemSaverRecovery(grid = true, meteredDataSaver = false)
    }

    /** Single image holds under metered Data Saver and loads automatically once Data Saver turns off. */
    @Test
    fun singleImageRecoversAfterMeteredDataSaverTurnsOff() {
        verifySystemSaverRecovery(grid = false, meteredDataSaver = true)
    }

    /** Album tile holds under metered Data Saver and loads automatically once Data Saver turns off. */
    @Test
    fun albumTileRecoversAfterMeteredDataSaverTurnsOff() {
        verifySystemSaverRecovery(grid = true, meteredDataSaver = true)
    }

    /** On validated Wi-Fi, a single image waits pending until native permission applies rather than hitting MDK. */
    @Test
    fun singleImageOnValidatedWifiWaitsPendingForAppliedPermission() {
        verifyValidatedWifiPermissionWait(grid = false)
    }

    /** On validated Wi-Fi, an album tile waits pending until native permission applies rather than hitting MDK. */
    @Test
    fun albumTileOnValidatedWifiWaitsPendingForAppliedPermission() {
        verifyValidatedWifiPermissionWait(grid = true)
    }

    /** A temporary POLICY_BLOCKED during a permission revocation window stays pending and resumes once applied. */
    @Test
    fun temporaryPolicyRefusalDuringPermissionChangeResumesSingleImage() {
        verifyTemporaryRefusalRecovery(grid = false, refusal = AttachmentTransferStateFfi.POLICY_BLOCKED)
    }

    /** A temporary NOT_REQUESTED during a permission revocation window stays pending and resumes once applied. */
    @Test
    fun temporaryNotAdmittedRefusalDuringPermissionChangeResumesAlbumTile() {
        verifyTemporaryRefusalRecovery(grid = true, refusal = AttachmentTransferStateFfi.NOT_REQUESTED)
    }

    /** An unchanged NOT_REQUESTED refusal stays calm (never Retry) and resumes on a later allowing permission. */
    @Test
    fun unchangedNotAdmittedRefusalStaysCalmAndResumesOnNextPermissionRevision() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        fixture.automaticRefusal = AttachmentTransferStateFfi.NOT_REQUESTED
        fixture.automaticPolicyBlocks.set(1)
        mountImage(grid = false)
        awaitDownloadAffordance()
        assertNoRetry()
        assertEquals(1, fixture.automaticDemands.get())
        assertEquals(0, fixture.calls.size)

        composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(2, fixture.automaticDemands.get())
    }

    /** Exhausting revocation retries when replacement approval already landed never drops the wakeup. */
    @Test
    fun exhaustedRevocationRefusalsDoNotLoseReplacementPermissionWakeup() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        fixture.automaticPolicyBlocks.set(3)
        fixture.onAutomaticPolicyBlock = { fixture.state.refreshNativeAttachmentPermissions() }
        mountImage(grid = false)
        awaitSingleTransfer()
        assertNoRetry()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(4, fixture.automaticDemands.get())
    }

    /** A foreground load joining a worker pause expiry re-admits cleanly instead of failing into Retry. */
    @Test
    fun joinedPausedAutomaticDownloadRecoversWithoutRetry() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        var attempts = 0
        val bytes =
            runBlocking {
                fixture.state.runForegroundAutomaticAttachmentDownload(
                    accountRef = ACCOUNT,
                    type = MediaAutoDownloadType.Image,
                    guards = ForegroundAutomaticAdmissionGuards(sourceHold = { null }),
                ) {
                    attempts += 1
                    if (attempts == 1) throw NativeAttachmentPausedException()
                    imageBytes()
                }
            }
        assertEquals(2, attempts)
        assertTrue(bytes.isNotEmpty())
        var failedCalled = false
        val nextIntent =
            AttachmentMaterializationIntent.Automatic.afterMaterializationFailure(NativeAttachmentPausedException()) {
                failedCalled = true
            }
        assertEquals(AttachmentMaterializationIntent.Idle, nextIntent)
        assertFalse(failedCalled)
    }

    /** A settle timeout bounds the wait and defers to pending permission instead of spinning forever. */
    @Test
    fun settleTimeoutDefersToPendingPermissionInsteadOfLoopingForever() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
        val commits =
            dev.ipf.whitenoise.android.state.WhiteNoiseAppState::class.java
                .getDeclaredField("hostPreferenceCommitMutex")
                .apply { isAccessible = true }
                .get(fixture.state) as kotlinx.coroutines.sync.Mutex
        val failure =
            runBlocking {
                commits.lock()
                try {
                    runCatching {
                        fixture.state.awaitForegroundAutomaticAdmission(
                            accountRef = ACCOUNT,
                            type = MediaAutoDownloadType.Image,
                            guards = ForegroundAutomaticAdmissionGuards(sourceHold = { null }),
                            settleTimeoutMillis = 25L,
                        )
                    }.exceptionOrNull()
                } finally {
                    commits.unlock()
                }
            }
        assertTrue(
            "expected AttachmentPermissionPendingException, got $failure",
            failure is AttachmentPermissionPendingException,
        )
    }

    /** Reader Cancel while awaiting native permission aborts waiting and issues zero automatic demands. */
    @Test
    fun cancelDuringPermissionWaitStopsAutomaticAdmissionWithoutDemand() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
        mountImage(grid = false)
        awaitPermissionWaiter()
        composeRule.runOnIdle { controller.cancelAttachmentTransfer(request(0).messageIdHex, 0) }
        composeRule.waitForIdle()
        applyPermissions()
        composeRule.waitForIdle()
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(0, fixture.calls.size)
    }

    /** Tapping an album tile while waiting for native permission immediately starts an explicit download. */
    @Test
    fun manualTapOnPendingAlbumTileEscalatesImmediatelyWithoutPermission() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
        mountImage(grid = true)
        awaitPermissionWaiter()
        composeRule.onNodeWithTag(TILE_TAG).performClick()
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(1, fixture.explicitDemands.get())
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
        awaitDownloadAffordance()
        composeRule.onNodeWithContentDescription(downloadLabel).performClick()
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(1, fixture.explicitDemands.get())
    }

    /** Pending invite blocks automatic image downloads independently of sender trust or block lists. */
    @Test
    fun pendingInviteBlocksAutomaticImageDownloadIndependently() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        fixture.state.runtimeMirrors.trustedFetch.installForTest(
            accountRef = ACCOUNT,
            senderAudience = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
        )
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = GROUP, pendingConfirmation = true),
            )
        mountImage(grid = false, sender = "aa".repeat(32))
        awaitDownloadAffordance()
        assertEquals(0, fixture.automaticDemands.get())
        assertNoRetry()
    }

    /** Blocked sender blocks automatic image downloads independently of pending invite or trust policy. */
    @Test
    fun blockedSenderBlocksAutomaticImageDownloadIndependently() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        val blockedSender = "ee".repeat(32)
        fixture.state.runtimeMirrors.trustedFetch.installForTest(
            accountRef = ACCOUNT,
            senderAudience = AutoFetchSenderAudienceFfi.ALL_MEMBERS,
        )
        fixture.state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(blockedSender, isPrivate = false, createdAtMs = 1L))),
            accountRef = ACCOUNT,
        )
        mountImage(grid = false, sender = blockedSender)
        awaitDownloadAffordance()
        assertEquals(0, fixture.automaticDemands.get())
        assertNoRetry()
    }

    /** Untrusted sender under Trusted People Only stays on a calm Download once placeholder with zero auto demands. */
    @Test
    fun untrustedSenderBlocksAutomaticImageDownloadIndependently() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        val untrustedSender = "dd".repeat(32)
        fixture.state.runtimeMirrors.trustedFetch.installForTest(
            accountRef = ACCOUNT,
            senderAudience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trustedSenders = emptySet(),
        )
        mountImage(grid = false, sender = untrustedSender)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule
                .onAllNodesWithContentDescription(appString(R.string.media_download_untrusted_sender))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(0, fixture.automaticDemands.get())
        assertNoRetry()
    }

    /** A controller bound to a non-active account gates on that bound account's policy and native permission. */
    @Test
    fun nonActiveBoundAccountUsesItsOwnPolicyAndNativePermission() {
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = GROUP),
                accountRefOverride = ACCOUNT,
            )
        fixture.activateAccount("another-active-account")
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
        mountImage(grid = false)
        awaitPermissionWaiter()
        assertEquals(0, fixture.automaticDemands.get())

        composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(1, fixture.automaticDemands.get())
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

    /** A permission refresh advancing to a new allowing revision restarts a settled refused idle image load. */
    @Test
    fun nativePermissionRevisionChangeRestartsPreviouslyRefusedImageWithoutTap() {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        fixture.automaticPolicyBlocks.set(1)
        mountImage(grid = false)
        awaitDownloadAffordance()
        assertNoRetry()
        assertEquals(1, fixture.automaticDemands.get())
        assertEquals(0, fixture.calls.size)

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

    /** Verifies pre-validation Wi-Fi holds automatic download and recovers once Wi-Fi validates. */
    private fun verifyPreValidationWifiRecovery(grid: Boolean) {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = false)
        applyPermissions()
        mountImage(grid = grid)
        awaitDownloadAffordance()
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

    /** Verifies Battery Saver or metered Data Saver holds automatic download and recovers once lifted. */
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
        awaitDownloadAffordance()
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

    /** Verifies validated Wi-Fi waits in native permission admission until approval lands. */
    private fun verifyValidatedWifiPermissionWait(grid: Boolean) {
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true, triggerRefresh = false)
        mountImage(grid = grid)
        awaitPermissionWaiter()
        assertEquals("unapplied native permission must hold MDK demand", 0, fixture.automaticDemands.get())
        assertNoRetry()

        composeRule.runOnIdle { fixture.state.refreshNativeAttachmentPermissions() }
        awaitSingleTransfer()
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(1, fixture.automaticDemands.get())
    }

    /** Verifies a temporary refusal during a permission refresh stays pending and succeeds once re-applied. */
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

    /** Mounts either a single [MediaImageBubble] or an album [MediaImageGridTile]. */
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

    /** Production single-image bubble bound to slot 0. */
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

    /** Production album grid tile bound to slot 0. */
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
            modifier = Modifier.size(160.dp).testTag(TILE_TAG),
            sender = sender,
        )
    }

    /** Sets the fixture's active network types, validation state, and system saver state. */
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

    /** Triggers a native permission refresh and waits until [ACCOUNT] has an applied revision. */
    private fun applyPermissions() {
        val permissions = fixture.state.attachmentPermissionRefresh.permissions
        fixture.state.refreshNativeAttachmentPermissions()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            permissions.appliedRevision(ACCOUNT) != null
        }
    }

    /** Waits until the foreground loader has finished cache probes and is actively awaiting native permission. */
    private fun awaitPermissionWaiter() {
        val permissions = fixture.state.attachmentPermissionRefresh.permissions
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            permissions.waitersForTest.value >= 2
        }
    }

    /** Waits until the uncached surface settles on the explicit Download affordance. */
    private fun awaitDownloadAffordance() {
        val downloadLabel = appString(R.string.media_tap_to_download)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(downloadLabel).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Waits until exactly one native transfer call is admitted. */
    private fun awaitSingleTransfer() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
    }

    /** Waits until the decoded image is displayed with no Retry affordance. */
    private fun awaitLoaded() {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(reference(0).fileName).assertIsDisplayed()
        assertNoRetry()
    }

    /** Asserts that no Retry affordance is present on screen. */
    private fun assertNoRetry() {
        composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_retry)).assertCountEquals(0)
    }

    /** Returns valid synthetic PNG bytes for exercising the real preview decoder. */
    private fun imageBytes() = msgMediaPng { it.eraseColor(0xff286a9a.toInt()) }

    private companion object {
        const val ACCOUNT_ID = "synthetic-account-id"
        const val TILE_TAG = "foreground-admission-tile"
        const val WAIT_MILLIS = 15_000L
    }
}
