package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Build
import android.util.Log
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** The largest serialized journal record one operation may write. */
internal const val ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES = 256 * 1024

/** How long a journal record outlives its last update before it is deleted unread. */
internal const val ATTACHMENT_COLLECTION_JOURNAL_TTL_MS = 24L * 60 * 60 * 1000

private const val JOURNAL_VERSION = 1
private const val JOURNAL_DIRECTORY = "attachment_collections"
private const val JOURNAL_SUFFIX = ".json"
private const val JOURNAL_NAME_HEX_CHARS = 32

/**
 * Metadata-only record of in-progress collection sends, so a restarted process can tell what MDK already
 * accepted and what still needs sending. It holds ids, provider URIs, states, MDK send tokens and the save times
 * of the draft a sent caption was read from — never attachment bytes, captions or file names — and lives under
 * no-backup storage, one file per operation,
 * grouped by hashed account and conversation. Once no live operation holds them, sources expire after [ttlMs].
 * IDs needed to consume a native draft survive expiry until their acceptance can be reconciled.
 */
@Suppress("TooManyFunctions") // The synchronized metadata store owns lifetimes, expiry and record verification.
internal class AttachmentCollectionJournal(
    noBackupDirectory: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = ATTACHMENT_COLLECTION_JOURNAL_TTL_MS,
    private val draftSources: CollectionDraftSourceFiles? = null,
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
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, target.name + ".tmp")
            temporary.writeBytes(bytes)
            check(temporary.renameTo(target)) { "journal rename failed" }
            if (operation.phase == CollectionOperationPhase.FINISHED) {
                draftSources?.deleteKey(target.nameWithoutExtension)
            }
        }.isSuccess
    }

    /** Every live operation recorded for one conversation, oldest first; expired or unreadable records go. */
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
                readRecoverable(file, now)?.takeIf { it.accountRef == accountRef && it.groupIdHex == groupIdHex }
                    ?: run {
                        deleteRecord(file)
                        null
                    }
            }.sortedBy { it.createdAtMs }
    }

    /** Deletes one operation's record, after terminal success, discard or destination invalidation. */
    @Synchronized
    fun delete(
        accountRef: String,
        groupIdHex: String,
        operationId: String,
    ) {
        deleteRecord(fileFor(accountRef, groupIdHex, operationId))
    }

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

    /** Deletes expired or unreadable records across conversations, retaining [protectedIds] and their sources. */
    @Synchronized
    fun sweepExpired(protectedIds: Set<String> = emptySet()) {
        val now = clock()
        val held = protectedIds.mapTo(HashSet(), ::journalHash)
        root.walkBottomUp().filter(File::isFile).forEach { file ->
            if (file.extension == "json" && file.nameWithoutExtension in held) return@forEach
            if (readRecoverable(file, now) == null) {
                deleteRecord(file)
            } else {
                held += file.nameWithoutExtension
            }
        }
        draftSources?.sweepOrphans(held, now - ttlMs)
        root.walkBottomUp().filter { it.isDirectory && it != root && it.list().isNullOrEmpty() }.forEach(File::delete)
    }

    /** Rechecks that a restore's record survived any sweeps or invalidation since it was read. */
    @Synchronized
    fun contains(operation: AttachmentCollectionOperation): Boolean {
        val file = fileFor(operation.accountRef, operation.groupIdHex, operation.id)
        val saved = readCollectionRecord(file) ?: return false
        return saved.items.map { it.uri } == operation.items.map { it.uri }
    }

    /** An expired record can still prove native ownership; keep its IDs and tokens and release its sources. */
    private fun readRecoverable(
        file: File,
        now: Long,
    ): AttachmentCollectionOperation? {
        val operation = readCollectionRecord(file) ?: return null
        return when {
            now - operation.updatedAtMs <= ttlMs -> operation
            !operation.mayNeedStoredDraftCleanup -> null
            else -> {
                val metadata = operation.copy(items = operation.items.map { it.copy(uri = "") })
                if (metadata == operation || write(metadata)) {
                    draftSources?.deleteKey(file.nameWithoutExtension)
                    metadata
                } else {
                    operation
                }
            }
        }
    }

    /** Removes a metadata record and the corresponding operation's private plaintext sources. */
    private fun deleteRecord(file: File) {
        if (file.extension == "json") draftSources?.deleteKey(file.nameWithoutExtension)
        file.delete()
    }

    /** Releases every operation-owned body before removing the enclosing account or conversation metadata. */
    private fun deleteRecordsUnder(directory: File) {
        directory.walkBottomUp().filter(File::isFile).forEach(::deleteRecord)
        directory.deleteRecursively()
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

/** Reads only complete, valid metadata records. */
private fun readCollectionRecord(file: File): AttachmentCollectionOperation? {
    if (file.extension != "json") return null
    return runCatching { decodeCollectionOperation(file.readBytes()) }.getOrNull()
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
                .put("uri", if (withUris || item.storedDraft?.fileBacked == true) item.uri else "")
                .put("kind", item.kind.name)
                .put("state", item.state.name)
                .put("draft", item.storedDraft?.let(::encodeStoredCollectionDraft)),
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
        .put("sentCaption", operation.sentCaption?.let(::encodeSentCaption))
        .put("chunks", chunks)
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

/** Keeps the token and the draft save a caption was read from; never the caption itself. */
private fun encodeSentCaption(caption: CollectionSentCaption): JSONObject =
    JSONObject()
        .put("token", caption.clientToken)
        .put("draftCreated", caption.draftCreatedAtMs)
        .put("draftUpdated", caption.draftUpdatedAtMs)
        .put("replyTarget", caption.replyTarget)
        .put("taggedContentDigest", caption.taggedContentDigest)

/** Reads a caption record, or null from a record written before captions were journaled. */
private fun decodeSentCaption(json: JSONObject?): CollectionSentCaption? =
    json?.let {
        CollectionSentCaption(
            it.getString("token"),
            it.getLong("draftCreated"),
            it.getLong("draftUpdated"),
            it.optString("replyTarget").takeIf(String::isNotEmpty),
            it.optString("taggedContentDigest").takeIf(String::isNotEmpty),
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
                            )
                        },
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
        sentCaption = decodeSentCaption(json.optJSONObject("sentCaption")),
    )
}

private val sourceName = Regex("""account_[0-9a-f]{64}_collection-([0-9a-f]{32})-[0-9]+\.[a-zA-Z0-9]+(?:\.partial)?""")

/** These files have their own journal-backed expiry, separate from ordinary short-lived exports. */
internal fun isCollectionDraftSource(name: String): Boolean = sourceName.matches(name)

/** Private, operation-owned sources independent of composer presentation, keyed like the metadata journal. */
internal class CollectionDraftSourceFiles(
    cacheDir: File,
) {
    private val root = File(cacheDir, MediaCacheDirs.SHARED)

    /** Names the copy so both the collection journal and existing account wipe can release it. */
    fun fileFor(
        context: Context,
        operation: AttachmentCollectionOperation,
        position: Int,
        suffix: String,
    ): File {
        val owner = sharedPlaintextPrefix(context, operation.accountRef)
        return File(root, "${owner}collection-${journalHash(operation.id)}-$position$suffix")
    }

    /** Releases only files named by this operation's journal key. */
    fun deleteKey(key: String) {
        sources().filter { (_, owner) -> owner == key }.forEach { (file, _) -> file.delete() }
    }

    /** Bounds sources left if the process stopped before the operation's journal was committed. */
    fun sweepOrphans(
        held: Set<String>,
        cutoff: Long,
    ) {
        sources().forEach { (file, owner) ->
            if (owner !in held && file.lastModified() < cutoff) file.delete()
        }
    }

    /** Enumerates only the files owned by collection operations, including partial copies. */
    private fun sources(): List<Pair<File, String>> =
        root.listFiles().orEmpty().mapNotNull { file ->
            val match = sourceName.matchEntire(file.name)
            match?.groupValues?.get(1)?.let { file to it }
        }
}

/** The scheduler that owns one visible transfer card. */
internal enum class AttachmentTransferOwner(
    val label: String,
) {
    UserInitiatedJob("user_initiated_job"),
    WorkManager("work_manager"),
}

/** How one scheduler run of a transfer ended, as recorded in the diagnostics. */
internal enum class AttachmentTransferOutcome(
    val label: String,
) {
    /** The attachment was retained locally. */
    Completed("completed"),

    /** The run ended without retaining the attachment and will not retry. */
    Failed("failed"),

    /** The run ended without retaining the attachment and the scheduler will run it again. */
    Retrying("retrying"),

    /** The scheduler or the process stopped the run, leaving retry ownership with the scheduler. */
    Stopped("stopped"),
}

/** Proof that a run began a transfer, so that only that run, and not an older one, can end it. */
internal class AttachmentTransferToken internal constructor(
    internal val key: Int,
    internal val sequence: Long,
)

/**
 * Process-wide record of the transfers whose notification card is currently live.
 *
 * Each logical attachment has at most one live entry, keyed by its stable job id: a handoff between schedulers
 * replaces the entry instead of counting it twice, and a stale run that ends after its replacement began cannot
 * remove the replacement. Entries carry only a process-local sequence number, the owning scheduler and an
 * attempt, so the diagnostics tie a card to its owner and outcome without naming any account, conversation,
 * message or file.
 *
 * [onLiveCountChanged] runs under the ledger lock with the new count, so counts reach it in order. It must not
 * call back into the ledger.
 */
internal class AttachmentTransferLedger(
    private val onLiveCountChanged: (Int) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var nextSequence = 1L
    private val live = mutableMapOf<Int, LiveTransfer>()

    private class LiveTransfer(
        val sequence: Long,
        val owner: AttachmentTransferOwner,
    )

    /** How many transfers currently have a live card. */
    fun liveCount(): Int = synchronized(lock) { live.size }

    /**
     * Records that [owner] began presenting the transfer with stable id [key], on scheduler [attempt] when it
     * has one. A transfer already live under [key] is replaced, which is how a handoff between schedulers
     * keeps one presentation for the attachment.
     */
    fun begin(
        key: Int,
        owner: AttachmentTransferOwner,
        attempt: Int? = null,
    ): AttachmentTransferToken =
        synchronized(lock) {
            val sequence = nextSequence++
            val previous = live.put(key, LiveTransfer(sequence, owner))
            val attemptLabel = attempt?.toString() ?: "n/a"
            val replaced = previous?.let { " replaced_seq=${it.sequence} replaced_owner=${it.owner.label}" }.orEmpty()
            log("attachment_transfer begin seq=$sequence owner=${owner.label} attempt=$attemptLabel$replaced")
            if (previous == null) onLiveCountChanged(live.size)
            AttachmentTransferToken(key, sequence)
        }

    /**
     * Ends the run that began [token] with [outcome]. Returns false, changing nothing, when that run was
     * already ended or has been replaced by a newer one.
     */
    fun end(
        token: AttachmentTransferToken,
        outcome: AttachmentTransferOutcome,
    ): Boolean =
        synchronized(lock) {
            val current = live[token.key]
            if (current == null || current.sequence != token.sequence) {
                log("attachment_transfer end_ignored seq=${token.sequence} outcome=${outcome.label}")
                false
            } else {
                live.remove(token.key)
                log(
                    "attachment_transfer end seq=${token.sequence} owner=${current.owner.label} " +
                        "outcome=${outcome.label}",
                )
                onLiveCountChanged(live.size)
                true
            }
        }
}

/** Explicit work can attempt promotion on Android 12+ only while an app activity is started. */
internal fun shouldPromoteAttachmentWorker(
    priority: AttachmentDownloadPriority,
    hasStartedActivity: Boolean,
    sdkInt: Int,
): Boolean {
    val canStart = sdkInt < Build.VERSION_CODES.S || hasStartedActivity
    return priority == AttachmentDownloadPriority.Interactive && canStart
}

/** Records a card only after WorkManager completes promotion. Denial leaves the durable worker running normally. */
internal suspend fun AttachmentTransferLedger.admitPromotedWorker(
    jobId: Int,
    attempt: Int,
    promote: suspend () -> Unit,
): AttachmentTransferToken? {
    try {
        promote()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        Log.w("DMAttachmentWorker", "attachment_foreground_unavailable type=${failure.javaClass.simpleName}")
        return null
    }
    return begin(jobId, AttachmentTransferOwner.WorkManager, attempt)
}
