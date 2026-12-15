package dev.ipf.whitenoise.android.share

import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.media.AndroidKeystoreDiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DiskByteCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-death bridge for one unresolved inbound share.
 *
 * The saved-state Bundle contains only [ShareRequest.requestId]. The potentially
 * large plaintext and URI list live in this small, encrypted, no-backup store
 * until the picker is dismissed or the request is staged.
 */
internal interface PendingShareRequestStore {
    /** Replaces the one encrypted recovery entry; false means the caller cannot acknowledge durable recovery. */
    fun save(request: ShareRequest): Boolean

    /** Reads only the matching bounded recovery token; absent or malformed entries return null. */
    fun load(requestId: String): ShareRequest?

    /** Removes only this request's encrypted entry, preserving a newer request with a different token. */
    fun remove(requestId: String)

    /** Clears the sole unresolved recovery entry when its route is explicitly abandoned. */
    fun clear()
}

/**
 * Serializes the single-entry store before dispatching blocking encryption and
 * disk work. Acquiring the mutex on the caller preserves intent order: a newer
 * request waits for an already-running cancelled write, then becomes the final
 * durable entry instead of being overwritten by stale work.
 */
internal class SerializedPendingShareRequestStore(
    private val delegate: PendingShareRequestStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val importRequest: (suspend (ShareRequest) -> ShareRequest)? = null,
    private val releaseRequest: (String) -> Unit = {},
    private val validateRequest: (ShareRequest) -> ShareRequest = { it },
    private val releaseAllRequests: () -> Unit = {},
) {
    /** Persists one request, clearing any superseded entry when the replacement cannot be retained. */
    suspend fun save(request: ShareRequest): Boolean =
        processMutex.withLock {
            withContext(ioDispatcher) {
                val prepared =
                    if (importRequest != null && !request.payload.importReady) {
                        val interrupted =
                            request.copy(
                                payload =
                                    request.payload.copy(
                                        streamUris = emptyList(),
                                        importReady = true,
                                        importErrors = listOf(ShareImportError.Interrupted),
                                    ),
                            )
                        if (!delegate.save(interrupted)) return@withContext false
                        importRequest.invoke(request)
                    } else {
                        request
                    }
                delegate.save(prepared).also { saved ->
                    if (!saved) {
                        delegate.clear()
                        releaseRequest(request.requestId)
                    }
                }
            }
        }

    /** Loads one request without racing a newer replacement or dismissal. */
    suspend fun load(requestId: String): ShareRequest? =
        processMutex.withLock {
            withContext(ioDispatcher) { delegate.load(requestId)?.let(validateRequest) }
        }

    /** Removes only the matching request after prior replacements settle. */
    suspend fun remove(requestId: String) {
        processMutex.withLock {
            withContext(ioDispatcher) {
                delegate.remove(requestId)
                releaseRequest(requestId)
            }
        }
    }

    /** Clears unresolved encrypted state after every earlier operation settles. */
    suspend fun clear() {
        processMutex.withLock {
            withContext(ioDispatcher) {
                delegate.clear()
                releaseAllRequests()
            }
        }
    }

    private companion object {
        /** Shared across Activity recreation because old cancelled I/O can outlive its wrapper. */
        val processMutex = Mutex()
    }
}

internal class EncryptedPendingShareRequestStore(
    private val cache: DiskByteCache,
) : PendingShareRequestStore {
    /** Rejects unsupported requests before replacing the one recoverable encrypted entry. */
    override fun save(request: ShareRequest): Boolean =
        if (request.requestId.isBlank() || request.payload.streamUris.size > MAX_PENDING_SHARE_URIS) {
            false
        } else {
            val encoded = encodePendingShareRequest(request)
            if (encoded.size > MAX_PENDING_SHARE_REQUEST_BYTES) {
                false
            } else {
                cache.clear()
                cache.put(request.requestId, encoded)
                cache.containsAfterHydration(request.requestId)
            }
        }

    /** Decodes only the requested encrypted snapshot and rejects malformed or token-mismatched contents. */
    override fun load(requestId: String): ShareRequest? =
        if (requestId.isBlank()) {
            null
        } else {
            cache.get(requestId)?.let { encoded ->
                decodePendingShareRequest(encoded, expectedRequestId = requestId)
            }
        }

    /** Removes one encrypted token without acknowledging or sending any staged content. */
    override fun remove(requestId: String) {
        if (requestId.isNotBlank()) cache.remove(requestId)
    }

    /** Clears recoverable plaintext from the encrypted store; private-original ownership is handled separately. */
    override fun clear() = cache.clear()

    companion object {
        private const val STORE_DIRECTORY = "pending-share-requests"
        private const val STORE_KEY_ALIAS = "whitenoise.pending_share_requests.aes_gcm.v1"

        /** Opens the bounded no-backup AES-GCM store using the app's Android Keystore key, away from Main. */
        fun create(context: Context): EncryptedPendingShareRequestStore {
            val app = context.applicationContext
            return EncryptedPendingShareRequestStore(
                DiskByteCache(
                    cacheDir = File(app.noBackupFilesDir, STORE_DIRECTORY),
                    maxBytes = PENDING_SHARE_REQUEST_CACHE_BYTES.toLong(),
                    maxEntryBytes = MAX_PENDING_SHARE_REQUEST_BYTES.toLong(),
                    keyProvider = AndroidKeystoreDiskByteCacheKeyProvider(STORE_KEY_ALIAS),
                ),
            )
        }
    }
}

/** Resolves no-backup storage and constructs the encrypted cache away from Main. */
internal suspend fun createPendingShareRequestStore(
    context: Context,
    factory: (Context) -> PendingShareRequestStore = { EncryptedPendingShareRequestStore.create(it) },
): PendingShareRequestStore = withContext(Dispatchers.IO) { factory(context) }

private const val PENDING_SHARE_REQUEST_VERSION = 1
internal const val MAX_PENDING_SHARE_REQUEST_BYTES = 4 * 1024 * 1024
internal const val PENDING_SHARE_REQUEST_CACHE_BYTES = MAX_PENDING_SHARE_REQUEST_BYTES + (64 * 1024)
internal const val MAX_PENDING_SHARE_URIS = 1_000

// Per-item errors, over-count rejection, and interruption/revalidation outcomes.
private const val MAX_PENDING_SHARE_ERRORS = SHARE_STREAM_MAX_ITEMS + 3

private const val KEY_VERSION = "version"
private const val KEY_REQUEST_ID = "request_id"
private const val KEY_TEXT = "text"
private const val KEY_STREAM_URIS = "stream_uris"
private const val KEY_MIME_TYPE = "mime_type"
private const val KEY_SHORTCUT_ID = "shortcut_id"

/** Encodes only recovery inputs/status; live objects and external-grant ownership never enter the snapshot. */
internal fun encodePendingShareRequest(request: ShareRequest): ByteArray {
    val streamUris = JSONArray()
    request.payload.streamUris.forEach { streamUris.put(it.toString()) }
    return JSONObject()
        .put(KEY_VERSION, PENDING_SHARE_REQUEST_VERSION)
        .put(KEY_REQUEST_ID, request.requestId)
        .putNullable(KEY_TEXT, request.payload.text)
        .put(KEY_STREAM_URIS, streamUris)
        .putNullable(KEY_MIME_TYPE, request.payload.intentMimeType)
        .putNullable(KEY_SHORTCUT_ID, request.shortcutId)
        .put("import_ready", request.payload.importReady)
        .put("import_rejected_count", request.payload.importRejectedCount)
        .put("import_errors", JSONArray(request.payload.importErrors.map { it.name }))
        .put("import_image_limit", request.payload.importImageLimitBytes ?: JSONObject.NULL)
        .put("import_document_limit", request.payload.importDocumentLimitBytes ?: JSONObject.NULL)
        .put("import_batch_limit", request.payload.importBatchLimitBytes ?: JSONObject.NULL)
        .toString()
        .toByteArray(Charsets.UTF_8)
}

/** Rejects unsupported versions, oversized snapshots and mismatched tokens before exposing recovered status or URIs. */
internal fun decodePendingShareRequest(
    encoded: ByteArray,
    expectedRequestId: String,
): ShareRequest? {
    if (encoded.isEmpty() || encoded.size > MAX_PENDING_SHARE_REQUEST_BYTES) return null
    return runCatching {
        val json = JSONObject(String(encoded, Charsets.UTF_8))
        require(json.getInt(KEY_VERSION) == PENDING_SHARE_REQUEST_VERSION)
        val requestId = json.getString(KEY_REQUEST_ID)
        require(requestId.isNotBlank() && requestId == expectedRequestId)
        val uriArray = json.getJSONArray(KEY_STREAM_URIS)
        require(uriArray.length() <= MAX_PENDING_SHARE_URIS)
        ShareRequest(
            payload =
                SharePayload(
                    text = json.nullableString(KEY_TEXT),
                    streamUris =
                        List(uriArray.length()) { index ->
                            Uri.parse(uriArray.getString(index)).also { require(it.toString().isNotBlank()) }
                        },
                    intentMimeType = json.nullableString(KEY_MIME_TYPE),
                    importReady = json.optBoolean("import_ready"),
                    importRejectedCount = json.optInt("import_rejected_count").coerceAtLeast(0),
                    importImageLimitBytes = json.optLong("import_image_limit", -1L).takeIf { it >= 0 },
                    importDocumentLimitBytes = json.optLong("import_document_limit", -1L).takeIf { it >= 0 },
                    importBatchLimitBytes = json.optLong("import_batch_limit", -1L).takeIf { it >= 0 },
                    importErrors =
                        json
                            .optJSONArray("import_errors")
                            ?.let { errors ->
                                List(errors.length().coerceAtMost(MAX_PENDING_SHARE_ERRORS)) {
                                    runCatching { ShareImportError.valueOf(errors.getString(it)) }
                                        .getOrDefault(ShareImportError.Interrupted)
                                }
                            }.orEmpty(),
                ),
            shortcutId = json.nullableString(KEY_SHORTCUT_ID),
            requestId = requestId,
        ).takeIf { it.payload.isSupported() }
    }.getOrNull()
}

/** Preserves absent optional fields without conflating them with the literal string "null". */
private fun JSONObject.putNullable(
    key: String,
    value: String?,
): JSONObject = put(key, value ?: JSONObject.NULL)

/** Restores optional snapshot text without changing its whitespace. */
private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

/** Acquired before optimistic queuing; each queued owner releases once on acceptance or removal. */
internal class PrivateShareSendLease private constructor(
    private val files: PrivateShareFiles,
    private val id: String,
) {
    /**
     * Returns one idempotent release per queued slot; final ownership ends only after every slot accepts or is
     * removed.
     */
    fun ownerReleases(
        count: Int,
        onFinalRelease: (PrivateShareSendLease) -> Unit,
    ): List<() -> Unit> {
        val owners = AtomicInteger(count)
        return List(count) {
            val released = AtomicBoolean(false)
            val release: () -> Unit = {
                if (released.compareAndSet(false, true) && owners.decrementAndGet() == 0) onFinalRelease(this)
            }
            release
        }
    }

    /** Must run on I/O; release is safe after an earlier acceptance callback. */
    fun release() = files.leases.releaseSend(id)

    companion object {
        /** Must run on I/O, before any queued item can appear or the shelf is cleared. */
        fun acquire(
            context: Context,
            uris: List<Uri>,
            account: String? = null,
        ): PrivateShareSendLease? {
            val files = PrivateShareFiles(context)
            val owned = uris.filter(files::owns)
            return if (owned.isEmpty()) {
                null
            } else {
                val id = UUID.randomUUID().toString()
                files.leases.holdSend(id, owned, account)
                PrivateShareSendLease(files, id)
            }
        }
    }
}

/** Opaque filesystem keys preserve the existing account/chat and pending-request lease layout. */
internal fun privateShareLeaseFile(
    root: File,
    kind: String,
    scope: String,
): File {
    val key =
        MessageDigest
            .getInstance("SHA-256")
            .digest(scope.toByteArray())
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    return File(root, "$kind-$key.lease")
}
