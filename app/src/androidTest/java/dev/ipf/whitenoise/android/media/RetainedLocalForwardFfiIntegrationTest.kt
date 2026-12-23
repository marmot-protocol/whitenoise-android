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
import dev.ipf.marmotkit.AttachmentControlFfi
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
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
import dev.ipf.whitenoise.android.state.SerializedPendingForwardRequestStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentSetFor
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.nativeOnlyForwardCandidateIndices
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
 * Real packaged-MarmotKit (`libmarmotkit.so`) integration tests with zero timeline-row adapters:
 * 1. Packaged `parseMediaImetaTag` and the unwrapped native timeline both reject a locator-less `imeta` row as
 *    `MISSING_FIELD`. After removing its native retained body via `controlAttachment(REMOVE)`, the slot fails closed
 *    as `ForwardBlockedReason.MalformedAttachment` and the live bubble action menu keeps Forward disabled.
 * 2. Reopening an unwrapped `Marmot` runtime over a native database holding a locator-free timeline row and its real
 *    retained PNG delivers `Rejected(MISSING_FIELD)` directly from the native timeline, resolves `PNG` +
 *    `UNRECOGNIZED` directly from `attachmentLocalAssets`, unlocks the live bubble's Forward action, confirms through
 *    `ForwardMessagePickerFullScreen` while Android's host cache stays empty and source downloads return 404, and
 *    delivers intact plaintext bytes to the destination group.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class RetainedLocalForwardFfiIntegrationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Proves a locator-free native timeline row with no retained bytes fails closed and keeps Forward disabled. */
    @Test
    fun locatorlessImetaIsRejectedByPackagedParserAndUnretainedSlotFailsClosed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val rejection = parseLocatorlessImetaRejection()
        assertEquals(MediaAttachmentRejectionKindFfi.MISSING_FIELD, rejection.kind)
        val pngBytes = Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
        val root = File(context.cacheDir, "retained-reject-ffi-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            runWithLoopbackServers { relays, blossom, secretStore ->
                val seed =
                    runBlocking {
                        withTimeout(PHASE_TIMEOUT_MS) {
                            seedClosedNativeLocatorlessDatabase(
                                root = root,
                                relays = relays,
                                blossom = blossom,
                                secretStore = secretStore,
                                pngBytes = pngBytes,
                                createDestinationGroup = false,
                            )
                        }
                    }
                blossom.rejectDownloads.set(true)
                openLoopbackMediaMarmot(root, relays, blossom, secretStore).use { marmot ->
                    val teardown = FixtureTeardownHandle()
                    var primaryFailure: Throwable? = null
                    try {
                        val observer = ReadOnlyAttachmentProbeObserverMarmot(marmot, seed.sourceGroup)
                        val seeded =
                            runBlocking {
                                withTimeout(PHASE_TIMEOUT_MS) {
                                    bindUnretainedNativeFixture(context, root, marmot, observer, seed, teardown)
                                }
                            }
                        verifyUnretainedBubbleBlocksLiveForward(context, seeded, observer, teardown)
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

    /** Proves an unwrapped locator-free native row confirms live and forwards without network or host cache. */
    @Test
    fun retainedPhotoPassesNativeProbeEligibilityAndForwardsWithoutNetworkOrHostCache() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        MarmotAndroid.initialize(context)
        val pngBytes = Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
        val root = File(context.cacheDir, "retained-forward-ffi-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            runWithLoopbackServers { relays, blossom, secretStore ->
                val seed =
                    runBlocking {
                        withTimeout(PHASE_TIMEOUT_MS) {
                            seedClosedNativeLocatorlessDatabase(
                                root = root,
                                relays = relays,
                                blossom = blossom,
                                secretStore = secretStore,
                                pngBytes = pngBytes,
                                createDestinationGroup = true,
                            )
                        }
                    }
                blossom.rejectDownloads.set(true)
                val downloadsBeforeForward = blossom.downloadRequests.get()
                openLoopbackMediaMarmot(root, relays, blossom, secretStore).use { marmot ->
                    val teardown = FixtureTeardownHandle()
                    var primaryFailure: Throwable? = null
                    try {
                        val seeded =
                            runBlocking {
                                withTimeout(PHASE_TIMEOUT_MS) {
                                    bindRetainedNativeFixture(
                                        context = context,
                                        root = root,
                                        marmot = marmot,
                                        seed = seed,
                                        downloadsBeforeForward = downloadsBeforeForward,
                                        pngSize = pngBytes.size,
                                        teardown = teardown,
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
            }
        } finally {
            root.deleteRecursively()
        }
    }

    /** Removes the native retained body via MDK, binds the live controller, and asserts fail-closed eligibility. */
    @Suppress("LongParameterList")
    private suspend fun bindUnretainedNativeFixture(
        context: android.content.Context,
        root: File,
        marmot: Marmot,
        observer: ReadOnlyAttachmentProbeObserverMarmot,
        seed: NativeLocatorlessDatabaseSeed,
        teardown: FixtureTeardownHandle,
    ): SeededFixture {
        marmot.start()
        val target = AttachmentLocalTargetFfi(seed.sentMessageId, seed.sourceMessageId, 0u)
        val retainedRef =
            requireNotNull(
                marmot.attachmentLocalAssets(seed.accountLabel, seed.sourceGroup, listOf(target)).single().reference,
            ) { "Expected native retained asset before removal" }
        assertTrue(
            "Native attachment removal must succeed",
            marmot.controlAttachment(seed.accountLabel, retainedRef, AttachmentControlFfi.REMOVE),
        )
        assertNull(
            "Removed native attachment must report null reference",
            marmot.attachmentLocalAssets(seed.accountLabel, seed.sourceGroup, listOf(target)).single().reference,
        )
        val (state, conv) =
            createBoundController(context, root, marmot, observer, seed.accountLabel, seed.sourceGroup, teardown)
        val item = awaitTimelineMessageOnMain(conv, seed.sentMessageId)
        assertNativeMissingFieldRejection(item)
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
        return SeededFixture(seed.accountLabel, seed.sourceGroup, "", seed.sentMessageId, 0, state, conv)
    }

    /** Mounts the live bubble and verifies an unretained locator-free slot keeps Forward disabled after live probe. */
    private fun verifyUnretainedBubbleBlocksLiveForward(
        context: android.content.Context,
        seeded: SeededFixture,
        observer: ReadOnlyAttachmentProbeObserverMarmot,
        teardown: FixtureTeardownHandle,
    ) {
        val menuOpen = mutableStateOf(true)
        val probesBeforeMount = observer.localAssetProbeCompletions.get()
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
            observer.localAssetProbeCompletions.get() > probesBeforeMount &&
                composeRule.onAllNodesWithText(forwardLabel).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(forwardLabel).assertIsNotEnabled()
    }

    /** Binds an unwrapped `Marmot` over the locator-free database and verifies native timeline + asset probes. */
    @Suppress("LongParameterList")
    private suspend fun bindRetainedNativeFixture(
        context: android.content.Context,
        root: File,
        marmot: Marmot,
        seed: NativeLocatorlessDatabaseSeed,
        downloadsBeforeForward: Int,
        pngSize: Int,
        teardown: FixtureTeardownHandle,
    ): SeededFixture {
        marmot.start()
        val (state, conv) =
            createBoundController(context, root, marmot, marmot, seed.accountLabel, seed.sourceGroup, teardown)
        val item = awaitTimelineMessageOnMain(conv, seed.sentMessageId)
        assertNativeMissingFieldRejection(item)
        verifyRetainedLiveTimelineRow(marmot, seed.accountLabel, seed.sourceGroup, pngSize, conv, item)
        return SeededFixture(
            accountLabel = seed.accountLabel,
            sourceGroup = seed.sourceGroup,
            destinationGroup = seed.destinationGroup,
            sentMessageId = seed.sentMessageId,
            downloadsBeforeForward = downloadsBeforeForward,
            appState = state,
            controller = conv,
        )
    }

    /** Asserts the real unwrapped native timeline row itself projected `Rejected(MISSING_FIELD)`. */
    private fun assertNativeMissingFieldRejection(item: dev.ipf.whitenoise.android.state.TimelineMessage) {
        val media = requireNotNull(item.projected?.media) { "Expected projected native timeline media outcomes" }
        assertEquals("Expected single attachment outcome on native row", 1, media.size)
        val outcome = media.single() as? MediaAttachmentOutcomeFfi.Rejected
        assertEquals(
            "Expected unwrapped native timeline to reject locator-free imeta as MISSING_FIELD",
            MediaAttachmentRejectionKindFfi.MISSING_FIELD,
            outcome?.rejection?.kind,
        )
    }

    /** Verifies unwrapped native projection, `attachmentLocalAssets` PNG verification, and live validation. */
    @Suppress("LongParameterList")
    private suspend fun verifyRetainedLiveTimelineRow(
        marmot: Marmot,
        accountLabel: String,
        sourceGroup: String,
        pngSize: Int,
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
            marmot
                .attachmentLocalAssets(
                    accountLabel,
                    sourceGroup,
                    listOf(AttachmentLocalTargetFfi(item.record.messageIdHex, sourceMessageId, 0u)),
                ).single()
        assertEquals(pngSize.toULong(), localAsset.byteCount)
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
        runtimeClient: MarmotInterface,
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
                    initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, runtimeClient),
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

    /** Holds a seeded native fixture and its bound state/controller tuple. */
    private data class SeededFixture(
        val accountLabel: String,
        val sourceGroup: String,
        val destinationGroup: String,
        val sentMessageId: String,
        val downloadsBeforeForward: Int,
        val appState: WhiteNoiseAppState,
        val controller: ConversationController,
    )

    /** Captures attachment projection, derived candidate sets, and native probe outcome from one Main pass. */
    private data class ProbeCapture(
        val attachments: dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet,
        val candidateIndices: List<Int>,
        val nativeOnlyIndices: Set<Int>,
        val probe: dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome,
    )
}
