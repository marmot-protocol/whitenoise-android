package dev.ipf.whitenoise.android.state

import org.json.JSONArray
import org.json.JSONException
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

/** Time to preserve a definitively malformed record before verifying it can be removed. */
internal const val MALFORMED_COLLECTION_RECORD_TTL_MS = 7 * ATTACHMENT_COLLECTION_JOURNAL_TTL_MS

private const val JOURNAL_VERSION = 1
private const val JOURNAL_DIRECTORY = "attachment_collections"
private const val JOURNAL_SUFFIX = ".json"
private const val RELEASE_EXTENSION = "release"
private const val INVALIDATED_CONVERSATION = "invalidated"
private const val JOURNAL_NAME_HEX_CHARS = 32

/** The names `createTempFile` gives camera captures and pasted pictures. */
private val originalName = Regex("""(?:capture|paste)_-?[0-9]+\.[a-zA-Z0-9]+""")

/** Whether [name] is a basename assigned to a camera capture or a pasted picture. */
internal fun isOutgoingOriginalName(name: String): Boolean = originalName.matches(name)

/**
 * Camera and paste files that records at or under [directory] still point to, so cleanup of composer files and age
 * sweeps leave them for their send; [excluding] skips one record or folder. Null when any folder or record cannot be
 * read or a record is malformed, because ownership is then unknown and the caller must not delete on the strength of
 * this answer.
 */
internal fun journaledOriginalNames(
    directory: File,
    excluding: File? = null,
): Set<String>? =
    runCatching {
        directory
            .walkBottomUp()
            .onFail { _, failure -> throw failure }
            .filter {
                val isFile = it.isFile
                // A listed entry that is neither a file nor a folder could not be inspected.
                check(isFile || it.isDirectory) { "journal entry type unknown" }
                isFile && (excluding == null || !it.startsWith(excluding))
            }.flatMap { file ->
                val bytes = file.readBytes()
                // A temporary file never owned a send on its own. Only committed records must decode.
                if (file.extension == "json" || file.extension == RELEASE_EXTENSION) decodeCollectionOperation(bytes)
                originalName.findAll(String(bytes, StandardCharsets.UTF_8)).map { it.value }
            }.toSet()
    }.getOrNull()

/** The folder under `noBackupFilesDir` that holds every collection record. */
internal fun attachmentCollectionJournalDirectory(noBackupDir: File): File = File(noBackupDir, JOURNAL_DIRECTORY)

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
    fun write(operation: AttachmentCollectionOperation): Boolean {
        val full = encodeCollectionOperation(operation, withUris = true)
        val bytes =
            full.takeIf { it.size <= ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES }
                ?: encodeCollectionOperation(operation, withUris = false)
        val withinCount = operation.items.size <= ATTACHMENT_COLLECTION_MAX_ITEMS
        if (!withinCount || bytes.size > ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES) return false
        val target = fileFor(operation.accountRef, operation.groupIdHex, operation.id)
        return runCatching {
            check(!File(target.parentFile, INVALIDATED_CONVERSATION).exists())
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, target.name + ".tmp")
            temporary.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            check(temporary.renameTo(target)) { "journal rename failed" }
            if (operation.phase == CollectionOperationPhase.FINISHED) {
                draftSources?.deleteKey(target.nameWithoutExtension)
                check(releaseOriginals(draftSources?.ownedOriginals(operation).orEmpty(), finished = target))
            }
        }.isSuccess
    }

    /** False when a camera, paste or copied file that [operation] would read is already gone. */
    fun holdsSources(operation: AttachmentCollectionOperation): Boolean = draftSources?.holdsSources(operation) != false

    /**
     * Every live operation recorded for one conversation, oldest first. Expired records go; a malformed one stays,
     * because what it owns is unknown.
     */
    @Synchronized
    fun read(
        accountRef: String,
        groupIdHex: String,
        protectedIds: Set<String> = emptySet(),
    ): List<AttachmentCollectionOperation> {
        val directory = conversationDirectory(accountRef, groupIdHex)
        if (File(directory, INVALIDATED_CONVERSATION).exists()) return emptyList()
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
                    RecordReadOutcome.Malformed,
                    RecordReadOutcome.Unreadable,
                    -> null
                }
            }.sortedBy { it.createdAtMs }
    }

    /** Reports whether one operation's record is gone after terminal success, discard or invalidation. */
    @Synchronized
    fun delete(
        accountRef: String,
        groupIdHex: String,
        operationId: String,
        keepOriginals: Boolean = false,
    ): Boolean {
        val file = fileFor(accountRef, groupIdHex, operationId)
        val pending = File(file.parentFile, "${file.nameWithoutExtension}.$RELEASE_EXTENSION")
        return when {
            pending.exists() && !deleteRecord(pending) -> false
            Files.notExists(file.toPath()) -> true
            keepOriginals || draftSources == null -> deleteRecord(file)
            else -> {
                val originals = ownedOriginals(file) ?: return false
                // Retire first. A process stop must not restore a discarded send with a pending release.
                if (originals.isEmpty()) deleteRecord(file) else file.renameTo(pending) && deleteRecord(pending)
            }
        }
    }

    /** Retires the conversation's sends before retrying any originals shared with other journals. */
    @Synchronized
    fun deleteConversation(
        accountRef: String,
        groupIdHex: String,
    ) {
        val directory = conversationDirectory(accountRef, groupIdHex)
        if (!directory.exists()) return
        val marker = File(directory, INVALIDATED_CONVERSATION)
        if (marker.exists() || marker.createNewFile()) {
            // A later invitation to the same chat must get a fresh directory while cleanup is pending.
            val retired = File(directory.parentFile, "retired-${java.util.UUID.randomUUID()}")
            finishInvalidatedConversation(if (directory.renameTo(retired)) retired else directory)
        }
    }

    /** Deletes every record of a signed-out account; false when any of them is still on disk. */
    @Synchronized
    fun deleteAccount(accountRef: String): Boolean = deleteRecordsUnder(File(root, journalHash(accountRef)))

    /** The camera and paste files every remaining record names, or null when that cannot be read. */
    @Synchronized
    fun originalNames(): Set<String>? = journaledOriginalNames(root)

    /**
     * Deletes expired records across conversations, retaining [protectedIds]. An unreadable record keeps its copies
     * at any age. A malformed record can expire only after the retention limit, once no local sources could still
     * belong to it. While any folder or entry cannot be inspected, no orphaned copy is deleted.
     */
    @Synchronized
    fun sweepExpired(protectedIds: Set<String> = emptySet()) {
        val now = clock()
        val held = protectedIds.mapTo(HashSet(), ::journalHash)
        var listedAll = true
        root
            .walkBottomUp()
            .onFail { _, _ -> listedAll = false }
            .onEnter { directory ->
                val invalidated = File(directory, INVALIDATED_CONVERSATION).exists()
                if (invalidated) finishInvalidatedConversation(directory, now)
                !invalidated
            }.forEach { file ->
                if (!file.isFile) {
                    if (!file.isDirectory && file != root) listedAll = false
                    return@forEach
                }
                if (file.extension == "json" && file.nameWithoutExtension in held) return@forEach
                when (readForSweep(file, now)) {
                    is RecordReadOutcome.Valid,
                    RecordReadOutcome.Malformed,
                    RecordReadOutcome.Unreadable,
                    -> held += file.nameWithoutExtension
                    RecordReadOutcome.Removable -> deleteRecord(file)
                }
            }
        if (listedAll) draftSources?.sweepOrphans(held, now - ttlMs)
        root.walkBottomUp().filter { it.isDirectory && it != root && it.list().isNullOrEmpty() }.forEach(File::delete)
    }

    /** Rechecks that a restore's record survived any sweeps or invalidation since it was read. */
    @Synchronized
    fun contains(operation: AttachmentCollectionOperation): Boolean {
        val file = fileFor(operation.accountRef, operation.groupIdHex, operation.id)
        if (File(file.parentFile, INVALIDATED_CONVERSATION).exists()) return false
        val saved = (readCollectionRecord(file, readFileBytes) as? RecordReadOutcome.Valid)?.operation ?: return false
        return saved.items.map { it.uri } == operation.items.map { it.uri }
    }

    /** Aged malformed records are removable only if neither their copies nor possible originals exist. */
    private fun readForSweep(
        file: File,
        now: Long,
    ): RecordReadOutcome {
        val outcome = readRecoverable(file, now)
        return if (outcome == RecordReadOutcome.Malformed && canExpireMalformed(file, now)) {
            RecordReadOutcome.Removable
        } else {
            outcome
        }
    }

    /** The same retention and positive source absence checks apply after a chat has been retired. */
    private fun canExpireMalformed(
        file: File,
        now: Long,
    ): Boolean {
        val modifiedAt = runCatching { file.lastModified() }.getOrDefault(0L)
        return modifiedAt > 0L &&
            now - modifiedAt > MALFORMED_COLLECTION_RECORD_TTL_MS &&
            draftSources?.hasNoSourcesFor(file.nameWithoutExtension) == true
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
                RecordReadOutcome.Malformed,
                RecordReadOutcome.Unreadable,
                -> return read
            }
        // A terminal write persists before unlinking. Keep its URIs across expiry until release succeeds.
        val pendingRelease =
            operation.phase == CollectionOperationPhase.FINISHED &&
                !releaseOriginals(draftSources?.ownedOriginals(operation).orEmpty(), finished = file)
        return when {
            pendingRelease -> RecordReadOutcome.Valid(operation)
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
        if (file.extension == RELEASE_EXTENSION) {
            val originals = ownedOriginals(file)
            if (draftSources == null || originals == null || !releaseOriginals(originals, finished = file)) return false
        }
        if (file.extension == "json" || file.extension == RELEASE_EXTENSION) {
            draftSources?.deleteKey(file.nameWithoutExtension)
        }
        return runCatching { unlinkMetadata(file) }.isSuccess
    }

    /**
     * Releases every original before removing the enclosing account or conversation metadata. While an original
     * cannot be deleted, or another record's ownership is unknown, the records stay so a retry still knows its name.
     */
    private fun deleteRecordsUnder(
        directory: File,
        keepMarker: Boolean = false,
    ): Boolean {
        if (!directory.exists()) return true
        val originals = ownedOriginals(directory) ?: return false
        if (!releaseOriginals(originals, finished = directory)) return false
        directory
            .walkBottomUp()
            .filter { it.isFile && (!keepMarker || it.name != INVALIDATED_CONVERSATION) }
            .forEach(::deleteRecord)
        if (keepMarker && directory.list()?.all { it == INVALIDATED_CONVERSATION } != true) return false
        return removeDirectory(directory) && !directory.exists()
    }

    /** Removes the conversation's unshared copies even when its original names must wait for another record. */
    private fun finishInvalidatedConversation(
        directory: File,
        sweepTime: Long? = null,
    ) {
        val records = directory.listFiles() ?: return
        records.filter { it.extension == "json" }.forEach { file ->
            draftSources?.deleteKey(file.nameWithoutExtension)
            // readRecoverable can rewrite valid records into a rejoined conversation. Retired records stay here.
            if (sweepTime != null &&
                readCollectionRecord(file, readFileBytes) == RecordReadOutcome.Malformed &&
                canExpireMalformed(file, sweepTime)
            ) {
                deleteRecord(file)
            }
        }
        deleteRecordsUnder(directory, keepMarker = true)
    }

    /** Filenames in untrusted text can keep a file alive but cannot prove ownership for deletion. */
    private fun ownedOriginals(directory: File): Set<File>? =
        runCatching {
            directory
                .walkTopDown()
                .onFail { _, error -> throw error }
                .filter { it.isFile && (it.extension == "json" || it.extension == RELEASE_EXTENSION) }
                .flatMap { file ->
                    val operation = decodeCollectionOperation(readFileBytes(file))
                    draftSources?.ownedOriginals(operation).orEmpty()
                }.toSet()
        }.getOrNull()

    /** Keep every original if the remaining records cannot prove which files are shared. */
    private fun releaseOriginals(
        released: Set<File>,
        finished: File? = null,
    ): Boolean {
        if (released.isEmpty()) return true
        val shared = journaledOriginalNames(root, excluding = finished) ?: return false
        return draftSources?.deleteOriginals(released, shared) != false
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
    ): File = File(conversationDirectory(accountRef, groupIdHex), journalHash(operationId) + JOURNAL_SUFFIX)
}

private sealed interface RecordReadOutcome {
    data class Valid(
        val operation: AttachmentCollectionOperation,
    ) : RecordReadOutcome

    data object Removable : RecordReadOutcome

    data object Malformed : RecordReadOutcome

    data object Unreadable : RecordReadOutcome
}

/** Reads complete metadata while keeping inaccessible files and unknown journal versions retryable. */
private fun readCollectionRecord(
    file: File,
    readFileBytes: (File) -> ByteArray,
): RecordReadOutcome =
    if (file.extension != "json") {
        RecordReadOutcome.Removable
    } else {
        try {
            val bytes = readFileBytes(file)
            runCatching { decodeCollectionOperation(bytes) }.fold(
                onSuccess = RecordReadOutcome::Valid,
                onFailure = { error ->
                    when (error) {
                        is UnsupportedCollectionJournalVersion -> RecordReadOutcome.Unreadable
                        is JSONException, is IllegalArgumentException -> RecordReadOutcome.Malformed
                        else -> throw error
                    }
                },
            )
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
                .put("uri", if (withUris || item.holdsPrivateSource) item.uri else "")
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
        .put("draftCaptionProof", operation.draftCaptionProof)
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
    if (json.getInt("v") != JOURNAL_VERSION) throw UnsupportedCollectionJournalVersion()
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
        draftCaptionProof = json.optString("draftCaptionProof").takeIf { it.isNotEmpty() },
        followUpAgentMentions =
            json
                .optJSONArray("followUpMentions")
                ?.let { array ->
                    List(array.length()) { array.optString(it) }.filter(String::isNotBlank)
                }.orEmpty(),
    )
}

private class UnsupportedCollectionJournalVersion : IllegalArgumentException("unknown journal version")
