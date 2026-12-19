package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.AttachmentDownloadPriority
import dev.ipf.whitenoise.android.state.AttachmentPermissionPendingException
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForegroundAutomaticAdmissionGuards
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.GROUP
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.NativeAttachmentPausedException
import dev.ipf.whitenoise.android.state.NativeAttachmentTerminalException
import dev.ipf.whitenoise.android.state.NativeDemandRevision
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.awaitForegroundAutomaticAdmission
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.cancelAttachmentTransfer
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.runForegroundAutomaticAttachmentDownload
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

    internal lateinit var fixture: MediaDownloadIntegrationFixture
    internal lateinit var controller: ConversationController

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
        fixture.markConversationVisible()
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

    /** Single image blocked with `UNTRUSTED_HOST` shows "External server" caption and downloads on one tap. */
    @Test
    fun singleImageUntrustedHostPolicyBlockSurfacesCaptionAndDownloadsOnOneTap() =
        verifyActionablePolicyBlockAndExplicitTap(
            grid = false,
            reason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
            captionRes = R.string.media_download_external_server,
            descriptionRes = R.string.media_download_untrusted_host,
        )

    /** Album tile blocked with `UNTRUSTED_HOST` stays compact without caption while keeping accessible tap. */
    @Test
    fun albumTileUntrustedHostPolicyBlockKeepsCompactTileAndDownloadsOnOneTap() =
        verifyActionablePolicyBlockAndExplicitTap(
            grid = true,
            reason = PolicyBlockReasonFfi.UNTRUSTED_HOST,
            captionRes = R.string.media_download_external_server,
            descriptionRes = R.string.media_download_untrusted_host,
        )

    /** Single image blocked with `SIZE_LIMIT` shows "Large file" caption and downloads on one tap. */
    @Test
    fun singleImageSizeLimitPolicyBlockSurfacesCaptionAndDownloadsOnOneTap() =
        verifyActionablePolicyBlockAndExplicitTap(
            grid = false,
            reason = PolicyBlockReasonFfi.SIZE_LIMIT,
            captionRes = R.string.media_download_large_file,
            descriptionRes = R.string.media_download_size_limit,
        )

    /** Album tile blocked with `SIZE_LIMIT` stays compact without caption while keeping accessible tap. */
    @Test
    fun albumTileSizeLimitPolicyBlockKeepsCompactTileAndDownloadsOnOneTap() =
        verifyActionablePolicyBlockAndExplicitTap(
            grid = true,
            reason = PolicyBlockReasonFfi.SIZE_LIMIT,
            captionRes = R.string.media_download_large_file,
            descriptionRes = R.string.media_download_size_limit,
        )

    /** Demand-only `UNTRUSTED_SENDER` refusal surfaces "Download once" and downloads on one tap. */
    @Test
    fun demandOnlyUntrustedSenderPolicyBlockSurfacesDownloadOnceAndDownloadsOnOneTap() =
        verifyActionablePolicyBlockAndExplicitTap(
            grid = false,
            reason = PolicyBlockReasonFfi.UNTRUSTED_SENDER,
            captionRes = R.string.media_download_once,
            descriptionRes = R.string.media_download_untrusted_sender,
        )

    /** A newer allowing permission revision clears a retained `UNTRUSTED_HOST` block and resumes automatically. */
    @Test
    fun newerPermissionRevisionClearsRetainedPolicyBlockAndResumes() = verifyPermissionRevisionClearsPolicyBlock()

    /** Recycling a Compose slot to another message never leaks the previous slot's retained policy-block reason. */
    @Test
    fun recycledImageSlotClearsPreviousRetainedPolicyBlock() = verifyRecycledImageSlotClearsPolicyBlock()

    /**
     * An uncached tile starting under newly applied approval R2 can join a background download still unwinding a
     * POLICY_BLOCKED refusal from R1; carrying the shared acquisition's revision lets the tile retry once the old
     * owner exits instead of sticking on Download after the background worker retries and retains the image.
     */
    @Test
    fun tileJoiningOlderBackgroundPolicyBlockRetriesOnceOldOwnerExits() {
        val permissions = fixture.state.attachmentPermissionRefresh.permissions
        setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
        applyPermissions()
        val oldRevision = checkNotNull(permissions.appliedRevision(ACCOUNT))
        val policyBlockEntered = CountDownLatch(1)
        val releasePolicyBlock = CountDownLatch(1)
        fixture.automaticPolicyBlocks.set(1)
        fixture.onAutomaticPolicyBlock = {
            policyBlockEntered.countDown()
            check(releasePolicyBlock.await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        }
        val backgroundError = AtomicReference<Throwable?>()
        val background =
            fixture.state.mutationsScope.async(Dispatchers.Default) {
                fixture.state.downloadAttachmentForDurableWork(request(0), AttachmentDownloadPriority.Automatic)
            }
        background.invokeOnCompletion { cause -> if (cause != null) backgroundError.set(cause) }
        try {
            awaitOnMainLooper {
                backgroundError.get()?.let { throw AssertionError("Background download failed early", it) }
                policyBlockEntered.count == 0L
            }

            fixture.state.refreshNativeAttachmentPermissions()
            awaitOnMainLooper {
                val applied = permissions.appliedRevision(ACCOUNT)
                applied != null && applied > oldRevision
            }
            fixture.onDownload = { call -> call.succeed(imageBytes()) }
            val foregroundProbes = AtomicInteger()
            fixture.onLocalAssetProbe = { foregroundProbes.incrementAndGet() }

            mountImage(grid = false)
            composeRule.waitUntil(WAIT_MILLIS) {
                composeRule.waitForIdle()
                foregroundProbes.get() >= 3 &&
                    fixture.state.downloads.hasActiveAttachmentAcquisition(request(0).cacheKey())
            }
            assertEquals(1, fixture.automaticDemands.get())
        } finally {
            releasePolicyBlock.countDown()
        }
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            background.isCompleted
        }
        assertTrue(runBlocking { background.await() })
        awaitLoaded()
        composeRule.onAllNodesWithContentDescription(appString(R.string.media_tap_to_download)).assertCountEquals(0)
        assertEquals(2, fixture.automaticDemands.get())
    }

    /** Refusal revision distinguishes an older/revoked shared acquisition from a final refusal under current R2. */
    @Test
    fun refusalDemandRevisionRetriesOlderOrRevokedOwnerWithoutLoopingOnCurrentRevision() =
        runBlocking {
            val permissions = fixture.state.attachmentPermissionRefresh.permissions
            setNetwork(types = setOf(MediaAutoDownloadNetwork.WiFi), validated = true)
            applyPermissions()
            val currentRevision = checkNotNull(permissions.appliedRevision(ACCOUNT))
            var revokedAttempts = 0
            val recovered =
                fixture.state.runForegroundAutomaticAttachmentDownload(
                    accountRef = ACCOUNT,
                    type = MediaAutoDownloadType.Image,
                    guards = ForegroundAutomaticAdmissionGuards(sourceHold = { null }),
                ) {
                    revokedAttempts += 1
                    if (revokedAttempts == 1) {
                        throw NativeAttachmentTerminalException(
                            state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                            demandRevision = NativeDemandRevision(appliedRevision = null),
                        )
                    }
                    "recovered"
                }
            assertEquals("recovered", recovered)
            assertEquals(2, revokedAttempts)

            var sameRevisionAttempts = 0
            val finalFailure =
                runCatching {
                    fixture.state.runForegroundAutomaticAttachmentDownload(
                        accountRef = ACCOUNT,
                        type = MediaAutoDownloadType.Image,
                        guards = ForegroundAutomaticAdmissionGuards(sourceHold = { null }),
                    ) {
                        sameRevisionAttempts += 1
                        throw NativeAttachmentTerminalException(
                            state = AttachmentTransferStateFfi.POLICY_BLOCKED,
                            demandRevision = NativeDemandRevision(appliedRevision = currentRevision),
                        )
                    }
                }.exceptionOrNull()
            assertTrue(finalFailure is NativeAttachmentTerminalException)
            assertEquals(1, sameRevisionAttempts)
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

    private companion object {
        const val ACCOUNT_ID = "synthetic-account-id"
        const val TILE_TAG = FOREGROUND_ADMISSION_TILE_TAG
        const val WAIT_MILLIS = FOREGROUND_ADMISSION_WAIT_MILLIS
    }
}
