package dev.ipf.whitenoise.android.media

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AttachmentAcquisitionModeFfi
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MediaUploadAttachmentRequestFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.marmotkit.parseMediaImetaTag
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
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
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.PreparedForwardMessage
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.UUID

/**
 * Real packaged-MarmotKit regression proving that a retained photo whose wire descriptor fails MarmotKit's strict
 * parser (keeping remote descriptor validation intact) is still projected, probed via `attachmentLocalAssets`,
 * enabled for Forward after Android's host caches are cleared, and materialized into a complete forward.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class RetainedLocalForwardFfiIntegrationTest {
    /** Verifies real MarmotKit locator rejection AND end-to-end local-only forwarding from retained bytes. */
    @Test
    @Suppress("LongMethod") // Single auditable native seed -> reopen -> cache clear -> probe -> forward sequence.
    fun retainedPhotoRejectedByRealMarmotKitTimelineCompletesForwardAfterHostCacheClear() =
        runBlocking {
            assertLocatorlessImetaIsRejectedByPackagedParser()

            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = File(context.cacheDir, "retained-local-forward-${UUID.randomUUID()}").apply { mkdirs() }
            val pngBytes = Base64.getDecoder().decode(ONE_PIXEL_PNG_BASE64)
            try {
                LoopbackNostrRelay().use { relay ->
                    LoopbackBlossomServer().use { blossom ->
                        val relays = listOf(relay.url)
                        val seedOptions =
                            MarmotOptions(
                                deployment =
                                    marmotDeploymentWhiteNoise().copy(
                                        newGroupMediaEndpoints = listOf(blossom.baseUrl),
                                    ),
                                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                                attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                            )
                        val accountLabel: String
                        val sourceGroup: String
                        val destinationGroup: String
                        val sentMessageId: String

                        // Phase 1: send & retain a real PNG in MDK with loopback Blossom enabled.
                        Marmot.newWithConfiguration(root.absolutePath, relays, seedOptions).use { seeded ->
                            withTimeout(PHASE_TIMEOUT_MS) {
                                seeded.start()
                                val account = seeded.createIdentity(relays, relays)
                                accountLabel = account.label
                                sourceGroup =
                                    seeded
                                        .createGroup(account.label, "Source", emptyList(), null)
                                        .requireCreatedGroupId()
                                destinationGroup =
                                    seeded
                                        .createGroup(account.label, "Destination", emptyList(), null)
                                        .requireCreatedGroupId()
                                val uploaded =
                                    seeded.uploadMedia(
                                        account.label,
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
                                sentMessageId = requireNotNull(uploaded.sent).messageIds.single()
                            }
                            seeded.shutdownAndClose()
                        }

                        // Phase 2: reopen under production blob policy (loopback descriptors rejected by real parser).
                        val prodBlobOptions =
                            MarmotOptions(
                                deployment = marmotDeploymentWhiteNoise(),
                                relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK,
                                attachmentAcquisitionMode = AttachmentAcquisitionModeFfi.HOST_MANAGED,
                            )
                        var materialized: PendingAttachment? = null
                        Marmot.newWithConfiguration(root.absolutePath, relays, prodBlobOptions).use { reopened ->
                            withTimeout(PHASE_TIMEOUT_MS) {
                                reopened.start()
                                val accounts = reopened.listAccounts()
                                val projectedRow =
                                    reopened
                                        .timelineMessages(
                                            accountLabel,
                                            TimelineMessageQueryFfi.page(
                                                groupIdHex = sourceGroup,
                                                search = null,
                                                before = null,
                                                beforeMessageId = null,
                                                after = null,
                                                afterMessageId = null,
                                                limit = 20u,
                                            ),
                                        ).messages
                                        .single { it.messageIdHex.equals(sentMessageId, ignoreCase = true) }
                                val rejectedOutcome = projectedRow.media.single()
                                assertTrue(
                                    "real MarmotKit projection must reject descriptor; got $rejectedOutcome",
                                    rejectedOutcome is MediaAttachmentOutcomeFfi.Rejected,
                                )

                                // Clear Android host caches and verify native retained slot enables Forward.
                                val appState =
                                    withContext(Dispatchers.Main.immediate) {
                                        WhiteNoiseAppState(
                                            context = context,
                                            draftStore = DraftStore(NoOpDrafts),
                                            accountIdHexResolver = { null },
                                            accounts = accounts,
                                            activeAccountRef = accountLabel,
                                            initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, reopened),
                                        ).also { state ->
                                            state.diskMediaCache.clear()
                                        }
                                    }
                                val groupRecord = reopened.groupDetails(accountLabel, sourceGroup).group
                                val controller =
                                    withContext(Dispatchers.Main.immediate) {
                                        ConversationController(appState, groupRecord)
                                    }
                                try {
                                    while (
                                        controller.timeline.none {
                                            it.record.messageIdHex.equals(sentMessageId, ignoreCase = true)
                                        }
                                    ) {
                                        delay(50L)
                                    }
                                    val item =
                                        controller.timeline.single {
                                            it.record.messageIdHex.equals(sentMessageId, ignoreCase = true)
                                        }
                                    val attachments = controller.attachmentSetFor(item)
                                    assertTrue(attachments.accepted.isEmpty())
                                    assertEquals(1, attachments.rejected.size)
                                    assertFalse(controller.hasCachedAttachment(item.record.messageIdHex, 0))

                                    val candidates = controller.forwardLocalCandidateIndices(item)
                                    val nativeOnly = controller.forwardNativeOnlyCandidateIndices(item)
                                    assertEquals(listOf(0), candidates)
                                    assertEquals(setOf(0), nativeOnly)

                                    val probe =
                                        controller.resolveLocalForwardAttachmentIndicesWithStatus(
                                            item.record.messageIdHex,
                                            candidates,
                                            nativeOnly,
                                        )
                                    assertTrue(
                                        "native retained probe must succeed authoritatively",
                                        probe.authoritative,
                                    )
                                    assertEquals(setOf(0), probe.available)

                                    val eligibility =
                                        MessageProjector.forwardEligibility(
                                            message = item.record,
                                            accepted = attachments.accepted,
                                            rejected = attachments.rejected,
                                            cachedAttachmentIndices = emptySet(),
                                            retainedLocalOnlyIndices = probe.available,
                                            nativeSourceMessageIdHex = item.projected?.sourceMessageIdHex,
                                            nowSeconds = (System.currentTimeMillis() / 1_000L).toULong(),
                                        )
                                    val eligible = eligibility as ForwardEligibility.Eligible
                                    val payload = eligible.payload as ForwardMessagePayload.Media
                                    val source = payload.attachments.single()
                                    assertNull("local-only source must carry no remote descriptor", source.reference)
                                    assertEquals("Retained legacy", payload.caption)

                                    // Verify real MDK asset returns empty declaredMediaType + UNRECOGNIZED for PNG.
                                    val target =
                                        dev.ipf.marmotkit.AttachmentLocalTargetFfi(
                                            messageIdHex = item.record.messageIdHex,
                                            sourceMessageIdHex = requireNotNull(item.projected?.sourceMessageIdHex),
                                            attachmentIndex = 0u,
                                        )
                                    val localAsset =
                                        reopened
                                            .attachmentLocalAssets(accountLabel, sourceGroup, listOf(target))
                                            .single()
                                    val verification = requireNotNull(localAsset.verification)
                                    assertEquals(AttachmentKindFfi.PNG, verification.kind)
                                    assertEquals("", verification.declaredMediaType)
                                    assertEquals(AttachmentDeclaredMatchFfi.UNRECOGNIZED, verification.declaredMatch)
                                    assertEquals(AttachmentOpenClassFfi.MEDIA, verification.openClass)
                                    assertEquals("attachment.png", verification.fileName)

                                    // Materialize strictly through production WhiteNoiseAppState.forwardTransport.
                                    val transport =
                                        appState.forwardTransport(sourceAccount = accountLabel, account = accountLabel)
                                    val resolvedMaterialized =
                                        transport.materialize(
                                            sourceGroupIdHex = payload.sourceGroupIdHex,
                                            sourceMessageIdHex = payload.sourceMessageIdHex,
                                            source = source,
                                        )
                                    assertArrayEquals(pngBytes, resolvedMaterialized.plaintextBytes)
                                    assertEquals("image/png", resolvedMaterialized.mediaType)
                                    assertEquals("attachment.png", resolvedMaterialized.fileName)
                                    materialized = resolvedMaterialized
                                } finally {
                                    withContext(Dispatchers.Main.immediate) {
                                        controller.onCleared()
                                        appState.mutationsScope.cancel()
                                    }
                                }
                            }
                            reopened.shutdownAndClose()
                        }

                        // Phase 3: complete upload + publish into destination group and verify delivered bytes.
                        Marmot.newWithConfiguration(root.absolutePath, relays, seedOptions).use { sender ->
                            withTimeout(PHASE_TIMEOUT_MS) {
                                sender.start()
                                val accounts = sender.listAccounts()
                                val appState =
                                    withContext(Dispatchers.Main.immediate) {
                                        WhiteNoiseAppState(
                                            context = context,
                                            draftStore = DraftStore(NoOpDrafts),
                                            accountIdHexResolver = { null },
                                            accounts = accounts,
                                            activeAccountRef = accountLabel,
                                            initialMarmotRuntime = AppMarmotRuntime(root.absolutePath, sender),
                                        )
                                    }
                                val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                                try {
                                    val retainedAttachment = requireNotNull(materialized)
                                    val realTransport =
                                        appState.forwardTransport(sourceAccount = accountLabel, account = accountLabel)
                                    val delegatingTransport =
                                        object : dev.ipf.whitenoise.android.state.ForwardTransport {
                                            override suspend fun materialize(
                                                sourceGroupIdHex: String,
                                                sourceMessageIdHex: String,
                                                source: dev.ipf.whitenoise.android.core.ForwardAttachmentSource,
                                            ): PendingAttachment =
                                                retainedAttachment.copy(
                                                    plaintextBytes = retainedAttachment.plaintextBytes.copyOf(),
                                                )

                                            override suspend fun upload(
                                                targetGroupIdHex: String,
                                                message: PreparedForwardMessage.Media,
                                            ) = realTransport.upload(targetGroupIdHex, message)

                                            override suspend fun publishBatch(
                                                targetGroupIdHex: String,
                                                messages: List<PreparedForwardMessage>,
                                                uploadedReferences: Map<Int, List<MediaAttachmentReferenceFfi>>,
                                                startIndex: Int,
                                                clientTokenFor: (Int) -> String,
                                                onBeforeMessagePublished: (Int) -> Unit,
                                                onMessagePublished: (Int) -> Unit,
                                            ) = realTransport.publishBatch(
                                                targetGroupIdHex,
                                                messages,
                                                uploadedReferences,
                                                startIndex,
                                                clientTokenFor,
                                                onBeforeMessagePublished,
                                                onMessagePublished,
                                            )
                                        }
                                    val payload =
                                        ForwardMessagePayload.Media(
                                            sourceGroupIdHex = sourceGroup,
                                            sourceMessageIdHex = sentMessageId,
                                            caption = "Retained legacy",
                                            attachments =
                                                listOf(
                                                    dev.ipf.whitenoise.android.core.ForwardAttachmentSource(
                                                        attachmentIndex = 0,
                                                        reference = null,
                                                    ),
                                                ),
                                        )
                                    val snapshot =
                                        withContext(Dispatchers.Main.immediate) {
                                            val session =
                                                ForwardSession(
                                                    scope = sessionScope,
                                                    messages = listOf(payload),
                                                    targetGroupIds = listOf(destinationGroup),
                                                    transport = delegatingTransport,
                                                )
                                            session.start()
                                            session.state.first { !it.isActive }
                                        }
                                    assertEquals(ForwardOperationPhase.Completed, snapshot.phase)

                                    var deliveredRef: dev.ipf.marmotkit.MediaAttachmentReferenceFfi? = null
                                    var deliveredMessageId: String? = null
                                    while (deliveredRef == null) {
                                        val destRows =
                                            sender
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
                                        val row =
                                            destRows.firstOrNull {
                                                MessageAttachments.acceptedReferences(it.media).isNotEmpty()
                                            }
                                        if (row != null) {
                                            deliveredMessageId = row.messageIdHex
                                            deliveredRef = MessageAttachments.acceptedReferences(row.media).single()
                                        } else {
                                            delay(50L)
                                        }
                                    }
                                    val downloaded =
                                        sender.downloadMedia(
                                            accountLabel,
                                            destinationGroup,
                                            requireNotNull(deliveredMessageId),
                                            deliveredRef,
                                        )
                                    assertArrayEquals(pngBytes, downloaded.plaintext)
                                } finally {
                                    sessionScope.cancel()
                                    withContext(Dispatchers.Main.immediate) { appState.mutationsScope.cancel() }
                                }
                            }
                            sender.shutdownAndClose()
                        }
                    }
                }
            } finally {
                root.deleteRecursively()
            }
        }

    /** Proves the pinned MarmotKit parser still rejects a locator-less `imeta` tag as `MISSING_FIELD`. */
    private fun assertLocatorlessImetaIsRejectedByPackagedParser() {
        val failure =
            runCatching {
                parseMediaImetaTag(
                    MessageTagFfi(
                        listOf(
                            "imeta",
                            "v encrypted-media-v2",
                            "ciphertext_sha256 ${"11".repeat(32)}",
                            "plaintext_sha256 ${"22".repeat(32)}",
                            "nonce ${"33".repeat(12)}",
                            "m image/png",
                            "filename legacy.png",
                        ),
                    ),
                    1uL,
                )
            }.exceptionOrNull()
        assertTrue(
            "Expected packaged MarmotKit parser to reject locator-less imeta; got $failure",
            failure is MarmotKitException.MediaAttachmentRejected,
        )
        assertEquals(
            MediaAttachmentRejectionKindFfi.MISSING_FIELD,
            (failure as MarmotKitException.MediaAttachmentRejected).kind,
        )
    }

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
