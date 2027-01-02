package dev.ipf.whitenoise.android.state

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest

/** The largest serialized journal record one operation may write. */
internal const val ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES = 256 * 1024

/** How long a journal record outlives its last update before it is deleted unread. */
internal const val ATTACHMENT_COLLECTION_JOURNAL_TTL_MS = 24L * 60 * 60 * 1000

private const val JOURNAL_VERSION = 1
private const val JOURNAL_DIRECTORY = "attachment_collections"
private const val JOURNAL_SUFFIX = ".json"
private const val STAGED_SUFFIX = ".pending"
private const val JOURNAL_NAME_HEX_CHARS = 32

/**
 * Metadata-only record of in-progress collection sends, so a restarted process can tell what MDK already
 * accepted and what still needs sending. It holds ids, provider URIs, states, MDK send tokens and the save times
 * of the draft a sent caption was read from — never attachment bytes, captions or file names — and lives under
 * no-backup storage, one file per operation,
 * grouped by hashed account and conversation. Once no live operation holds them, sources expire after [ttlMs].
 * IDs needed to consume a native draft survive expiry until their acceptance can be reconciled. An unfinished send
 * that took photos before they were prepared never expires, because only its own copies still hold them.
 */
@Suppress("TooManyFunctions") // The synchronized metadata store owns lifetimes, expiry and record verification.
internal class AttachmentCollectionJournal(
    noBackupDirectory: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = ATTACHMENT_COLLECTION_JOURNAL_TTL_MS,
    private val draftSources: CollectionDraftSourceFiles? = null,
    private val unlinkMetadata: (File) -> Unit = { Files.deleteIfExists(it.toPath()) },
    private val removeDirectory: (File) -> Boolean = File::deleteRecursively,
    private val readFileBytes: (File) -> ByteArray = File::readBytes,
) {
    private val root = File(noBackupDirectory, JOURNAL_DIRECTORY)

    /**
     * Writes [operation] atomically and reports whether it fit. A record over the size cap is written again
     * without its URIs, so a restart still learns what MDK accepted and names the rest as unrecoverable.
     */
    @Synchronized
    fun write(operation: AttachmentCollectionOperation): Boolean = writeRecord(operation, staged = false)

    /** Writes the plan without making it recoverable before the composer hands over the send. */
    @Synchronized
    fun stage(operation: AttachmentCollectionOperation): Boolean = writeRecord(operation, staged = true)

    /** Makes an accepted plan visible to recovery through one rename. */
    @Synchronized
    fun publishStaged(operation: AttachmentCollectionOperation): Boolean {
        val target = fileFor(operation.accountRef, operation.groupIdHex, operation.id)
        return runCatching { stagedFile(operation).renameTo(target) }.getOrDefault(false)
    }

    /** Removes an unclaimed record and any partial write without touching the composer's originals. */
    @Synchronized
    fun deleteStaged(operation: AttachmentCollectionOperation) {
        val file = stagedFile(operation)
        runCatching { unlinkMetadata(file) }
        runCatching { unlinkMetadata(File(file.parentFile, file.name + ".tmp")) }
    }

    /** Encodes the same plan for both staging and ordinary updates. */
    private fun writeRecord(
        operation: AttachmentCollectionOperation,
        staged: Boolean,
    ): Boolean {
        val full = encodeCollectionOperation(operation, withUris = true)
        val bytes =
            full.takeIf { it.size <= ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES }
                ?: encodeCollectionOperation(operation, withUris = false)
        val withinCount = operation.items.size <= ATTACHMENT_COLLECTION_MAX_ITEMS
        if (!withinCount || bytes.size > ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES) return false
        val target =
            if (staged) stagedFile(operation) else fileFor(operation.accountRef, operation.groupIdHex, operation.id)
        return runCatching {
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, target.name + ".tmp")
            temporary.writeBytes(bytes)
            check(temporary.renameTo(target)) { "journal rename failed" }
            if (!staged && operation.phase == CollectionOperationPhase.FINISHED) {
                draftSources?.deleteKey(target.nameWithoutExtension)
            }
        }.isSuccess
    }

    /** Every live operation recorded for one conversation, oldest first; expired or malformed records go. */
    @Synchronized
    fun read(
        accountRef: String,
        groupIdHex: String,
        protectedIds: Set<String> = emptySet(),
    ): List<AttachmentCollectionOperation> {
        val directory = conversationDirectory(accountRef, groupIdHex)
        val now = clock()
        val protectedKeys = protectedIds.mapTo(HashSet(), ::journalHash)
        return directory
            .listFiles()
            .orEmpty()
            .filter { it.name.endsWith(JOURNAL_SUFFIX) && it.nameWithoutExtension !in protectedKeys }
            .mapNotNull { file ->
                when (val outcome = readRecoverable(file, now)) {
                    is RecordReadOutcome.Valid ->
                        outcome.operation.takeIf { it.accountRef == accountRef && it.groupIdHex == groupIdHex }
                            ?: run {
                                deleteRecord(file)
                                null
                            }
                    RecordReadOutcome.Removable -> {
                        deleteRecord(file)
                        null
                    }
                    RecordReadOutcome.Unreadable -> null
                }
            }.sortedBy { it.createdAtMs }
    }

    /** Reports whether one operation's record is gone after terminal success, discard or invalidation. */
    @Synchronized
    fun delete(
        accountRef: String,
        groupIdHex: String,
        operationId: String,
    ): Boolean = deleteRecord(fileFor(accountRef, groupIdHex, operationId))

    /** Deletes every record of a conversation whose destination is gone. */
    @Synchronized
    fun deleteConversation(
        accountRef: String,
        groupIdHex: String,
    ) {
        deleteRecordsUnder(conversationDirectory(accountRef, groupIdHex))
    }

    /** Deletes every record of a signed-out account. */
    @Synchronized
    fun deleteAccount(accountRef: String) {
        deleteRecordsUnder(File(root, journalHash(accountRef)))
    }

    /** Deletes expired or malformed records across conversations, retaining [protectedIds] and unreadable files. */
    @Synchronized
    fun sweepExpired(protectedIds: Set<String> = emptySet()) {
        val now = clock()
        val held = protectedIds.mapTo(HashSet(), ::journalHash)
        root.walkBottomUp().filter(File::isFile).forEach { file ->
            if (file.name.substringBefore('.') in held) return@forEach
            when (readRecoverable(file, now)) {
                is RecordReadOutcome.Valid -> held += file.nameWithoutExtension
                RecordReadOutcome.Unreadable -> {
                    val lastWrite = file.lastModified()
                    if (lastWrite > 0L && now - lastWrite <= ttlMs) held += file.nameWithoutExtension
                }
                RecordReadOutcome.Removable -> deleteRecord(file)
            }
        }
        draftSources?.sweepOrphans(held, now - ttlMs)
        root.walkBottomUp().filter { it.isDirectory && it != root && it.list().isNullOrEmpty() }.forEach(File::delete)
    }

    /** Rechecks that a restore's record survived any sweeps or invalidation since it was read. */
    @Synchronized
    fun contains(operation: AttachmentCollectionOperation): Boolean {
        val file = fileFor(operation.accountRef, operation.groupIdHex, operation.id)
        val saved = (readCollectionRecord(file, readFileBytes) as? RecordReadOutcome.Valid)?.operation ?: return false
        return saved.items.map { it.uri } == operation.items.map { it.uri }
    }

    /** An expired record can still prove native ownership; keep its IDs and tokens and release its sources. */
    private fun readRecoverable(
        file: File,
        now: Long,
    ): RecordReadOutcome {
        val operation =
            when (val read = readCollectionRecord(file, readFileBytes)) {
                is RecordReadOutcome.Valid -> read.operation
                RecordReadOutcome.Removable,
                RecordReadOutcome.Unreadable,
                -> return read
            }
        return when {
            operation.outlivesExpiry || now - operation.updatedAtMs <= ttlMs -> RecordReadOutcome.Valid(operation)
            !operation.mayNeedStoredDraftCleanup -> RecordReadOutcome.Removable
            else -> RecordReadOutcome.Valid(retainSettlementMetadata(operation))
        }
    }

    /** Keep the token and original draft IDs durable before releasing private sources. */
    @Synchronized
    fun retainSettlementMetadata(operation: AttachmentCollectionOperation): AttachmentCollectionOperation {
        val metadata = operation.copy(items = operation.items.map { it.copy(uri = "") })
        if (metadata != operation && !write(metadata)) return operation
        draftSources?.deleteKey(journalHash(operation.id))
        return metadata
    }

    /** Removes a metadata record and the corresponding operation's private plaintext sources. */
    private fun deleteRecord(file: File): Boolean {
        // A failed metadata unlink must not leave a discarded upload readable after restart.
        if (file.extension == "json") draftSources?.deleteKey(file.nameWithoutExtension)
        return runCatching { unlinkMetadata(file) }.isSuccess
    }

    /** Releases every operation-owned body before removing the enclosing account or conversation metadata. */
    private fun deleteRecordsUnder(directory: File) {
        directory.walkBottomUp().filter(File::isFile).forEach { deleteRecord(it) }
        removeDirectory(directory)
    }

    /** The directory that holds one conversation's records, named by hashes rather than raw ids. */
    private fun conversationDirectory(
        accountRef: String,
        groupIdHex: String,
    ): File = File(File(root, journalHash(accountRef)), journalHash(groupIdHex))

    /** One operation's record file. */
    private fun fileFor(
        accountRef: String,
        groupIdHex: String,
        operationId: String,
        suffix: String = JOURNAL_SUFFIX,
    ): File = File(conversationDirectory(accountRef, groupIdHex), journalHash(operationId) + suffix)

    /** Names the non-recoverable copy in the same directory as the eventual record. */
    private fun stagedFile(operation: AttachmentCollectionOperation): File =
        fileFor(
            operation.accountRef,
            operation.groupIdHex,
            operation.id,
            STAGED_SUFFIX,
        )
}

private sealed interface RecordReadOutcome {
    data class Valid(
        val operation: AttachmentCollectionOperation,
    ) : RecordReadOutcome

    data object Removable : RecordReadOutcome

    data object Unreadable : RecordReadOutcome
}

/** Reads complete, valid metadata records while preserving files hit by transient I/O errors. */
private fun readCollectionRecord(
    file: File,
    readFileBytes: (File) -> ByteArray,
): RecordReadOutcome =
    if (file.extension != "json") {
        RecordReadOutcome.Removable
    } else {
        try {
            val bytes = readFileBytes(file)
            runCatching { decodeCollectionOperation(bytes) }.getOrNull()?.let(RecordReadOutcome::Valid)
                ?: RecordReadOutcome.Removable
        } catch (_: IOException) {
            RecordReadOutcome.Unreadable
        } catch (_: SecurityException) {
            RecordReadOutcome.Unreadable
        }
    }

/** A short, filesystem-safe name for an identifier. */
internal fun journalHash(value: String): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
        .take(JOURNAL_NAME_HEX_CHARS)

/** Serializes [operation]; without [withUris], keeps only URIs to its own private copies. */
internal fun encodeCollectionOperation(
    operation: AttachmentCollectionOperation,
    withUris: Boolean,
): ByteArray {
    val items = JSONArray()
    operation.items.forEach { item ->
        items.put(
            JSONObject()
                .put("id", item.id)
                .put("uri", if (withUris || item.ownedMediaType != null) item.uri else "")
                .put("kind", item.kind.name)
                .put("state", item.state.name)
                .put("draft", item.storedDraft?.let(::encodeStoredCollectionDraft))
                .put("heldMime", item.heldMediaType),
        )
    }
    val chunks = JSONArray()
    operation.chunks.forEach { chunk ->
        chunks.put(
            JSONObject()
                .put("id", chunk.id)
                .put("index", chunk.index)
                .put("items", JSONArray(chunk.itemIds))
                .put("caption", chunk.carriesCaption)
                .put("token", chunk.clientToken ?: JSONObject.NULL)
                .put("state", chunk.state.name),
        )
    }
    return JSONObject()
        .put("v", JOURNAL_VERSION)
        .put("id", operation.id)
        .put("account", operation.accountRef)
        .put("group", operation.groupIdHex)
        .put("created", operation.createdAtMs)
        .put("updated", operation.updatedAtMs)
        .put("items", items)
        .put("cleanupOnly", operation.cleanupOnly)
        .put("sentEarly", operation.sentEarly)
        .put("sentCaption", operation.sentCaption?.let(::encodeSentCaption))
        .apply {
            if (operation.followUpAgentMentions.isNotEmpty()) {
                put("followUpMentions", JSONArray(operation.followUpAgentMentions))
            }
        }.put("chunks", chunks)
        .toString()
        .toByteArray(StandardCharsets.UTF_8)
}

/** Keeps the selected draft identity and stored MIME independently of the provider URI. */
private fun encodeStoredCollectionDraft(source: CollectionStoredDraft): JSONObject =
    JSONObject()
        .put("id", source.attachmentId)
        .put("bytes", source.byteCount)
        .put("mime", source.mediaType)
        .put("fileBacked", source.fileBacked)
        .put("consumed", source.consumed)
        .put("inlineSha256", source.inlineSha256)
        .put("fileName", source.fileName)

/** Keeps the token and the draft save a caption was read from; never the caption itself. */
private fun encodeSentCaption(caption: CollectionSentCaption): JSONObject =
    JSONObject()
        .put("token", caption.clientToken)
        .put("draftCreated", caption.draftCreatedAtMs)
        .put("draftUpdated", caption.draftUpdatedAtMs)
        .put("replyTarget", caption.replyTarget)
        .put("taggedContentDigest", caption.taggedContentDigest)
        .put("replyTargetInjected", caption.replyTargetInjected)
        .put("priorReplyTarget", caption.priorReplyTarget)

/** Reads a caption record, or null from a record written before captions were journaled. */
private fun decodeSentCaption(json: JSONObject?): CollectionSentCaption? =
    json?.let {
        CollectionSentCaption(
            it.getString("token"),
            it.getLong("draftCreated"),
            it.getLong("draftUpdated"),
            it.optString("replyTarget").takeIf(String::isNotEmpty),
            it.optString("taggedContentDigest").takeIf(String::isNotEmpty),
            it.optBoolean("replyTargetInjected"),
            it.optString("priorReplyTarget").takeIf(String::isNotEmpty),
        )
    }

/** Reads a record written by [encodeCollectionOperation]; a restored operation always starts paused. */
internal fun decodeCollectionOperation(bytes: ByteArray): AttachmentCollectionOperation {
    val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
    require(json.getInt("v") == JOURNAL_VERSION) { "unknown journal version" }
    val items = json.getJSONArray("items")
    val chunks = json.getJSONArray("chunks")
    return AttachmentCollectionOperation(
        id = json.getString("id"),
        accountRef = json.getString("account"),
        groupIdHex = json.getString("group"),
        items =
            List(items.length()) { index ->
                val item = items.getJSONObject(index)
                CollectionItem(
                    id = item.getString("id"),
                    uri = item.getString("uri"),
                    kind = CollectionItemKind.valueOf(item.getString("kind")),
                    state = CollectionItemState.valueOf(item.getString("state")),
                    storedDraft =
                        item.optJSONObject("draft")?.let { draft ->
                            CollectionStoredDraft(
                                draft.getString("id"),
                                draft.getLong("bytes"),
                                draft.getString("mime"),
                                draft.optBoolean("fileBacked", true),
                                draft.optBoolean("consumed", json.optBoolean("draftConsumed")),
                                draft.optString("inlineSha256").takeIf { it.isNotEmpty() },
                                draft.optString("fileName").takeIf { it.isNotEmpty() },
                            )
                        },
                    heldMediaType = item.optString("heldMime").takeIf { it.isNotEmpty() },
                )
            },
        chunks =
            List(chunks.length()) { index ->
                val chunk = chunks.getJSONObject(index)
                val ids = chunk.getJSONArray("items")
                CollectionChunk(
                    id = chunk.getString("id"),
                    index = chunk.getInt("index"),
                    itemIds = List(ids.length()) { ids.getString(it) },
                    carriesCaption = chunk.getBoolean("caption"),
                    clientToken = chunk.optString("token").takeIf { !chunk.isNull("token") && it.isNotEmpty() },
                    state = CollectionChunkState.valueOf(chunk.getString("state")),
                )
            },
        createdAtMs = json.getLong("created"),
        updatedAtMs = json.getLong("updated"),
        paused = true,
        cleanupOnly = json.optBoolean("cleanupOnly"),
        sentEarly = json.optBoolean("sentEarly"),
        sentCaption = decodeSentCaption(json.optJSONObject("sentCaption")),
        followUpAgentMentions =
            json
                .optJSONArray("followUpMentions")
                ?.let { array ->
                    List(array.length()) { array.optString(it) }.filter(String::isNotBlank)
                }.orEmpty(),
    )
}
