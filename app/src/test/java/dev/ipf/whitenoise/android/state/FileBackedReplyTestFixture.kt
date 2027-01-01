package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaFileTransferControlFfi
import dev.ipf.marmotkit.MediaFileTransferProgressFfi
import dev.ipf.marmotkit.MediaFileUploadRequestFfi
import dev.ipf.marmotkit.MediaUploadAttachmentResultFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.NoPointer
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MarmotMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.media.editor.nativeHandleStub
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.FILE_BATCH_CIPHERTEXT_BYTES
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.SENDER_PICKS_AUTHORITY
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.projectedMediaMessage
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPick
import dev.ipf.whitenoise.android.ui.conversation.ScriptedPickProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Non-native transfer control stand-in for driving real `uploadDraftStoredRetained` in JVM tests. */
internal class FakeFileTransferControl : MediaFileTransferControlFfi(NoPointer) {
    @Volatile var cancelled = false
        private set

    /** Reports non-zero progress so the upload-start watchdog never triggers during unit tests. */
    override fun processedBytes(): ULong = 1uL

    /** A file already moving on the first server, without a Rust handle. */
    override fun progress() = MediaFileTransferProgressFfi(FileUploadPhase.UPLOADING, 1uL, 10uL, 1u)

    /** Records transfer cancellation without touching native memory. */
    override fun cancel() {
        cancelled = true
    }

    /** No-op destroy without freeing a native pointer. */
    override fun destroy() = Unit

    /** No-op close without freeing a native pointer. */
    override fun close() = Unit
}

/** Allocates a [FakeFileTransferControl] without running `UniffiLib.CLEANER` (`SystemCleaner`) on Robolectric 36. */
internal fun fakeFileTransferControl(): MediaFileTransferControlFfi {
    val control = nativeHandleStub(FakeFileTransferControl::class.java)
    return control
}

/**
 * Stateful Marmot boundary enforcing MDK's real `consumingDraft` admission contract (target, caption, count,
 * descriptors, and SHA-256 plaintext hashes -> `MarmotKitException.InvalidMessageDraft` on mismatch) for #5848 tests.
 */
internal class FileBackedReplyEngine(
    draft: SelectedMessageDraftContentFfi?,
    bodies: Map<String, ByteArray> = emptyMap(),
) {
    private val draftBodies =
        LinkedHashMap<String, ByteArray>().apply { bodies.forEach { (k, v) -> put(k, v.copyOf()) } }
    var revision: MessageDraftRevisionFfi = nativeHandleStub(MessageDraftRevisionFfi::class.java)
        private set
    var currentDraft: SelectedMessageDraftContentFfi? = draft
        private set
    val calls = mutableListOf<String>()
    var savedInputs: List<MessageDraftAttachmentInputFfi>? = null
    var uploadDraftRevision: MessageDraftRevisionFfi? = null
    var uploadedDraftIds: List<String> = emptyList()
    var uploadedFileRequests: MutableList<MediaFileUploadRequestFfi> = mutableListOf()
    var admittedReplyTarget: String? = null
    var admittedCaption: String? = null
    var admittedToken: String? = null
    var admittedConsuming: MessageDraftRevisionFfi? = null
    var failNextDraftUploads: Int = 0
    var failNextFileUploads: Int = 0
    var failDraftChunkRead: Boolean = false
    var onReadChunk: ((Int) -> Unit)? = null
    var onAdmitReply: (() -> Unit)? = null
    var localSendStatusHandler: (() -> LocalSendStatusFfi?)? = null

    /** Refuses every later draft save or clear, as a process that stopped before Android's own cleanup would. */
    var refuseDraftWrites: Boolean = false
    private var chunkReadCount = 0
    private var saveClock = 1L

    /** The update time of the next draft save, so a later save is never mistaken for an earlier one. */
    private fun nextSaveAt(): Long = ++saveClock

    /** Simulates an external draft edit advancing the revision and optionally appending stored descriptors. */
    fun saveExternal(
        content: String,
        replyTo: String?,
        append: List<SelectedMessageDraftAttachmentFfi> = emptyList(),
        appendBodies: Map<String, ByteArray> = emptyMap(),
    ) {
        appendBodies.forEach { (id, bytes) -> draftBodies[id] = bytes.copyOf() }
        val existing = currentDraft?.mediaAttachments.orEmpty()
        currentDraft = SelectedMessageDraftContentFfi(GROUP_ID, content, replyTo, existing + append, 1L, nextSaveAt())
        revision = nativeHandleStub(MessageDraftRevisionFfi::class.java)
    }

    /** Simulates an external draft save that replaces every attachment with [attachments]. */
    fun replaceExternal(
        content: String,
        replyTo: String?,
        attachments: List<SelectedMessageDraftAttachmentFfi>,
    ) {
        currentDraft = SelectedMessageDraftContentFfi(GROUP_ID, content, replyTo, attachments, 1L, nextSaveAt())
        revision = nativeHandleStub(MessageDraftRevisionFfi::class.java)
    }

    /** Enforces MDK's `sendPreparedMediaReplyWithClientToken` draft-consumption equivalence contract. */
    private fun validateConsumingReplyDraft(
        targetMessageId: String,
        attachments: List<MediaAttachmentReferenceFfi>,
        caption: String?,
    ) {
        val draft = currentDraft
        val mismatch =
            when {
                draft == null -> "missing draft"
                draft.replyToMessageIdHex != targetMessageId -> "reply target mismatch"
                draft.content.trim() != caption.orEmpty().trim() -> "caption mismatch"
                draft.mediaAttachments.size != attachments.size ->
                    "attachment count mismatch: draft=${draft.mediaAttachments.size}, uploaded=${attachments.size}"
                else -> firstMismatchedAttachment(draft.mediaAttachments, attachments)
            }
        if (mismatch != null) throw MarmotKitException.InvalidMessageDraft(mismatch)
    }

    /** Returns the first descriptor/hash mismatch between stored draft rows and uploaded references, or null. */
    private fun firstMismatchedAttachment(
        stored: List<SelectedMessageDraftAttachmentFfi>,
        uploaded: List<MediaAttachmentReferenceFfi>,
    ): String? =
        stored
            .zip(uploaded)
            .firstOrNull { (descriptor, ref) ->
                val metadataMatches =
                    descriptor.fileName == ref.fileName &&
                        descriptor.mediaType == ref.mediaType &&
                        descriptor.dim == ref.dim &&
                        descriptor.thumbhash == ref.thumbhash
                val expectedHash = sha256(draftBodies[descriptor.id] ?: ByteArray(0)).toHex()
                !metadataMatches || ref.plaintextSha256 != expectedHash
            }?.first
            ?.let { "attachment mismatch for ${it.id}" }

    /** Applies `Retained`, `Inline`, and `Removed` draft inputs under revision check. */
    private fun applyInputs(
        expectedRevision: MessageDraftRevisionFfi,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentInputFfi>,
    ): SelectedMessageDraftFfi {
        if (refuseDraftWrites || expectedRevision !== revision) throw MarmotKitException.MessageDraftRevisionConflict()
        savedInputs = mediaAttachments
        val prior = currentDraft?.mediaAttachments.orEmpty().associateBy { it.id }
        val nextDescriptors = mutableListOf<SelectedMessageDraftAttachmentFfi>()
        val nextBodies = LinkedHashMap<String, ByteArray>()
        mediaAttachments.forEach { input ->
            when (input) {
                is MessageDraftAttachmentInputFfi.Retained -> {
                    val desc = requireNotNull(prior[input.id]) { "Missing retained descriptor ${input.id}" }
                    nextDescriptors += desc
                    draftBodies[input.id]?.let { nextBodies[input.id] = it }
                }
                is MessageDraftAttachmentInputFfi.Inline -> {
                    val row = input.attachment
                    nextBodies[row.id] = row.plaintext.copyOf()
                    nextDescriptors +=
                        SelectedMessageDraftAttachmentFfi(
                            row.id,
                            row.fileName,
                            row.mediaType,
                            row.plaintext.size.toULong(),
                            row.dim,
                            row.thumbhash,
                            row.durationSeconds,
                            row.waveformSamples,
                            fileBacked = false,
                        )
                }
                is MessageDraftAttachmentInputFfi.Removed -> Unit
            }
        }
        draftBodies.clear()
        draftBodies.putAll(nextBodies)
        currentDraft =
            SelectedMessageDraftContentFfi(GROUP_ID, content, replyToMessageIdHex, nextDescriptors, 1L, nextSaveAt())
        revision = nativeHandleStub(MessageDraftRevisionFfi::class.java)
        return SelectedMessageDraftFfi(revision, currentDraft)
    }

    val marmot: MarmotInterface =
        object : MarmotInterface by nativeBoundary(
            handler = { method, _ ->
                when (method) {
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("Unexpected Marmot call: $method")
                }
            },
        ) {
            /** Reports the scripted native send status for ownership recovery tests. */
            override fun localSendStatus(
                accountRef: String,
                groupIdHex: String,
                clientToken: String,
            ): LocalSendStatusFfi? = localSendStatusHandler?.invoke()

            /** Returns the active draft and revision snapshot. */
            override fun selectedMessageDraft(
                accountRef: String,
                groupIdHex: String,
            ): SelectedMessageDraftFfi {
                calls += "selectedMessageDraft"
                return SelectedMessageDraftFfi(revision, currentDraft)
            }

            /** Reads an inline draft attachment body under revision check, recording `"readInline"`. */
            override fun messageDraftAttachmentIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                attachmentId: String,
            ): ByteArray? {
                calls += "readInline"
                if (revision !== this@FileBackedReplyEngine.revision) {
                    throw MarmotKitException.MessageDraftRevisionConflict()
                }
                return draftBodies[attachmentId]?.copyOf()
            }

            /** Applies `Retained`, `Inline`, and `Removed` draft inputs under revision check. */
            override fun saveMessageDraftInputsIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                content: String,
                replyToMessageIdHex: String?,
                mediaAttachments: List<MessageDraftAttachmentInputFfi>,
            ): SelectedMessageDraftFfi {
                calls += "saveInputs"
                return applyInputs(revision, content, replyToMessageIdHex, mediaAttachments)
            }

            /** Clears the selected draft atomically when [revision] is still current. */
            override fun clearMessageDraftIfRevision(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
            ): SelectedMessageDraftFfi {
                calls += "clearDraft"
                if (refuseDraftWrites || revision !== this@FileBackedReplyEngine.revision) {
                    throw MarmotKitException.MessageDraftRevisionConflict()
                }
                currentDraft = null
                draftBodies.clear()
                this@FileBackedReplyEngine.revision = nativeHandleStub(MessageDraftRevisionFfi::class.java)
                return SelectedMessageDraftFfi(this@FileBackedReplyEngine.revision, null)
            }

            /** Streams a bounded chunk of a stored draft attachment body under revision check. */
            override suspend fun readMessageDraftAttachment(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                attachmentId: String,
                offset: ULong,
                limit: UInt,
            ): ByteArray {
                calls += "readChunk"
                val index = ++chunkReadCount
                onReadChunk?.invoke(index)
                if (revision !== this@FileBackedReplyEngine.revision) {
                    throw MarmotKitException.MessageDraftRevisionConflict()
                }
                val body = if (failDraftChunkRead) null else draftBodies[attachmentId]
                if (body == null) {
                    val reason = if (failDraftChunkRead) "draft read failed" else "missing body"
                    throw MarmotKitException.InvalidMessageDraft(reason)
                }
                val start = offset.toInt().coerceAtMost(body.size)
                return body.copyOfRange(start, minOf(body.size, start + limit.toInt()))
            }

            /** Uploads stored draft attachments by ID under revision check with real plaintext hashes. */
            override suspend fun uploadMessageDraftAttachments(
                accountRef: String,
                revision: MessageDraftRevisionFfi,
                attachmentIds: List<String>,
                blossomServer: String?,
                control: MediaFileTransferControlFfi,
            ): MediaUploadResultFfi {
                calls += "uploadDraft"
                if (revision !== this@FileBackedReplyEngine.revision) {
                    throw MarmotKitException.MessageDraftRevisionConflict()
                }
                if (failNextDraftUploads > 0) {
                    failNextDraftUploads--
                    error("controlled draft upload failure")
                }
                uploadDraftRevision = revision
                uploadedDraftIds = attachmentIds
                val descriptors = currentDraft?.mediaAttachments.orEmpty().associateBy { it.id }
                val results =
                    attachmentIds.map { id ->
                        val desc = requireNotNull(descriptors[id]) { "Missing draft attachment $id" }
                        val body = draftBodies[id] ?: ByteArray(0)
                        val ref =
                            mediaReference().copy(
                                plaintextSha256 = sha256(body).toHex(),
                                fileName = desc.fileName,
                                mediaType = desc.mediaType,
                                dim = desc.dim,
                                thumbhash = desc.thumbhash,
                            )
                        MediaUploadAttachmentResultFfi(ref, body.size.toULong())
                    }
                return MediaUploadResultFfi(results, null)
            }

            /** Uploads staged files from disk with streaming SHA-256 plaintext hashes. */
            override suspend fun uploadMediaFiles(
                accountRef: String,
                groupIdHex: String,
                request: MediaFileUploadRequestFfi,
                control: MediaFileTransferControlFfi,
            ): MediaUploadResultFfi {
                calls += "uploadFiles"
                if (failNextFileUploads > 0) {
                    failNextFileUploads--
                    error("controlled file upload failure")
                }
                uploadedFileRequests += request
                return FileBackedReplyFixtures.fileUploadResult(request)
            }

            /** Fails immediately if a reply ever routes to standalone media admission. */
            override suspend fun sendPreparedMediaWithClientToken(
                accountRef: String,
                groupIdHex: String,
                attachments: List<MediaAttachmentReferenceFfi>,
                caption: String?,
                clientToken: String,
                consumingDraft: MessageDraftRevisionFfi?,
            ): LocalSendAcceptanceFfi {
                calls += "sendPreparedMedia"
                error("Reply must never call sendPreparedMediaWithClientToken")
            }

            /** Admits a prepared media reply, enforcing MDK's strict `consumingDraft` equivalence contract. */
            override suspend fun sendPreparedMediaReplyWithClientToken(
                accountRef: String,
                groupIdHex: String,
                targetMessageId: String,
                attachments: List<MediaAttachmentReferenceFfi>,
                caption: String?,
                clientToken: String,
                consumingDraft: MessageDraftRevisionFfi?,
            ): LocalSendAcceptanceFfi {
                calls += "sendPreparedMediaReply"
                onAdmitReply?.invoke()
                admittedReplyTarget = targetMessageId
                admittedCaption = caption
                admittedToken = clientToken
                admittedConsuming = consumingDraft
                if (consumingDraft != null && consumingDraft === revision) {
                    validateConsumingReplyDraft(targetMessageId, attachments, caption)
                    currentDraft = null
                    draftBodies.clear()
                    revision = nativeHandleStub(MessageDraftRevisionFfi::class.java)
                }
                return LocalSendAcceptanceFfi(clientToken, CONFIRMED_MESSAGE_ID)
            }
        }
}

/** Shared helpers for genuine >32 MiB and stored-draft reply lifecycle tests (#5848). */
internal object FileBackedReplyFixtures {
    /** Genuine >32 MiB file size (33 MiB) exercised via sparse files without allocating a 33 MiB heap buffer. */
    const val GENUINE_LARGE_FILE_BYTES: Long = 33L * 1024L * 1024L

    /** Computes a streaming SHA-256 hex digest of [file] using a fixed 64 KiB buffer. */
    fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    /** Builds a real upload result whose references carry each uploaded file's streaming SHA-256 and metadata. */
    fun fileUploadResult(request: MediaFileUploadRequestFfi): MediaUploadResultFfi {
        val results =
            request.attachments.map { item ->
                val file = File(item.sourcePath)
                val ref =
                    mediaReference().copy(
                        plaintextSha256 = sha256File(file),
                        fileName = item.fileName,
                        mediaType = item.mediaType,
                        dim = item.dim,
                        thumbhash = item.thumbhash,
                    )
                MediaUploadAttachmentResultFfi(ref, file.length().toULong())
            }
        return MediaUploadResultFfi(results, null)
    }

    /** Builds an app state whose `MessageDraftRepository` and runtime both route through [marmot]. */
    fun replyAppState(
        dispatcher: CoroutineDispatcher,
        marmot: MarmotInterface,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val repo =
            MessageDraftRepository(
                MarmotMessageDraftGateway { marmot },
                EditorSessionStore(NoOpEditorStringStore),
                dispatcher,
            )
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
            messageDraftRepository = repo,
            initialMarmotRuntime = AppMarmotRuntime("file-backed-reply-test", marmot),
        )
    }

    /** Builds a controller exercising real `publishRetainedMedia`; pass null [uploadFile] to drive stored uploads. */
    fun realAdmissionController(
        state: WhiteNoiseAppState,
        uploadFile: (suspend (MediaFileUploadRequestFfi) -> MediaUploadResultFfi)? = null,
    ) = ConversationController(
        appState = state,
        initialGroup = group(),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        mediaFileUploader = uploadFile?.let { uploader -> { _, _, request, _ -> uploader(request) } },
        fileBatchCiphertextBytes = { FILE_BATCH_CIPHERTEXT_BYTES },
        mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
        markdownParser = { emptyMarkdownDocument() },
    )

    /** Builds a projected reply target record for the test conversation. */
    fun replyRecord(target: String) =
        TimelineProjector
            .toAppMessageRecord(projectedMediaMessage(1uL, mediaReference()))
            .copy(messageIdHex = target)

    /** Publishes a sparse file of [size] bytes whose provider declares the same [size]. */
    fun sparseDocPick(
        tempDir: TemporaryFolder,
        name: String,
        size: Long,
    ): android.net.Uri {
        val file = tempDir.newFile("reply-$name-${System.nanoTime()}")
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        ScriptedPickProvider.picks[name] = ScriptedPick(file, "application/octet-stream", size)
        return android.net.Uri.parse("content://$SENDER_PICKS_AUTHORITY/$name")
    }

    /**
     * Publishes a 16-byte non-image file declaring [declaredSize]. Sniffing reads 16 bytes as `RAW`; if staging were
     * NOT refused up front on [declaredSize], staging would copy 16 bytes and pass post-hoc admission.
     */
    fun headerOnlyDeclaredDocPick(
        tempDir: TemporaryFolder,
        name: String,
        declaredSize: Long,
    ): android.net.Uri {
        val header = tempDir.newFile("header-$name-${System.nanoTime()}").apply { writeBytes(ByteArray(16) { 0x41 }) }
        ScriptedPickProvider.picks[name] = ScriptedPick(header, "application/octet-stream", declaredSize)
        return android.net.Uri.parse("content://$SENDER_PICKS_AUTHORITY/$name")
    }

    /** Creates a stored file-backed draft descriptor for [id]. */
    fun storedDescriptor(
        id: String,
        name: String,
        mime: String,
        size: ULong,
    ) = SelectedMessageDraftAttachmentFfi(id, name, mime, size, null, null, null, emptyList(), fileBacked = true)

    /** Creates a `PendingAttachment` backed by native draft file [id]. */
    fun storedPick(
        id: String,
        name: String,
        mime: String,
        size: Long,
    ) = PendingAttachment(
        plaintextBytes = ByteArray(0),
        mediaType = mime,
        fileName = name,
        nativeDraftAttachmentId = id,
        draftFile = DraftStoredFile(id, size),
    )

    /** Builds a selected draft content fixture holding [attachments]. */
    fun draftContent(
        text: String,
        replyTo: String?,
        vararg attachments: SelectedMessageDraftAttachmentFfi,
    ) = SelectedMessageDraftContentFfi(GROUP_ID, text, replyTo, attachments.toList(), 1L, 1L)

    /** Pumps [scheduler] until [latch] opens so an IO-dispatched step reaches its in-flight hook. */
    fun awaitLatch(
        latch: CountDownLatch,
        scheduler: TestCoroutineScheduler,
    ) {
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!latch.await(10, TimeUnit.MILLISECONDS) && System.nanoTime() < deadlineNanos) {
            scheduler.runCurrent()
        }
        assertEquals("expected hook to fire", 0L, latch.count)
    }

    /** Strips Kotlin `//` and `/* ... */` comments so structural gates cannot be bypassed by comments. */
    fun stripKotlinComments(source: String): String =
        source
            .replace(Regex("""/\*.*?\*/""", setOf(RegexOption.DOT_MATCHES_ALL)), "")
            .replace(Regex("""//[^\n]*"""), "")
}
