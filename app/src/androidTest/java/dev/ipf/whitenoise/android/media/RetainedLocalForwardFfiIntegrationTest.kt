package dev.ipf.whitenoise.android.media

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ForwardMediaSourceState
import dev.ipf.whitenoise.android.state.ForwardOperationPhase
import dev.ipf.whitenoise.android.state.ForwardOperationSnapshot
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.SerializedPendingForwardRequestStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentSetFor
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.nativeOnlyForwardCandidateIndices
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import dev.ipf.whitenoise.android.state.validateLiveMediaForwardPayload
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_SCREEN_TEST_TAG
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Real packaged-MarmotKit (`libmarmotkit.so`) integration tests proving:
 * 1. Packaged `parseMediaImetaTag` rejects a locator-less `imeta` tag as `MISSING_FIELD`, an unretained slot fails
 *    closed as `ForwardBlockedReason.MalformedAttachment`, and the live bubble action menu keeps Forward disabled.
 * 2. A real retained PNG in `libmarmotkit.so` paired with a locator-less timeline row unlocks the live bubble's
 *    Forward action, passes live confirmation through `ForwardMessagePickerFullScreen`
 *    (`validateLiveMediaForwardPayload` + `verifySubmit` + `appState.startForwarding`) while Android's host cache
 *    stays empty and remote source downloads return 404, and delivers intact plaintext bytes to the destination group.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class RetainedLocalForwardFfiIntegrationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Proves packaged parser rejects locator-less `imeta` and an unretained slot keeps live Forward disabled. */
    @Test
    fun locatorlessImetaIsRejectedByPackagedParserAndUnretainedSlotFailsClosed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val rejection = parseLocatorlessImetaRejection()
        assertEquals(MediaAttachmentRejectionKindFfi.MISSING_FIELD, rejection.kind)
        val root = File(context.cacheDir, "retained-reject-ffi-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            LoopbackNostrRelay().use { relay ->
                val relays = listOf(relay.url)
                val options =
                    MarmotOptions(
                        deployment = marmotDeploymentWhiteNoise(),
                        relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                        secretStore = FixtureMemorySecretStore(),
                        attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                    )
                Marmot.newWithConfiguration(root.absolutePath, relays, options).use { marmot ->
                    val teardown = FixtureTeardownHandle()
                    var primaryFailure: Throwable? = null
                    try {
                        val seeded =
                            runBlocking {
                                withTimeout(PHASE_TIMEOUT_MS) {
                                    seedUnretainedLocatorlessFixture(context, root, relays, marmot, rejection, teardown)
                                }
                            }
                        verifyUnretainedBubbleBlocksLiveForward(context, seeded, teardown)
                    } catch (failure: Throwable) {
                        primaryFailure = failure
                        throw failure
                    } finally {
                        teardownFixture(teardown, marmot, primaryFailure)
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Proves a retained PNG unlocks live Forward, confirms via the live picker, and delivers without network/cache. */
    @Test
    fun retainedPhotoPassesNativeProbeEligibilityAndForwardsWithoutNetworkOrHostCache() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val pngBytes = Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
        val root = File(context.cacheDir, "retained-forward-ffi-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            runWithLoopbackMediaRuntime(root) { relays, blossom, marmot ->
                val teardown = FixtureTeardownHandle()
                var primaryFailure: Throwable? = null
                try {
                    val seeded =
                        runBlocking {
                            withTimeout(PHASE_TIMEOUT_MS) {
                                seedRetainedLocatorlessFixture(
                                    context,
                                    root,
                                    relays,
                                    blossom,
                                    marmot,
                                    pngBytes,
                                    teardown,
                                )
                            }
                        }
                    confirmRetainedForwardThroughLivePicker(context, seeded, teardown, blossom, marmot, pngBytes)
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    teardownFixture(teardown, marmot, primaryFailure)
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Seeds a real group and timeline row whose locator-less slot has no retained bytes in MDK. */
    @Suppress("LongParameterList")
    private suspend fun seedUnretainedLocatorlessFixture(
        context: android.content.Context,
        root: File,
        relays: List<String>,
        marmot: Marmot,
        rejection: dev.ipf.marmotkit.MediaAttachmentRejectionFfi,
        teardown: FixtureTeardownHandle,
    ): SeededFixture {
        marmot.start()
        val accountLabel = marmot.createIdentity(relays, relays).label
        val sourceGroup = marmot.createGroup(accountLabel, "Reject Group", emptyList(), null).requireCreatedGroupId()
        val sentMessageId = marmot.sendText(accountLabel, sourceGroup, "Unretained text").messageIds.single()
        val wrapped =
            LocatorlessTimelineRowMarmot(
                delegate = marmot,
                targetGroupIdHex = sourceGroup,
                targetMessageIdHex = sentMessageId,
                strippedImetaTag = MessageTagFfi(locatorlessImetaValues()),
                rejection = rejection,
            )
        val (state, conv) = createBoundController(context, root, marmot, wrapped, accountLabel, sourceGroup, teardown)
        val item = awaitTimelineMessageOnMain(conv, sentMessageId)
        val probe = probeLiveItemOnMain(conv, item)
        assertTrue(probe.attachments.accepted.isEmpty())
        assertEquals(listOf(0), probe.candidateIndices)
        assertEquals(setOf(0), probe.nativeOnlyIndices)
        assertTrue("unretained native probe must settle authoritatively", probe.probe.authoritative)
        assertTrue("unretained slot must report empty availability", probe.probe.available.isEmpty())
        val eligibility =
            MessageProjector.forwardEligibility(
                message = item.record,
                accepted = probe.attachments.accepted,
                rejected = probe.attachments.rejected,
                retainedLocalOnlyIndices = probe.probe.available,
                nativeSourceMessageIdHex = item.projected?.sourceMessageIdHex,
                nowSeconds = (System.currentTimeMillis() / 1_000L).toULong(),
            )
        assertEquals(ForwardEligibility.Blocked(ForwardBlockedReason.MalformedAttachment), eligibility)
        return SeededFixture(accountLabel, sourceGroup, "", sentMessageId, 0, state, conv, wrapped)
    }

    /** Mounts the live bubble and verifies an unretained locator-less slot keeps Forward disabled after live probe. */
    private fun verifyUnretainedBubbleBlocksLiveForward(
        context: android.content.Context,
        seeded: SeededFixture,
        teardown: FixtureTeardownHandle,
    ) {
        val menuOpen = mutableStateOf(true)
        val probesBeforeMount = seeded.wrapped.localAssetProbeCompletions.get()
        composeRule.setContent {
            if (teardown.mounted.value) {
                LiveForwardBubbleHost(
                    appState = seeded.appState,
                    controller = seeded.controller,
                    messageIdHex = seeded.sentMessageId,
                    menuOpen = menuOpen.value,
                    onMenuOpenChange = { menuOpen.value = it },
                )
            }
        }
        val forwardLabel = context.getString(R.string.forward)
        composeRule.waitUntil(UI_TIMEOUT_MS) {
            seeded.wrapped.localAssetProbeCompletions.get() > probesBeforeMount &&
                composeRule.onAllNodesWithText(forwardLabel).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(forwardLabel).assertIsNotEnabled()
    }

    /** Uploads a real PNG so MDK retains its bytes, disables source downloads, and binds a locator-less timeline. */
    @Suppress("LongParameterList")
    private suspend fun seedRetainedLocatorlessFixture(
        context: android.content.Context,
        root: File,
        relays: List<String>,
        blossom: LoopbackBlossomServer,
        marmot: Marmot,
        pngBytes: ByteArray,
        teardown: FixtureTeardownHandle,
    ): SeededFixture {
        marmot.start()
        val accountLabel = marmot.createIdentity(relays, relays).label
        val sourceGroup = marmot.createGroup(accountLabel, "Source", emptyList(), null).requireCreatedGroupId()
        val destinationGroup = marmot.createGroup(accountLabel, "Dest", emptyList(), null).requireCreatedGroupId()
        val uploaded =
            marmot.uploadMedia(
                accountLabel,
                sourceGroup,
                MediaUploadRequestFfi(
                    attachments =
                        listOf(
                            MediaUploadAttachmentRequestFfi(
                                fileName = "legacy.png",
                                mediaType = "image/png",
                                plaintext = pngBytes,
                                dim = "1x1",
                                thumbhash = null,
                            ),
                        ),
                    caption = "Retained legacy",
                    send = true,
                    blossomServer = null,
                ),
            )
        val sentMessageId = requireNotNull(uploaded.sent).messageIds.single()
        val (strippedTag, parsedRejection) =
            extractLocatorlessImetaRejection(marmot, accountLabel, sourceGroup, sentMessageId)

        blossom.rejectDownloads.set(true)
        val downloadsBeforeForward = blossom.downloadRequests.get()
        val wrapped =
            LocatorlessTimelineRowMarmot(
                delegate = marmot,
                targetGroupIdHex = sourceGroup,
                targetMessageIdHex = sentMessageId,
                strippedImetaTag = strippedTag,
                rejection = parsedRejection,
            )
        val (state, conv) = createBoundController(context, root, marmot, wrapped, accountLabel, sourceGroup, teardown)
        val item = awaitTimelineMessageOnMain(conv, sentMessageId)
        verifyRetainedLiveTimelineRow(wrapped, accountLabel, sourceGroup, conv, item)
        return SeededFixture(
            accountLabel = accountLabel,
            sourceGroup = sourceGroup,
            destinationGroup = destinationGroup,
            sentMessageId = sentMessageId,
            downloadsBeforeForward = downloadsBeforeForward,
            appState = state,
            controller = conv,
            wrapped = wrapped,
        )
    }

    /** Verifies the live timeline row projects the rejection, resolves native retention, and passes live validation. */
    private suspend fun verifyRetainedLiveTimelineRow(
        wrapped: LocatorlessTimelineRowMarmot,
        accountLabel: String,
        sourceGroup: String,
        conv: ConversationController,
        item: dev.ipf.whitenoise.android.state.TimelineMessage,
    ) {
        val probe = probeLiveItemOnMain(conv, item)
        assertTrue(probe.attachments.accepted.isEmpty())
        assertEquals(listOf(0), probe.candidateIndices)
        assertEquals(setOf(0), probe.nativeOnlyIndices)
        assertTrue("native retained probe must settle authoritatively", probe.probe.authoritative)
        assertEquals(setOf(0), probe.probe.available)

        val sourceMessageId = requireNotNull(item.projected?.sourceMessageIdHex)
        val localAsset =
            wrapped
                .attachmentLocalAssets(
                    accountLabel,
                    sourceGroup,
                    listOf(AttachmentLocalTargetFfi(item.record.messageIdHex, sourceMessageId, 0u)),
                ).single()
        val verification = requireNotNull(localAsset.verification)
        assertEquals(AttachmentKindFfi.PNG, verification.kind)
        assertEquals(AttachmentDeclaredMatchFfi.UNRECOGNIZED, verification.declaredMatch)
        assertEquals("", verification.declaredMediaType)

        val eligibility =
            MessageProjector.forwardEligibility(
                message = item.record,
                accepted = probe.attachments.accepted,
                rejected = probe.attachments.rejected,
                retainedLocalOnlyIndices = probe.probe.available,
                nativeSourceMessageIdHex = sourceMessageId,
                nowSeconds = (System.currentTimeMillis() / 1_000L).toULong(),
            )
        val payload = (eligibility as ForwardEligibility.Eligible).payload as ForwardMessagePayload.Media
        assertNull("rejected local-only source must have null reference", payload.attachments.single().reference)
        assertEquals("Retained legacy", payload.caption)
        val liveState =
            withContext(Dispatchers.Main.immediate) {
                conv.validateLiveMediaForwardPayload(payload, allowOffWindowRetained = false)
            }
        assertEquals(ForwardMediaSourceState.Valid, liveState)
    }

    /** Drives the live bubble Forward action and picker confirm, then verifies destination delivery without network. */
    @Suppress("LongParameterList")
    private fun confirmRetainedForwardThroughLivePicker(
        context: android.content.Context,
        seeded: SeededFixture,
        teardown: FixtureTeardownHandle,
        blossom: LoopbackBlossomServer,
        marmot: Marmot,
        pngBytes: ByteArray,
    ) {
        val terminalRef = AtomicReference<ForwardOperationSnapshot?>()
        val collectorJob =
            seeded.appState.mutationsScope.launch(Dispatchers.Main.immediate) {
                seeded.appState.forwarding.state.collect { snapshot ->
                    if (snapshot != null && !snapshot.isActive) {
                        terminalRef.compareAndSet(null, snapshot)
                    }
                }
            }
        try {
            val menuOpen = mutableStateOf(true)
            composeRule.setContent {
                if (teardown.mounted.value) {
                    LiveForwardBubbleHost(
                        appState = seeded.appState,
                        controller = seeded.controller,
                        messageIdHex = seeded.sentMessageId,
                        menuOpen = menuOpen.value,
                        onMenuOpenChange = { menuOpen.value = it },
                    )
                }
            }
            val forwardLabel = context.getString(R.string.forward)
            composeRule.waitUntil(UI_TIMEOUT_MS) {
                composeRule.onAllNodes(hasText(forwardLabel) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(hasText(forwardLabel) and isEnabled()).performClick()
            composeRule.waitUntil(UI_TIMEOUT_MS) {
                composeRule.onAllNodesWithTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG).fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithText("Dest").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Dest").performClick()
            composeRule.waitUntil(UI_TIMEOUT_MS) {
                composeRule
                    .onAllNodes(hasTestTag("forward.confirm") and isEnabled())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled().performClick()

            composeRule.waitUntil(PHASE_TIMEOUT_MS) { terminalRef.get() != null }
            val terminal = requireNotNull(terminalRef.get())
            assertEquals("expected completed forward, got $terminal", ForwardOperationPhase.Completed, terminal.phase)
            assertEquals(
                "local-only forward must never download source over network",
                seeded.downloadsBeforeForward,
                blossom.downloadRequests.get(),
            )
            verifyDeliveredPlaintextWithoutHostCache(seeded, blossom, marmot, pngBytes)
        } finally {
            collectorJob.cancel()
        }
    }

    /** Proves Android's host cache stayed empty and the destination group decrypts the exact original PNG bytes. */
    private fun verifyDeliveredPlaintextWithoutHostCache(
        seeded: SeededFixture,
        blossom: LoopbackBlossomServer,
        marmot: Marmot,
        pngBytes: ByteArray,
    ) {
        runBlocking {
            withTimeout(PHASE_TIMEOUT_MS) {
                val stillUncached =
                    withContext(Dispatchers.Main.immediate) {
                        seeded.controller.hasCachedAttachment(seeded.sentMessageId, 0)
                    }
                assertFalse("Android host cache must stay empty", stillUncached)
                blossom.rejectDownloads.set(false)
                val (deliveredId, deliveredRef) =
                    awaitDestinationMedia(marmot, seeded.accountLabel, seeded.destinationGroup)
                val downloaded =
                    marmot.downloadMedia(seeded.accountLabel, seeded.destinationGroup, deliveredId, deliveredRef)
                assertArrayEquals(pngBytes, downloaded.plaintext)
            }
        }
    }

    /** Creates an account-bound [WhiteNoiseAppState], [ChatsController], and [ConversationController] on Main. */
    @Suppress("LongParameterList")
    private suspend fun createBoundController(
        context: android.content.Context,
        root: File,
        marmot: Marmot,
        wrapped: LocatorlessTimelineRowMarmot,
        accountLabel: String,
        sourceGroup: String,
        teardown: FixtureTeardownHandle,
    ): Pair<WhiteNoiseAppState, ConversationController> {
        val accounts = marmot.listAccounts()
        val groupRecord = marmot.groupDetails(accountLabel, sourceGroup).group
        return withContext(Dispatchers.Main.immediate) {
            val state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(NoOpDrafts),
                    accountIdHexResolver = { null },
                    profileReader = { null },
                    accounts = accounts,
                    activeAccountRef = accountLabel,
                    initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, wrapped),
                ).apply {
                    accountListLoaded = true
                    forwardRequestPersistence.override(
                        SerializedPendingForwardRequestStore(InMemoryPendingForwardRequestStore()),
                    )
                }
            teardown.appState = state
            val chats = ChatsController(state).apply { setChatListHostStarted(true) }
            teardown.chatsController = chats
            state.attachChatsController(chats)
            teardown.chatsBindJob = state.mutationsScope.launch(Dispatchers.Main.immediate) { chats.bind(accountLabel) }
            val conv = ConversationController(state, groupRecord, startOnConstruction = true)
            teardown.controller = conv
            state to conv
        }
    }

    /** Evaluates attachment projection, empty host cache, and real native retention probe on Main. */
    private suspend fun probeLiveItemOnMain(
        conv: ConversationController,
        item: dev.ipf.whitenoise.android.state.TimelineMessage,
    ): ProbeCapture =
        withContext(Dispatchers.Main.immediate) {
            val set = conv.attachmentSetFor(item)
            val candidates = set.forwardLocalCandidateIndices()
            val nativeOnly = set.nativeOnlyForwardCandidateIndices()
            assertFalse(
                "fresh UUID fixture must not be in Android host cache",
                conv.hasCachedAttachment(item.record.messageIdHex, 0),
            )
            val outcome =
                conv.resolveLocalForwardAttachmentIndicesWithStatus(
                    item.record.messageIdHex,
                    candidates,
                    nativeOnly,
                )
            ProbeCapture(set, candidates, nativeOnly, outcome)
        }

    /** Unmounts Compose host, retires live subscriptions/scopes/windows, and closes MDK under [NonCancellable]. */
    @Suppress("TooGenericExceptionCaught")
    private fun teardownFixture(
        teardown: FixtureTeardownHandle,
        marmot: Marmot,
        primaryFailure: Throwable?,
    ) {
        var cleanupFailure: Throwable? = null

        fun recordCleanupFailure(failure: Throwable) {
            val existing = cleanupFailure
            if (existing == null) cleanupFailure = failure else existing.addSuppressed(failure)
        }
        try {
            composeRule.runOnUiThread { teardown.mounted.value = false }
            composeRule.waitForIdle()
        } catch (failure: Throwable) {
            recordCleanupFailure(failure)
        }
        runBlocking<Unit> {
            withContext(NonCancellable) {
                try {
                    val chatWindows = teardown.cancelOwnersOnMain()
                    withTimeout(TEARDOWN_TIMEOUT_MS) { teardown.awaitRetirement(chatWindows) }
                } catch (failure: Throwable) {
                    recordCleanupFailure(failure)
                } finally {
                    try {
                        marmot.shutdownAndClose()
                    } catch (failure: Throwable) {
                        recordCleanupFailure(failure)
                    }
                }
            }
        }
        val failure = cleanupFailure ?: return
        if (primaryFailure != null) primaryFailure.addSuppressed(failure) else throw failure
    }

    private companion object {
        private const val TEARDOWN_TIMEOUT_MS = 10_000L
    }

    /** Holds a seeded native fixture and its bound state/controller/adapter tuple. */
    private data class SeededFixture(
        val accountLabel: String,
        val sourceGroup: String,
        val destinationGroup: String,
        val sentMessageId: String,
        val downloadsBeforeForward: Int,
        val appState: WhiteNoiseAppState,
        val controller: ConversationController,
        val wrapped: LocatorlessTimelineRowMarmot,
    )

    /** Captures attachment projection, derived candidate sets, and native probe outcome from one Main pass. */
    private data class ProbeCapture(
        val attachments: dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet,
        val candidateIndices: List<Int>,
        val nativeOnlyIndices: Set<Int>,
        val probe: dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome,
    )
}
