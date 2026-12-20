package dev.ipf.whitenoise.android.state

import android.os.Looper
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalBytesFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentTransferSnapshotFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStatusFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionFfi
import dev.ipf.marmotkit.MediaAttachmentRejectionKindFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardEligibility
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DiskByteCachePresence
import dev.ipf.whitenoise.android.media.UnverifiedForwardException
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.media.MediaViewerPage
import dev.ipf.whitenoise.android.ui.conversation.media.rememberMediaViewerForwardActions
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageBubbleForwardAvailability
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec

/**
 * Regressions for Datawav's PR #5736 review (real MarmotKit `Rejected(MISSING_FIELD)` locator-less timeline rows
 * forwarding as owner-scoped local-only retained sources while keeping remote descriptor validation intact) and
 * CodeRabbit's unresolved host-cache hydration and late native-READY revision findings.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ForwardRetainedLocatorlessRegressionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    /**
     * A locator-less `imeta` row projected as `MediaAttachmentOutcomeFfi.Rejected(MISSING_FIELD)` with MDK's
     * real descriptor-less verification (`declaredMediaType = ""`, `declaredMatch = UNRECOGNIZED`, `kind = JPEG`,
     * `fileName = "attachment.jpg"`) enables bubble Forward after Android's host cache is cleared and completes a
     * forward through [WhiteNoiseAppState.forwardTransport] + [ForwardSession] without calling `downloadMedia`.
     */
    @Test
    @Suppress("LongMethod") // End-to-end bubble probe -> host clear -> transport forward assertion stays cohesive.
    fun rejectedLocatorlessRetainedPhotoForwardsFromBubbleAndCompletesAfterHostCacheClear() {
        val photoBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)
        val uploadedAttachments = CopyOnWriteArrayList<MediaUploadRequestFfi>()
        val calledMethods = CopyOnWriteArrayList<String>()
        val sourceMessageId = "1a".repeat(32)
        val record =
            rejectedLocatorlessRecord(
                id = FORWARD_TEST_MEDIA_ID,
                sourceMessageId = sourceMessageId,
                caption = "Legacy photo",
            )
        val destinationGroup = "de".repeat(16)
        val uploadedRef = ForwardTestPendingStore.locatorPhoto("https://blossom.example/dest.jpg")
        val conversation =
            createTransportBackedController(
                records = listOf(record),
                photoBytes = photoBytes,
                verification = nativeDescriptorlessPhotoVerification(),
                uploadedRef = uploadedRef,
                uploadedAttachments = uploadedAttachments,
                calledMethods = calledMethods,
            )
        val item = conversation.timeline.single()
        val attachments = conversation.attachmentSetFor(item)
        assertTrue("real projection has no accepted reference", attachments.accepted.isEmpty())
        assertEquals(1, attachments.rejected.size)

        // Seed and then clear Android's host caches to prove forwarding works strictly from native retention.
        val key =
            mediaCacheKey(
                requireNotNull(conversation.boundAccountRef),
                conversation.group.groupIdHex,
                FORWARD_TEST_MEDIA_ID,
                0,
            )
        conversation.appState.cacheMediaPlaintext(key, byteArrayOf(9, 9, 9))
        conversation.appState.removeMediaMemoryCacheEntry(key)
        conversation.appState.diskMediaCache.clear()
        assertFalse(conversation.hasCachedAttachment(FORWARD_TEST_MEDIA_ID, 0))

        lateinit var availability: MessageBubbleForwardAvailability
        composeRule.setContent {
            availability =
                rememberMessageBubbleForwardAvailability(
                    item = item,
                    editState = null,
                    deleted = false,
                    invalidated = false,
                    persistedFailure = false,
                    attachments = attachments,
                    controller = conversation,
                    appState = conversation.appState,
                )
        }
        composeRule.waitUntil(5_000L) { availability.eligibility.value is ForwardEligibility.Eligible }
        val eligible = availability.eligibility.value as ForwardEligibility.Eligible
        val payload = eligible.payload as ForwardMessagePayload.Media
        val source = payload.attachments.single()
        assertNull("local-only retained source must not fabricate a remote reference", source.reference)
        assertEquals(sourceMessageId, source.nativeSourceMessageIdHex)
        assertEquals("Legacy photo", payload.caption)

        val account = requireNotNull(conversation.boundAccountRef)
        val started =
            conversation.appState.forwarding.start(
                targetGroupIds = listOf(destinationGroup),
                messages = listOf(payload),
                sourceAccountRef = account,
                destinationAccountRef = account,
            )
        assertTrue("forwarding must start cleanly for verified retained local-only photo", started)
        composeRule.waitUntil(5_000L) {
            shadowOf(Looper.getMainLooper()).idle()
            val state = conversation.appState.forwarding.state.value
            state != null && !state.isActive
        }
        val terminal = requireNotNull(conversation.appState.forwarding.state.value)
        assertEquals(ForwardOperationPhase.Completed, terminal.phase)
        assertFalse("local-only forward must never call downloadMedia", "downloadMedia" in calledMethods)
        val uploaded = uploadedAttachments.single()
        assertEquals("Legacy photo", uploaded.caption)
        val uploadedItem = uploaded.attachments.single()
        assertEquals("image/jpeg", uploadedItem.mediaType)
        assertEquals("attachment.jpg", uploadedItem.fileName)
        assertArrayEquals(photoBytes, uploadedItem.plaintext)
    }

    /** Batch selection and persisted forward requests handle rejected locator-less retained photos cleanly. */
    @Test
    @Suppress("LongMethod")
    fun rejectedLocatorlessRetainedPhotoEnablesBatchForwardAndRoundTripsPersistence() {
        val sourceMessageId = "2b".repeat(32)
        val record = rejectedLocatorlessRecord(FORWARD_TEST_MEDIA_ID, sourceMessageId, caption = "Batch legacy")
        val conversation =
            createForwardLocalProbeController(controllers, overrideRecords = listOf(record)) { targets ->
                targets.map {
                    AttachmentLocalAssetFfi(
                        reference = "native-token",
                        byteCount = 256uL,
                        verification = nativeDescriptorlessPhotoVerification(),
                    )
                }
            }
        val item = conversation.timeline.single()
        val projected = projectSelectableMessages(listOf(item), conversation, 100uL)
        val initial = requireNotNull(projected[FORWARD_TEST_MEDIA_ID])
        assertTrue(initial.action.hasForwardableLocalMediaCandidates)
        assertFalse("rejected slot must not claim saveable media", initial.action.hasSaveableMedia)
        assertNull("unprobed rejected slot stays blocked until MDK confirms retention", initial.action.forwardPayload)

        val selected = mutableStateMapOf(FORWARD_TEST_MEDIA_ID to initial)
        val actionStates = ConversationBatchActionStates()
        val timelineIndex = ConversationTimelineSelectionIndex(listOf(item), lazyOf(projected))
        composeRule.setContent {
            val revisionState = conversation.appState.mediaCacheRevision.collectAsState()
            LaunchedEffect(Unit) {
                observeBatchSelectionCache(
                    controller = conversation,
                    selectedMessages = selected,
                    timeline = timelineIndex,
                    pendingTimelineRemovedMessageIds = emptySet(),
                    eligibilityNowSeconds = 100uL,
                    mediaCacheRevisionState = revisionState,
                    actionStates = actionStates,
                )
            }
        }
        composeRule.waitUntil(5_000L) {
            selected[FORWARD_TEST_MEDIA_ID]?.action?.forwardPayload is ForwardMessagePayload.Media
        }
        val mediaPayload = selected[FORWARD_TEST_MEDIA_ID]?.action?.forwardPayload as ForwardMessagePayload.Media
        assertNull(mediaPayload.attachments.single().reference)
        assertEquals(sourceMessageId, mediaPayload.attachments.single().nativeSourceMessageIdHex)

        // Persisted PendingForwardRequest must round-trip null reference + nativeSourceMessageIdHex and match live.
        val request =
            PendingForwardRequest(
                requestId = "local-only-roundtrip",
                sourceAccountRef = requireNotNull(conversation.boundAccountRef),
                originGroupIdHex = conversation.group.groupIdHex,
                payloads = listOf(mediaPayload),
                destinationAccountRef = null,
                selectedGroupIds = emptyList(),
            )
        val decoded = requireNotNull(decodePendingForwardRequest(encodePendingForwardRequest(request)))
        val decodedMedia = decoded.payloads.single() as ForwardMessagePayload.Media
        assertEquals(mediaPayload, decodedMedia)
        assertEquals(
            ForwardMediaSourceState.Valid,
            conversation.validateLiveMediaForwardPayload(decodedMedia, allowOffWindowRetained = false),
        )
    }

    /** Mixed album (accepted slot 0 + rejected locator-less retained slot 1) forwards both slots from viewer. */
    @Test
    fun mixedAlbumWithAcceptedAndRejectedRetainedSlotForwardsCompleteAlbumFromViewer() {
        val acceptedRef = ForwardTestPendingStore.locatorPhoto("https://blossom.example/slot0.jpg")
        val sourceMessageId = "3c".repeat(32)
        val record =
            timelineRecord(FORWARD_TEST_MEDIA_ID, 3uL, plaintext = "").copy(
                sourceMessageIdHex = sourceMessageId,
                tags = emptyList(),
                media =
                    listOf(
                        MediaAttachmentOutcomeFfi.Accepted(0u, acceptedRef),
                        MediaAttachmentOutcomeFfi.Rejected(
                            attachmentIndex = 1u,
                            rejection =
                                MediaAttachmentRejectionFfi(
                                    kind = MediaAttachmentRejectionKindFfi.MISSING_FIELD,
                                    detail = "media attachment must include at least one locator",
                                ),
                        ),
                    ),
                sourceEpoch = 1uL,
            )
        val conversation =
            createForwardLocalProbeController(controllers, overrideRecords = listOf(record)) { targets ->
                targets.map { target ->
                    if (target.attachmentIndex == 1u) {
                        AttachmentLocalAssetFfi("native-slot-1", 128uL, nativeDescriptorlessPhotoVerification())
                    } else {
                        AttachmentLocalAssetFfi(null, 0uL, null)
                    }
                }
            }
        val item = conversation.timeline.single()
        val page =
            MediaViewerPage(
                messageIdHex = FORWARD_TEST_MEDIA_ID,
                attachmentIndex = 0,
                reference = acceptedRef,
                mine = false,
                sender = item.record.sender,
                recordedAt = item.record.recordedAt,
                groupIdHex = conversation.group.groupIdHex,
            )
        lateinit var actions: MediaViewerForwardActions
        val observed: MutableState<ForwardEligibility?> = mutableStateOf(null)
        composeRule.setContent {
            actions = rememberMediaViewerForwardActions(conversation, conversation.appState)
            observed.value = actions.eligibility(page)
        }
        composeRule.waitUntil(5_000L) { observed.value is ForwardEligibility.Eligible }
        val payload = (observed.value as ForwardEligibility.Eligible).payload as ForwardMessagePayload.Media
        assertEquals(listOf(0, 1), payload.attachments.map(ForwardAttachmentSource::attachmentIndex))
        assertEquals(acceptedRef, payload.attachments[0].reference)
        assertNull(payload.attachments[1].reference)
    }

    /** Remote descriptor validation, container structure guards and executable refusal stay intact. */
    @Test
    @Suppress("LongMethod")
    fun unretainedOrDisallowedRejectedSlotsAndExecutablesStayBlocked() {
        val sourceMessageId = "4d".repeat(32)
        val missingLocatorRecord = rejectedLocatorlessRecord(FORWARD_TEST_MEDIA_ID, sourceMessageId)
        val appRecord = TimelineProjector.toAppMessageRecord(missingLocatorRecord)
        val rejected = MessageAttachments.rejected(missingLocatorRecord.media)

        // Without native retention confirmation, a missing-locator rejected slot stays MalformedAttachment.
        assertEquals(
            ForwardEligibility.Blocked(ForwardBlockedReason.MalformedAttachment),
            MessageProjector.forwardEligibility(
                message = appRecord,
                accepted = emptyList(),
                rejected = rejected,
                cachedAttachmentIndices = setOf(0),
                retainedLocalOnlyIndices = emptySet(),
                nowSeconds = 100uL,
            ),
        )

        // Undecodable containers (INVALID_STRUCTURE) and duplicate-field tags stay blocked even if retained.
        for (disallowed in listOf(
            MediaAttachmentRejectionKindFfi.INVALID_STRUCTURE,
            MediaAttachmentRejectionKindFfi.DUPLICATE_FIELD,
        )) {
            val badRecord =
                timelineRecord(FORWARD_TEST_MEDIA_ID, 3uL).copy(
                    media =
                        listOf(
                            MediaAttachmentOutcomeFfi.Rejected(0u, MediaAttachmentRejectionFfi(disallowed, "bad")),
                        ),
                )
            assertEquals(
                ForwardEligibility.Blocked(ForwardBlockedReason.MalformedAttachment),
                MessageProjector.forwardEligibility(
                    message = TimelineProjector.toAppMessageRecord(badRecord),
                    accepted = emptyList(),
                    rejected = MessageAttachments.rejected(badRecord.media),
                    retainedLocalOnlyIndices = setOf(0),
                    nowSeconds = 100uL,
                ),
            )
        }

        // Retained RUNS_CODE / EXECUTABLE body is refused at BOTH probe and materialization.
        val executableVerification =
            AttachmentVerificationFfi(
                kind = AttachmentKindFfi.APK,
                declaredMediaType = "",
                declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
                openClass = AttachmentOpenClassFfi.RUNS_CODE,
                fileName = "attachment.apk",
            )
        val conversation =
            createForwardLocalProbeController(controllers, overrideRecords = listOf(missingLocatorRecord)) { targets ->
                targets.map { AttachmentLocalAssetFfi("apk-token", 128uL, executableVerification) }
            }
        runBlocking {
            val probe =
                conversation.resolveLocalForwardAttachmentIndicesWithStatus(
                    messageIdHex = FORWARD_TEST_MEDIA_ID,
                    candidateIndices = listOf(0),
                    nativeOnlyIndices = setOf(0),
                )
            assertTrue("probe must succeed authoritatively", probe.authoritative)
            assertTrue("executable retained slot must not be admitted", probe.available.isEmpty())

            val failure =
                runCatching {
                    readLocalOnlyRetainedPlaintext {
                        dev.ipf.whitenoise.android.media.AttachmentPlaintext.Bytes(
                            byteArrayOf(0x50, 0x4B, 0x03, 0x04),
                            executableVerification,
                        )
                    }
                }.exceptionOrNull()
            assertTrue("materialization must refuse RUNS_CODE", failure is UnverifiedForwardException)
        }
    }

    /** Transient startup header-read failure yields [DiskByteCachePresence.Unresolved], keeping probe indeterminate. */
    @Test
    fun transientDiskHydrationHeaderFailureReportsUnresolvedInsteadOfAuthoritativeMiss() {
        val dir = Files.createTempDirectory("forward-unresolved-cache-").toFile().also(tempDirs::add)
        val secret = SecretKeySpec(ByteArray(32) { 0x42 }, "AES")
        val writer =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 1024 * 1024L,
                keyProvider = DiskByteCacheKeyProvider { secret },
            )
        writer.put("cache-key-a", byteArrayOf(1, 2, 3, 4))
        assertEquals(DiskByteCachePresence.Present, writer.presenceAfterHydration("cache-key-a"))

        val failFirst = AtomicBoolean(true)
        val reader =
            DiskByteCache(
                cacheDir = dir,
                maxBytes = 1024 * 1024L,
                keyProvider =
                    DiskByteCacheKeyProvider {
                        if (failFirst.get()) throw ProviderException("keystore temporarily unavailable")
                        secret
                    },
            )
        assertEquals(DiskByteCachePresence.Unresolved, reader.presenceAfterHydration("cache-key-a"))
        assertEquals(DiskByteCachePresence.Absent, reader.presenceAfterHydration("never-written"))
    }

    /** Late transition into native READY publishes a revision even after an acquiring owner exited. */
    @Test
    fun nativeProgressTransitionIntoReadyPublishesMediaCacheRevisionWithoutBumpingOnInitialReady() =
        runBlocking {
            val readyBumps = AtomicInteger(0)
            val liveFeed =
                ScriptedNativeTransferFeed(
                    listOf(
                        transferSnapshot(AttachmentTransferStateFfi.DOWNLOADING),
                        transferSnapshot(AttachmentTransferStateFfi.READY),
                    ),
                )
            observeNativeAttachmentProgress(
                feed = liveFeed,
                onBecameReady = { readyBumps.incrementAndGet() },
            ) {}
            assertEquals("DOWNLOADING -> READY must bump revision once", 1, readyBumps.get())

            val alreadyReadyFeed =
                ScriptedNativeTransferFeed(listOf(transferSnapshot(AttachmentTransferStateFfi.READY)))
            observeNativeAttachmentProgress(
                feed = alreadyReadyFeed,
                onBecameReady = { readyBumps.incrementAndGet() },
            ) {}
            assertEquals("initial READY snapshot must not spuriously bump revision", 1, readyBumps.get())
        }

    /** Builds a controller whose Marmot proxy supports local asset reads, uploadMedia and sendPreparedMedia. */
    @Suppress("LongMethod", "LongParameterList")
    private fun createTransportBackedController(
        records: List<TimelineMessageRecordFfi>,
        photoBytes: ByteArray,
        verification: AttachmentVerificationFfi,
        uploadedRef: dev.ipf.marmotkit.MediaAttachmentReferenceFfi,
        uploadedAttachments: CopyOnWriteArrayList<MediaUploadRequestFfi>,
        calledMethods: CopyOnWriteArrayList<String>,
    ): ConversationController {
        val admittedTokens = ConcurrentHashMap.newKeySet<String>()
        val proxy =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                val name = method.name.substringBefore('-')
                calledMethods += name
                when (name) {
                    "displayName" -> "Fixture"
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "attachmentLocalAssets" -> {
                        @Suppress("UNCHECKED_CAST")
                        val targets = args[2] as List<dev.ipf.marmotkit.AttachmentLocalTargetFfi>
                        targets.map {
                            AttachmentLocalAssetFfi("retained-handle", photoBytes.size.toULong(), verification)
                        }
                    }
                    "readAttachmentAsset" -> {
                        val offset = (args[2] as Number).toInt()
                        val limit = (args[3] as Number).toInt()
                        val slice =
                            if (offset >= photoBytes.size) {
                                ByteArray(0)
                            } else {
                                photoBytes.copyOfRange(offset, minOf(photoBytes.size, offset + limit))
                            }
                        AttachmentLocalBytesFfi(available = true, bytes = slice)
                    }
                    "uploadMedia" -> {
                        val req = args[2] as MediaUploadRequestFfi
                        uploadedAttachments +=
                            req.copy(
                                attachments = req.attachments.map { it.copy(plaintext = it.plaintext.copyOf()) },
                            )
                        MediaUploadResultFfi(
                            attachments =
                                listOf(MediaUploadAttachmentResultFfi(uploadedRef, photoBytes.size.toULong())),
                            sent = null,
                        )
                    }
                    "localSendStatus" ->
                        if (args[2] in admittedTokens) LocalSendStatusFfi.EngineOwned("ef".repeat(32)) else null
                    "sendPreparedMediaWithClientToken" -> {
                        val token = args[4] as String
                        admittedTokens += token
                        LocalSendAcceptanceFfi(
                            clientToken = token,
                            messageIdHex = "ef".repeat(32),
                        )
                    }
                    else -> error("Unexpected native call: $name")
                }
            } as MarmotInterface
        val controller =
            createForwardLocalProbeController(
                controllers = controllers,
                overrideRecords = records,
                overrideMarmot = proxy,
            ) { emptyList() }
        Snapshot.sendApplyNotifications()
        return controller
    }

    /** Real MarmotKit `Rejected(MISSING_FIELD)` timeline record for a locator-less `imeta` photo. */
    private fun rejectedLocatorlessRecord(
        id: String,
        sourceMessageId: String,
        caption: String = "",
    ): TimelineMessageRecordFfi =
        timelineRecord(id, 3uL, plaintext = caption).copy(
            sourceMessageIdHex = sourceMessageId,
            tags = emptyList(),
            media =
                listOf(
                    MediaAttachmentOutcomeFfi.Rejected(
                        attachmentIndex = 0u,
                        rejection =
                            MediaAttachmentRejectionFfi(
                                kind = MediaAttachmentRejectionKindFfi.MISSING_FIELD,
                                detail = "media attachment must include at least one locator",
                            ),
                    ),
                ),
            sourceEpoch = 1uL,
        )

    /** Exact `AttachmentVerificationFfi` MDK's `HandoffSource` returns for a retained descriptor-less JPEG. */
    private fun nativeDescriptorlessPhotoVerification(): AttachmentVerificationFfi =
        AttachmentVerificationFfi(
            kind = AttachmentKindFfi.JPEG,
            declaredMediaType = "",
            declaredMatch = AttachmentDeclaredMatchFfi.UNRECOGNIZED,
            openClass = AttachmentOpenClassFfi.MEDIA,
            fileName = "attachment.jpg",
        )

    /** Builds one single-target transfer snapshot in [state]. */
    private fun transferSnapshot(state: AttachmentTransferStateFfi): AttachmentTransferSnapshotFfi =
        AttachmentTransferSnapshotFfi(
            items =
                listOf(
                    AttachmentTransferStatusFfi(
                        state = state,
                        attempt = 1uL,
                        received = 0uL,
                        total = 100uL,
                        retryAt = null,
                        reference = null,
                        policyBlockReason = null,
                    ),
                ),
        )

    /** Finite scripted [NativeTransferFeed] emitting [snapshots] then closing. */
    private class ScriptedNativeTransferFeed(
        snapshots: List<AttachmentTransferSnapshotFfi>,
    ) : NativeTransferFeed {
        private val queue = ArrayDeque(snapshots)

        /** Returns the next scripted snapshot, or null once exhausted. */
        override suspend fun next(): AttachmentTransferSnapshotFfi? = queue.removeFirstOrNull()

        /** No native handle to release in this JVM stub. */
        override fun close() = Unit
    }
}
