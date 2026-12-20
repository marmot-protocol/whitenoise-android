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
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.marmotkit.parseMediaImetaTag
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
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
import dev.ipf.whitenoise.android.state.forwardTransport
import dev.ipf.whitenoise.android.state.nativeOnlyForwardCandidateIndices
import dev.ipf.whitenoise.android.state.page
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.resolveLocalForwardAttachmentIndicesWithStatus
import dev.ipf.whitenoise.android.state.timelineRowTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Real packaged-MarmotKit (`libmarmotkit.so`) integration tests proving:
 * 1. Packaged `parseMediaImetaTag` rejects a locator-less `imeta` tag as `MISSING_FIELD`, and an unretained
 *    slot probed via `ConversationController.resolveLocalForwardAttachmentIndicesWithStatus` fails closed as
 *    `ForwardBlockedReason.MalformedAttachment` through `MessageProjector.forwardEligibility`.
 * 2. A real retained PNG in `libmarmotkit.so` paired with that real `MISSING_FIELD` rejection passes the real
 *    `ConversationController.resolveLocalForwardAttachmentIndicesWithStatus` native probe and
 *    `MessageProjector.forwardEligibility`, producing a real local-only `ForwardMessagePayload.Media`
 *    (`reference = null`) that completes end-to-end through `ForwardSession` + `WhiteNoiseAppState.forwardTransport`
 *    while remote downloads return 404 and Android's host cache has no entry for the fixture.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class RetainedLocalForwardFfiIntegrationTest {
    /** Proves real packaged parser rejects locator-less `imeta` and unretained slots fail closed in eligibility. */
    @Test
    @Suppress("LongMethod")
    fun locatorlessImetaIsRejectedByPackagedParserAndUnretainedSlotFailsClosed() =
        runBlocking {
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
                            attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                        )
                    Marmot.newWithConfiguration(root.absolutePath, relays, options).use { marmot ->
                        try {
                            withTimeout(PHASE_TIMEOUT_MS) {
                                marmot.start()
                                val accountLabel = marmot.createIdentity(relays, relays).label
                                val groupId =
                                    marmot
                                        .createGroup(accountLabel, "Reject Group", emptyList(), null)
                                        .requireCreatedGroupId()
                                val sentMessageId =
                                    marmot.sendText(accountLabel, groupId, "Unretained text").messageIds.single()
                                val accounts = marmot.listAccounts()
                                val groupRecord = marmot.groupDetails(accountLabel, groupId).group
                                var appState: WhiteNoiseAppState? = null
                                var controller: ConversationController? = null
                                try {
                                    val state =
                                        withContext(Dispatchers.Main.immediate) {
                                            WhiteNoiseAppState(
                                                context = context,
                                                draftStore = DraftStore(NoOpDrafts),
                                                accountIdHexResolver = { null },
                                                accounts = accounts,
                                                activeAccountRef = accountLabel,
                                                initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, marmot),
                                            ).also { appState = it }
                                        }
                                    val conv =
                                        withContext(Dispatchers.Main.immediate) {
                                            ConversationController(state, groupRecord, startOnConstruction = true)
                                                .also { controller = it }
                                        }
                                    val item = awaitTimelineMessageOnMain(conv, sentMessageId)
                                    val locatorlessTag = MessageTagFfi(locatorlessImetaValues())
                                    val rejectedItem =
                                        item.copy(
                                            record = item.record.copy(tags = item.record.tags + locatorlessTag),
                                            projected =
                                                requireNotNull(item.projected).copy(
                                                    tags = item.record.tags + locatorlessTag,
                                                    media = listOf(MediaAttachmentOutcomeFfi.Rejected(0u, rejection)),
                                                ),
                                        )
                                    val capture =
                                        withContext(Dispatchers.Main.immediate) {
                                            val set = conv.attachmentSetFor(rejectedItem)
                                            val candidates = set.forwardLocalCandidateIndices()
                                            val nativeOnly = set.nativeOnlyForwardCandidateIndices()
                                            assertFalse(conv.hasCachedAttachment(rejectedItem.record.messageIdHex, 0))
                                            val outcome =
                                                conv.resolveLocalForwardAttachmentIndicesWithStatus(
                                                    rejectedItem.record.messageIdHex,
                                                    candidates,
                                                    nativeOnly,
                                                )
                                            ProbeCapture(set, candidates, nativeOnly, outcome)
                                        }
                                    assertTrue(capture.attachments.accepted.isEmpty())
                                    assertEquals(listOf(0), capture.candidateIndices)
                                    assertEquals(setOf(0), capture.nativeOnlyIndices)
                                    assertTrue(
                                        "unretained native probe must settle authoritatively",
                                        capture.probe.authoritative,
                                    )
                                    assertTrue(
                                        "unretained slot must report empty availability",
                                        capture.probe.available.isEmpty(),
                                    )

                                    val eligibility =
                                        MessageProjector.forwardEligibility(
                                            message = rejectedItem.record,
                                            accepted = capture.attachments.accepted,
                                            rejected = capture.attachments.rejected,
                                            retainedLocalOnlyIndices = capture.probe.available,
                                            nativeSourceMessageIdHex = rejectedItem.projected?.sourceMessageIdHex,
                                            nowSeconds = (System.currentTimeMillis() / 1_000L).toULong(),
                                        )
                                    assertEquals(
                                        ForwardEligibility.Blocked(ForwardBlockedReason.MalformedAttachment),
                                        eligibility,
                                    )
                                } finally {
                                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                                        controller?.onCleared()
                                        appState?.mutationsScope?.cancel()
                                    }
                                }
                            }
                        } finally {
                            withContext(NonCancellable) { marmot.shutdownAndClose() }
                        }
                    }
                }
            } finally {
                root.deleteRecursively()
            }
        }

    /** Proves a retained PNG passes real native probe, eligibility (`reference = null`), and `ForwardSession`. */
    @Test
    @Suppress("LongMethod")
    fun retainedPhotoPassesNativeProbeEligibilityAndForwardsWithoutNetworkOrHostCache() =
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
                            try {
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
                                    var appState: WhiteNoiseAppState? = null
                                    var controller: ConversationController? = null
                                    var sessionScope: CoroutineScope? = null
                                    try {
                                        val state =
                                            withContext(Dispatchers.Main.immediate) {
                                                WhiteNoiseAppState(
                                                    context = context,
                                                    draftStore = DraftStore(NoOpDrafts),
                                                    accountIdHexResolver = { null },
                                                    accounts = accounts,
                                                    activeAccountRef = accountLabel,
                                                    initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, marmot),
                                                ).also { appState = it }
                                            }
                                        val conv =
                                            withContext(Dispatchers.Main.immediate) {
                                                ConversationController(state, groupRecord, startOnConstruction = true)
                                                    .also { controller = it }
                                            }
                                        val scope =
                                            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                                                .also { sessionScope = it }
                                        val item = awaitTimelineMessageOnMain(conv, sentMessageId)
                                        // Read the full persisted inner-event imeta tag (conversation-window rows omit
                                        // raw chat imeta tags), prove it parses with a locator, then strip its
                                        // locators and parse via packaged MDK (pinned MDK 0.24.0-rc.5 has no public
                                        // send API that persists both a locator-less imeta and retained native bytes).
                                        val projectedRow = requireNotNull(item.projected)
                                        val sourceEpoch = projectedRow.sourceEpoch ?: 1uL
                                        val persistedTags =
                                            requireNotNull(
                                                marmot.timelineRowTags(accountLabel, sourceGroup, sentMessageId),
                                            )
                                        val originalImeta =
                                            persistedTags.first { it.values.firstOrNull() == "imeta" }
                                        val parsedOriginal = parseMediaImetaTag(originalImeta, sourceEpoch)
                                        assertTrue(
                                            "persisted imeta must parse with at least one locator before stripping",
                                            parsedOriginal.locators.isNotEmpty(),
                                        )
                                        val strippedTag = stripLocatorsFromImeta(originalImeta)
                                        assertTrue(
                                            "stripping locators must remove at least one locator field",
                                            strippedTag.values.size < originalImeta.values.size,
                                        )
                                        val parsedRejection = parseLocatorlessImetaRejection(strippedTag, sourceEpoch)
                                        assertEquals(
                                            MediaAttachmentRejectionKindFfi.MISSING_FIELD,
                                            parsedRejection.kind,
                                        )
                                        val updatedTags =
                                            persistedTags.map { tag ->
                                                if (tag.values.firstOrNull() == "imeta") strippedTag else tag
                                            }
                                        val rejectedItem =
                                            item.copy(
                                                record = item.record.copy(tags = updatedTags),
                                                projected =
                                                    projectedRow.copy(
                                                        tags = updatedTags,
                                                        media =
                                                            listOf(
                                                                MediaAttachmentOutcomeFfi.Rejected(0u, parsedRejection),
                                                            ),
                                                    ),
                                            )
                                        val capture =
                                            withContext(Dispatchers.Main.immediate) {
                                                val set = conv.attachmentSetFor(rejectedItem)
                                                val candidates = set.forwardLocalCandidateIndices()
                                                val nativeOnly = set.nativeOnlyForwardCandidateIndices()
                                                assertFalse(
                                                    "fresh UUID fixture must not be in Android host cache",
                                                    conv.hasCachedAttachment(rejectedItem.record.messageIdHex, 0),
                                                )
                                                val outcome =
                                                    conv.resolveLocalForwardAttachmentIndicesWithStatus(
                                                        rejectedItem.record.messageIdHex,
                                                        candidates,
                                                        nativeOnly,
                                                    )
                                                ProbeCapture(set, candidates, nativeOnly, outcome)
                                            }
                                        assertTrue(capture.attachments.accepted.isEmpty())
                                        assertEquals(listOf(0), capture.candidateIndices)
                                        assertEquals(setOf(0), capture.nativeOnlyIndices)
                                        assertTrue(
                                            "native retained probe must settle authoritatively",
                                            capture.probe.authoritative,
                                        )
                                        assertEquals(setOf(0), capture.probe.available)

                                        val sourceMessageId = requireNotNull(rejectedItem.projected?.sourceMessageIdHex)
                                        val localAsset =
                                            marmot
                                                .attachmentLocalAssets(
                                                    accountLabel,
                                                    sourceGroup,
                                                    listOf(
                                                        AttachmentLocalTargetFfi(
                                                            messageIdHex = rejectedItem.record.messageIdHex,
                                                            sourceMessageIdHex = sourceMessageId,
                                                            attachmentIndex = 0u,
                                                        ),
                                                    ),
                                                ).single()
                                        assertEquals(
                                            AttachmentKindFfi.PNG,
                                            requireNotNull(localAsset.verification).kind,
                                        )

                                        val eligibility =
                                            MessageProjector.forwardEligibility(
                                                message = rejectedItem.record,
                                                accepted = capture.attachments.accepted,
                                                rejected = capture.attachments.rejected,
                                                retainedLocalOnlyIndices = capture.probe.available,
                                                nativeSourceMessageIdHex = sourceMessageId,
                                                nowSeconds = (System.currentTimeMillis() / 1_000L).toULong(),
                                            )
                                        val eligible = eligibility as ForwardEligibility.Eligible
                                        val payload = eligible.payload as ForwardMessagePayload.Media
                                        val source = payload.attachments.single()
                                        assertNull(
                                            "rejected local-only source must have null reference",
                                            source.reference,
                                        )
                                        assertEquals("Retained legacy", payload.caption)

                                        val snapshot =
                                            withContext(Dispatchers.Main.immediate) {
                                                val transport =
                                                    state.forwardTransport(
                                                        sourceAccount = accountLabel,
                                                        account = accountLabel,
                                                    )
                                                val session =
                                                    ForwardSession(
                                                        scope = scope,
                                                        messages = listOf(payload),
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

                                        blossom.rejectDownloads.set(false)
                                        val (deliveredId, deliveredRef) =
                                            awaitDestinationMedia(marmot, accountLabel, destinationGroup)
                                        val downloaded =
                                            marmot.downloadMedia(
                                                accountLabel,
                                                destinationGroup,
                                                deliveredId,
                                                deliveredRef,
                                            )
                                        assertArrayEquals(pngBytes, downloaded.plaintext)
                                    } finally {
                                        sessionScope?.cancel()
                                        withContext(NonCancellable + Dispatchers.Main.immediate) {
                                            controller?.onCleared()
                                            appState?.mutationsScope?.cancel()
                                        }
                                    }
                                }
                            } finally {
                                withContext(NonCancellable) { marmot.shutdownAndClose() }
                            }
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

    /** Calls packaged `parseMediaImetaTag` on a locator-less `imeta` tag and returns its real rejection value. */
    private fun parseLocatorlessImetaRejection(
        tag: MessageTagFfi = MessageTagFfi(locatorlessImetaValues()),
        sourceEpoch: ULong = 1uL,
    ): MediaAttachmentRejectionFfi {
        val failure = runCatching { parseMediaImetaTag(tag, sourceEpoch) }.exceptionOrNull()
        assertTrue(
            "Expected packaged MarmotKit parser to reject locator-less imeta; got $failure",
            failure is MarmotKitException.MediaAttachmentRejected,
        )
        val rejected = failure as MarmotKitException.MediaAttachmentRejected
        return MediaAttachmentRejectionFfi(kind = rejected.kind, detail = rejected.message.orEmpty())
    }

    /** Removes all locator entries (`url`/`locator`) from an uploaded `imeta` tag while keeping hashes and metadata. */
    private fun stripLocatorsFromImeta(tag: MessageTagFfi): MessageTagFfi =
        MessageTagFfi(tag.values.filterNot { it.startsWith("url ") || it.startsWith("locator ") })

    /** Captures attachment projection, derived candidate sets and native probe outcome from one Main-thread pass. */
    private data class ProbeCapture(
        val attachments: dev.ipf.whitenoise.android.ui.conversation.messages.MessageAttachmentSet,
        val candidateIndices: List<Int>,
        val nativeOnlyIndices: Set<Int>,
        val probe: dev.ipf.whitenoise.android.state.ForwardLocalProbeOutcome,
    )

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
