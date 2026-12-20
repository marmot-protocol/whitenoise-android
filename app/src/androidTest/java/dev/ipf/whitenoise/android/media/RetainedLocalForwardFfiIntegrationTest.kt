package dev.ipf.whitenoise.android.media

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.marmotkit.parseMediaImetaTag
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.ForwardOperationPhase
import dev.ipf.whitenoise.android.state.ForwardSession
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.attachmentSetFor
import dev.ipf.whitenoise.android.state.forwardLocalCandidateIndices
import dev.ipf.whitenoise.android.state.forwardNativeOnlyCandidateIndices
import dev.ipf.whitenoise.android.state.forwardTransport
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Real packaged-MarmotKit integration tests proving:
 * 1. Locator-less `imeta` tags are rejected as `MediaAttachmentOutcomeFfi.Rejected(MISSING_FIELD)` by real
 *    `libmarmotkit.so` (both `parseMediaImetaTag` and live `Marmot` timeline projection), classified as
 *    `nativeOnly` local candidates, and fail closed as `MalformedAttachment` when unretained.
 * 2. Retained local-only forwarding (`ForwardAttachmentSource(reference = null)`) materializes verified bytes
 *    strictly from real `libmarmotkit.so` (`openNativeAttachment` + `requireForwardableLocalOnly` +
 *    `prepareLocalOnly`) and completes end-to-end through `ForwardSession` + `WhiteNoiseAppState.forwardTransport`
 *    while remote downloads return 404 and Android's host cache has no entry for the fixture.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class RetainedLocalForwardFfiIntegrationTest {
    /** Proves real packaged MarmotKit rejects locator-less `imeta` and fails closed when unretained. */
    @Test
    @Suppress("LongMethod")
    fun locatorlessImetaIsRejectedByPackagedParserAndFailsClosedInConversationController() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            assertLocatorlessImetaIsRejectedByPackagedParser()

            val root = File(context.cacheDir, "retained-reject-ffi-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                LoopbackNostrRelay().use { relay ->
                    val relays = listOf(relay.url)
                    val options =
                        MarmotOptions(
                            deployment = marmotDeploymentWhiteNoise(),
                            relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                            attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                        )
                    Marmot.newWithConfiguration(root.absolutePath, relays, options).use { marmot ->
                        withTimeout(PHASE_TIMEOUT_MS) {
                            marmot.start()
                            val accountLabel = marmot.createIdentity(relays, relays).label
                            val groupId =
                                marmot
                                    .createGroup(accountLabel, "Reject Group", emptyList(), null)
                                    .requireCreatedGroupId()
                            val sent =
                                marmot.sendCustomEvent(
                                    accountRef = accountLabel,
                                    groupIdHex = groupId,
                                    kind = 9uL,
                                    tags = listOf(locatorlessImetaValues()),
                                    content = "Unretained legacy photo",
                                )
                            val sentMessageId = sent.messageIds.single()
                            val accounts = marmot.listAccounts()
                            val groupRecord = marmot.groupDetails(accountLabel, groupId).group
                            val appState =
                                withContext(Dispatchers.Main.immediate) {
                                    WhiteNoiseAppState(
                                        context = context,
                                        draftStore = DraftStore(NoOpDrafts),
                                        accountIdHexResolver = { null },
                                        accounts = accounts,
                                        activeAccountRef = accountLabel,
                                        initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, marmot),
                                    )
                                }
                            val controller =
                                withContext(Dispatchers.Main.immediate) {
                                    ConversationController(appState, groupRecord, startOnConstruction = true)
                                }
                            try {
                                val item = awaitTimelineMessageOnMain(controller, sentMessageId)
                                val snapshot =
                                    withContext(Dispatchers.Main.immediate) {
                                        MainSnapshot(
                                            attachments = controller.attachmentSetFor(item),
                                            candidates = controller.forwardLocalCandidateIndices(item),
                                            nativeOnly = controller.forwardNativeOnlyCandidateIndices(item),
                                            hasHost = controller.hasCachedAttachment(item.record.messageIdHex, 0),
                                        )
                                    }
                                assertTrue(
                                    "locator-less imeta must have no accepted ref",
                                    snapshot.attachments.accepted.isEmpty(),
                                )
                                val rejected = snapshot.attachments.rejected.single()
                                assertEquals(MediaAttachmentRejectionKindFfi.MISSING_FIELD, rejected.value.kind)
                                assertEquals(listOf(0), snapshot.candidates)
                                assertEquals(setOf(0), snapshot.nativeOnly)
                                assertFalse("fresh fixture must not exist in host cache", snapshot.hasHost)

                                val probe =
                                    controller.resolveLocalForwardAttachmentIndicesWithStatus(
                                        item.record.messageIdHex,
                                        snapshot.candidates,
                                        snapshot.nativeOnly,
                                    )
                                assertTrue("unretained native probe must settle authoritatively", probe.authoritative)
                                assertTrue(
                                    "unretained rejected slot must not report available",
                                    probe.available.isEmpty(),
                                )

                                val eligibility =
                                    MessageProjector.forwardEligibility(
                                        message = item.record,
                                        accepted = snapshot.attachments.accepted,
                                        rejected = snapshot.attachments.rejected,
                                        retainedLocalOnlyIndices = probe.available,
                                        nativeSourceMessageIdHex = item.projected?.sourceMessageIdHex,
                                        nowSeconds = (System.currentTimeMillis() / 1_000L).toULong(),
                                    )
                                assertEquals(
                                    ForwardEligibility.Blocked(ForwardBlockedReason.MalformedAttachment),
                                    eligibility,
                                )
                            } finally {
                                withContext(Dispatchers.Main.immediate) {
                                    controller.onCleared()
                                    appState.mutationsScope.cancel()
                                }
                            }
                        }
                        marmot.shutdownAndClose()
                    }
                }
            } finally {
                root.deleteRecursively()
            }
        }

    /** Proves local-only retained forwarding completes through real MarmotKit without network or host cache. */
    @Test
    @Suppress("LongMethod")
    fun retainedPhotoForwardsEndToEndFromMarmotKitWithoutNetworkOrHostCache() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val pngBytes = Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
            val root = File(context.cacheDir, "retained-forward-ffi-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                LoopbackNostrRelay().use { relay ->
                    LoopbackBlossomServer().use { blossom ->
                        val relays = listOf(relay.url)
                        val options =
                            MarmotOptions(
                                deployment =
                                    marmotDeploymentWhiteNoise().copy(
                                        newGroupMediaEndpoints = listOf(blossom.baseUrl),
                                    ),
                                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                                attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                            )
                        Marmot.newWithConfiguration(root.absolutePath, relays, options).use { marmot ->
                            withTimeout(PHASE_TIMEOUT_MS) {
                                marmot.start()
                                val accountLabel = marmot.createIdentity(relays, relays).label
                                val sourceGroup =
                                    marmot
                                        .createGroup(accountLabel, "Source", emptyList(), null)
                                        .requireCreatedGroupId()
                                val destinationGroup =
                                    marmot
                                        .createGroup(accountLabel, "Dest", emptyList(), null)
                                        .requireCreatedGroupId()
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

                                // Block remote GET/HEAD so forwarding can only succeed from MDK retention.
                                blossom.rejectDownloads.set(true)
                                val downloadsBeforeForward = blossom.downloadRequests.get()

                                val accounts = marmot.listAccounts()
                                val groupRecord = marmot.groupDetails(accountLabel, sourceGroup).group
                                val appState =
                                    withContext(Dispatchers.Main.immediate) {
                                        WhiteNoiseAppState(
                                            context = context,
                                            draftStore = DraftStore(NoOpDrafts),
                                            accountIdHexResolver = { null },
                                            accounts = accounts,
                                            activeAccountRef = accountLabel,
                                            initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, marmot),
                                        )
                                    }
                                val controller =
                                    withContext(Dispatchers.Main.immediate) {
                                        ConversationController(appState, groupRecord, startOnConstruction = true)
                                    }
                                val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                                try {
                                    val item = awaitTimelineMessageOnMain(controller, sentMessageId)
                                    val hasHostCache =
                                        withContext(Dispatchers.Main.immediate) {
                                            controller.hasCachedAttachment(item.record.messageIdHex, 0)
                                        }
                                    assertFalse("fresh UUID fixture must not be in Android host cache", hasHostCache)

                                    val sourceMessageId = requireNotNull(item.projected?.sourceMessageIdHex)
                                    val target =
                                        AttachmentLocalTargetFfi(
                                            messageIdHex = item.record.messageIdHex,
                                            sourceMessageIdHex = sourceMessageId,
                                            attachmentIndex = 0u,
                                        )
                                    val localAsset =
                                        marmot
                                            .attachmentLocalAssets(accountLabel, sourceGroup, listOf(target))
                                            .single()
                                    val verification = requireNotNull(localAsset.verification)
                                    assertEquals(AttachmentKindFfi.PNG, verification.kind)
                                    assertTrue(
                                        "real retained PNG must pass local-only check",
                                        verification.canForwardLocalOnly(),
                                    )

                                    // Forward as a local-only payload (reference = null) via production transport.
                                    val localOnlyPayload =
                                        ForwardMessagePayload.Media(
                                            sourceGroupIdHex = sourceGroup,
                                            sourceMessageIdHex = item.record.messageIdHex,
                                            caption = "Retained legacy",
                                            attachments =
                                                listOf(
                                                    ForwardAttachmentSource(
                                                        attachmentIndex = 0,
                                                        reference = null,
                                                        nativeSourceMessageIdHex = sourceMessageId,
                                                    ),
                                                ),
                                        )
                                    val snapshot =
                                        withContext(Dispatchers.Main.immediate) {
                                            val transport =
                                                appState.forwardTransport(
                                                    sourceAccount = accountLabel,
                                                    account = accountLabel,
                                                )
                                            val session =
                                                ForwardSession(
                                                    scope = sessionScope,
                                                    messages = listOf(localOnlyPayload),
                                                    targetGroupIds = listOf(destinationGroup),
                                                    transport = transport,
                                                )
                                            session.start()
                                            session.state.first { !it.isActive }
                                        }
                                    assertEquals(ForwardOperationPhase.Completed, snapshot.phase)
                                    assertEquals(
                                        "local-only forward must never download source over network",
                                        downloadsBeforeForward,
                                        blossom.downloadRequests.get(),
                                    )

                                    // Re-enable downloads only to verify the freshly uploaded destination bytes.
                                    blossom.rejectDownloads.set(false)
                                    val (deliveredId, deliveredRef) =
                                        awaitDestinationMedia(marmot, accountLabel, destinationGroup)
                                    val downloaded =
                                        marmot.downloadMedia(accountLabel, destinationGroup, deliveredId, deliveredRef)
                                    assertArrayEquals(pngBytes, downloaded.plaintext)
                                } finally {
                                    sessionScope.cancel()
                                    withContext(Dispatchers.Main.immediate) {
                                        controller.onCleared()
                                        appState.mutationsScope.cancel()
                                    }
                                }
                            }
                            marmot.shutdownAndClose()
                        }
                    }
                }
            } finally {
                root.deleteRecursively()
            }
        }

    /** Polls [controller] strictly on the Main dispatcher until [messageIdHex] appears in its timeline. */
    private suspend fun awaitTimelineMessageOnMain(
        controller: ConversationController,
        messageIdHex: String,
    ): dev.ipf.whitenoise.android.state.TimelineMessage {
        while (true) {
            val found =
                withContext(Dispatchers.Main.immediate) {
                    controller.timeline.firstOrNull { it.record.messageIdHex.equals(messageIdHex, ignoreCase = true) }
                }
            if (found != null) return found
            delay(50L)
        }
    }

    /** Polls [destinationGroup] until the forwarded media row arrives with its accepted reference. */
    private suspend fun awaitDestinationMedia(
        marmot: Marmot,
        accountLabel: String,
        destinationGroup: String,
    ): Pair<String, dev.ipf.marmotkit.MediaAttachmentReferenceFfi> {
        while (true) {
            val destRows =
                marmot
                    .timelineMessages(
                        accountLabel,
                        TimelineMessageQueryFfi.page(
                            groupIdHex = destinationGroup,
                            search = null,
                            before = null,
                            beforeMessageId = null,
                            after = null,
                            afterMessageId = null,
                            limit = 20u,
                        ),
                    ).messages
            val row = destRows.firstOrNull { MessageAttachments.acceptedReferences(it.media).isNotEmpty() }
            if (row != null) return row.messageIdHex to MessageAttachments.acceptedReferences(row.media).single()
            delay(50L)
        }
    }

    /** Proves the pinned MarmotKit parser still rejects a locator-less `imeta` tag as `MISSING_FIELD`. */
    private fun assertLocatorlessImetaIsRejectedByPackagedParser() {
        val failure =
            runCatching { parseMediaImetaTag(MessageTagFfi(locatorlessImetaValues()), 1uL) }.exceptionOrNull()
        assertTrue(
            "Expected packaged MarmotKit parser to reject locator-less imeta; got $failure",
            failure is MarmotKitException.MediaAttachmentRejected,
        )
        assertEquals(
            MediaAttachmentRejectionKindFfi.MISSING_FIELD,
            (failure as MarmotKitException.MediaAttachmentRejected).kind,
        )
    }

    /** Returns a valid-hash V2 `imeta` tag omitting all locators. */
    private fun locatorlessImetaValues(): List<String> =
        listOf(
            "imeta",
            "v encrypted-media-v2",
            "ciphertext_sha256 ${"11".repeat(32)}",
            "plaintext_sha256 ${"22".repeat(32)}",
            "nonce ${"33".repeat(12)}",
            "m image/png",
            "filename legacy.png",
        )

    /** Typed holder for returning Main-thread controller snapshots cleanly. */
    private data class MainSnapshot(
        val attachments: dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet,
        val candidates: List<Int>,
        val nativeOnly: Set<Int>,
        val hasHost: Boolean,
    )

    /** No-op draft persistence so this isolated fixture never touches app preferences. */
    private object NoOpDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val PHASE_TIMEOUT_MS = 120_000L
        const val ONE_PIXEL_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    }
}
