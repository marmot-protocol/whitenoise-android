package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.core.isSourceExpiredAt
import dev.ipf.whitenoise.android.media.AndroidKeystoreDiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DiskByteCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One unresolved in-app forward: everything the picker needs to restore after
 * process death without substituting any live account for a bound owner.
 *
 * [payloads] keep the accepted source identity and original timeline order.
 * [destinationAccountRef] and [selectedGroupIds] mirror the picker's current
 * choices; both are revalidated against live accounts and live destination
 * chats before the restored request can be accepted.
 */
internal data class PendingForwardRequest(
    val requestId: String,
    val sourceAccountRef: String,
    val originGroupIdHex: String,
    val payloads: List<ForwardMessagePayload>,
    val destinationAccountRef: String?,
    val selectedGroupIds: List<String>,
)

/**
 * Process-death bridge for the single unresolved forward request. Content is
 * encrypted at rest in no-backup storage, mirroring the inbound-share store:
 * plaintext message text never reaches backups or the saved-state Bundle.
 */
internal interface PendingForwardRequestStore {
    /** Persists [request] as the single unresolved entry; false when it cannot be retained. */
    fun save(request: PendingForwardRequest): Boolean

    /** Returns the single unresolved request, if a decodable one exists. */
    fun load(): PendingForwardRequest?

    /** Removes the entry only when its id matches [requestId]. */
    fun remove(requestId: String)

    /** Drops the unresolved entry unconditionally. */
    fun clear()
}

/**
 * Runs blocking encryption and disk work, including first-use store creation, on [ioDispatcher], which must run
 * one task at a time in dispatch order. A newer request or dismissal then always lands after an in-flight write
 * instead of being overwritten by stale work. Nothing is held on the caller's dispatcher, so a caller whose
 * dispatcher stops running cannot block later work.
 */
internal class SerializedPendingForwardRequestStore(
    delegateProvider: () -> PendingForwardRequestStore,
    private val ioDispatcher: CoroutineDispatcher = processLane,
) {
    private val delegate by lazy(delegateProvider)

    /** Wraps an already-owned store without changing its existing lifetime. */
    constructor(
        delegate: PendingForwardRequestStore,
        ioDispatcher: CoroutineDispatcher = processLane,
    ) : this({ delegate }, ioDispatcher)

    /** Serializes one save on the process lane. */
    suspend fun save(
        request: PendingForwardRequest,
        requireExistingId: Boolean = false,
    ): Boolean =
        withContext(ioDispatcher) {
            if (requireExistingId && delegate.load()?.requestId != request.requestId) return@withContext false
            delegate.save(request).also { saved ->
                if (!saved) delegate.clear()
            }
        }

    /** Serializes one load on the process lane. */
    suspend fun load(): PendingForwardRequest? = withContext(ioDispatcher) { delegate.load() }

    /** Serializes one id-matched removal on the process lane. */
    suspend fun remove(requestId: String) = withContext(ioDispatcher) { delegate.remove(requestId) }

    /** Removes the still-current entry on the process lane only after its owner predicate authorizes deletion. */
    suspend fun removeIf(shouldRemove: (PendingForwardRequest) -> Boolean): Boolean =
        withContext(ioDispatcher) {
            val request = delegate.load()?.takeIf(shouldRemove) ?: return@withContext false
            delegate.remove(request.requestId)
            true
        }

    /** Serializes an unconditional clear on the process lane. */
    suspend fun clear() = withContext(ioDispatcher) { delegate.clear() }

    private companion object {
        /** Shared across Activity recreation because old cancelled I/O can outlive its wrapper. */
        val processLane = Dispatchers.IO.limitedParallelism(1)
    }
}

/**
 * App-state facade over the encrypted pending-forward store. Writes and
 * discards are fire-and-forget on the app scope so UI callers never block;
 * loads run inline for the restore path. The store itself is created lazily
 * on first use and can be replaced by tests through [override].
 */
internal class ForwardRequestPersistence(
    private val scope: CoroutineScope,
    private val storeProvider: () -> SerializedPendingForwardRequestStore,
) {
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    val openPickerIds = mutableSetOf<String>()

    private var overrideStore: SerializedPendingForwardRequestStore? = null

    private val store: SerializedPendingForwardRequestStore
        get() = overrideStore ?: storeProvider()

    /** Test seam replacing the encrypted on-disk pending-forward store. */
    fun override(store: SerializedPendingForwardRequestStore) {
        overrideStore = store
    }

    /** Mirrors one unresolved forward request into encrypted no-backup storage. */
    fun persist(
        request: PendingForwardRequest,
        restored: Boolean = false,
    ) {
        scope.launch {
            store.save(request, requireExistingId = restored)
            changes.update { it + 1 }
        }
    }

    /** Discards an unresolved forward request after explicit dismissal or acceptance. */
    fun discard(requestId: String) {
        scope.launch {
            store.remove(requestId)
            changes.update { it + 1 }
        }
    }

    /** Loads the unresolved forward request, if any, for process-recreation restore. */
    suspend fun load(): PendingForwardRequest? = store.load()

    /** Retires both ends of a forward involving the removed profile without interrupting another profile's forward. */
    suspend fun removeForAccount(account: String) {
        val removed =
            store.removeIf { request ->
                request.sourceAccountRef == account || request.destinationAccountRef == account
            }
        if (removed) changes.update { it + 1 }
    }

    /**
     * Retires [account]'s unresolved forward once any source's saved disappearing deadline has passed at [nowSeconds],
     * so expired text does not wait in the encrypted slot until its chat is reopened (#6383). Like [discard], it runs
     * on the app scope, so a retention sweep never waits on the store.
     */
    fun discardExpired(
        account: String,
        nowSeconds: ULong,
    ) {
        scope.launch {
            val removed =
                store.removeIf { request ->
                    request.sourceAccountRef == account && request.payloads.any { it.isSourceExpiredAt(nowSeconds) }
                }
            if (removed) changes.update { it + 1 }
        }
    }

    /**
     * Reconciles the encrypted entry with an authoritative account inventory. This also completes cleanup when the
     * process died between native deletion and Android cleanup. An absent or superseded inventory cannot retire it.
     */
    suspend fun retainAccounts(
        saved: Set<String>,
        current: () -> Boolean,
    ) {
        val removed =
            store.removeIf { request ->
                val missingDestination = request.destinationAccountRef?.let { it !in saved } == true
                current() && (request.sourceAccountRef !in saved || missingDestination)
            }
        if (removed) changes.update { it + 1 }
    }

    /** Drops any unresolved request when the active session is retired. */
    suspend fun clear() {
        store.clear()
        changes.update { it + 1 }
    }
}

/** Uses only an accepted account list to repair durable forwards left by a process killed during a wipe. */
internal suspend fun WhiteNoiseAppState.reconcilePendingForwardOwners(
    accounts: List<AccountSummaryFfi>,
    generation: Long,
) {
    val saved = accounts.mapTo(mutableSetOf(), AccountSummaryFfi::label)
    runCatchingCancellable {
        forwardRequestPersistence.retainAccounts(saved) { accountListLifetime.isCurrent(generation) }
    }.onFailure { appStateDebug(it) { "pending forward cleanup will retry after the next account read" } }
}

internal class EncryptedPendingForwardRequestStore(
    private val cache: DiskByteCache,
) : PendingForwardRequestStore {
    /** Encrypts and stores [request], replacing any previous entry. */
    override fun save(request: PendingForwardRequest): Boolean {
        val valid =
            request.requestId.isNotBlank() &&
                request.sourceAccountRef.isNotBlank() &&
                request.payloads.isNotEmpty()
        val encoded = if (valid) encodePendingForwardRequest(request) else null
        if (encoded == null || encoded.size > MAX_PENDING_FORWARD_REQUEST_BYTES) return false
        cache.clear()
        cache.put(ENTRY_KEY, encoded)
        return cache.containsAfterHydration(ENTRY_KEY)
    }

    /** Decrypts and decodes the single entry, or null when absent or malformed. */
    override fun load(): PendingForwardRequest? = cache.get(ENTRY_KEY)?.let(::decodePendingForwardRequest)

    /** Removes only the matching entry so a stale dismisser cannot delete a newer request. */
    override fun remove(requestId: String) {
        if (requestId.isNotBlank() && load()?.requestId == requestId) cache.remove(ENTRY_KEY)
    }

    /** Deletes the encrypted entry unconditionally. */
    override fun clear() = cache.clear()

    companion object {
        private const val ENTRY_KEY = "pending-forward-request"
        private const val STORE_DIRECTORY = "pending-forward-requests"
        private const val STORE_KEY_ALIAS = "whitenoise.pending_forward_requests.aes_gcm.v1"
        private const val PENDING_FORWARD_REQUEST_CACHE_BYTES = 512 * 1024
        internal const val MAX_PENDING_FORWARD_REQUEST_BYTES = 256 * 1024

        @Volatile
        private var processInstance: SerializedPendingForwardRequestStore? = null

        /** One process-wide store: every picker surface shares the single unresolved entry. */
        fun forContext(context: Context): SerializedPendingForwardRequestStore =
            processInstance ?: synchronized(this) {
                processInstance ?: SerializedPendingForwardRequestStore(delegateProvider = { create(context) })
                    .also { processInstance = it }
            }

        /** Builds the keystore-encrypted store rooted in no-backup storage. */
        fun create(context: Context): EncryptedPendingForwardRequestStore {
            val app = context.applicationContext
            return EncryptedPendingForwardRequestStore(
                DiskByteCache(
                    cacheDir = File(app.noBackupFilesDir, STORE_DIRECTORY),
                    maxBytes = PENDING_FORWARD_REQUEST_CACHE_BYTES.toLong(),
                    maxEntryBytes = MAX_PENDING_FORWARD_REQUEST_BYTES.toLong(),
                    keyProvider = AndroidKeystoreDiskByteCacheKeyProvider(STORE_KEY_ALIAS),
                ),
            )
        }
    }
}

private const val KEY_VERSION = "version"
private const val KEY_REQUEST_ID = "requestId"
private const val KEY_SOURCE_ACCOUNT = "sourceAccountRef"
private const val KEY_ORIGIN_GROUP = "originGroupIdHex"
private const val KEY_DESTINATION_ACCOUNT = "destinationAccountRef"
private const val KEY_SELECTED_GROUPS = "selectedGroupIds"
private const val KEY_PAYLOADS = "payloads"
private const val KEY_KIND = "kind"
private const val KEY_SOURCE_GROUP = "sourceGroupIdHex"
private const val KEY_SOURCE_MESSAGE = "sourceMessageIdHex"
private const val KEY_TEXT = "text"
private const val KEY_CAPTION = "caption"
private const val KEY_EXPIRES_AT = "expiresAtSeconds"
private const val KEY_ATTACHMENTS = "attachments"
private const val KEY_ATTACHMENT_INDEX = "attachmentIndex"
private const val KEY_REFERENCE = "reference"
private const val KEY_NATIVE_SOURCE_MESSAGE = "nativeSourceMessageIdHex"
private const val KEY_LOCATORS = "locators"
private const val KEY_LOCATOR_KIND = "kind"
private const val KEY_LOCATOR_VALUE = "value"
private const val KEY_CIPHERTEXT_SHA256 = "ciphertextSha256"
private const val KEY_PLAINTEXT_SHA256 = "plaintextSha256"
private const val KEY_NONCE_HEX = "nonceHex"
private const val KEY_FILE_NAME = "fileName"
private const val KEY_DISPLAY_NAME = "displayName"
private const val KEY_MEDIA_TYPE = "mediaType"
private const val KEY_MEDIA_VERSION = "mediaVersion"
private const val KEY_SOURCE_EPOCH = "sourceEpoch"
private const val KEY_SOURCE_EPOCH_IDENTITY = "sourceEpochIdentity"
private const val KEY_DIM = "dim"
private const val KEY_THUMBHASH = "thumbhash"
private const val KIND_TEXT = "text"
private const val KIND_MEDIA = "media"
private const val FORMAT_VERSION = 1

/** Encodes one pending request as versioned JSON bytes. */
internal fun encodePendingForwardRequest(request: PendingForwardRequest): ByteArray =
    JSONObject()
        .put(KEY_VERSION, FORMAT_VERSION)
        .put(KEY_REQUEST_ID, request.requestId)
        .put(KEY_SOURCE_ACCOUNT, request.sourceAccountRef)
        .put(KEY_ORIGIN_GROUP, request.originGroupIdHex)
        .put(KEY_DESTINATION_ACCOUNT, request.destinationAccountRef ?: JSONObject.NULL)
        .put(KEY_SELECTED_GROUPS, JSONArray(request.selectedGroupIds))
        .put(KEY_PAYLOADS, JSONArray(request.payloads.map(::encodePayload)))
        .toString()
        .encodeToByteArray()

/** Decodes versioned JSON bytes, returning null for malformed or skewed input. */
@Suppress("SwallowedException", "TooGenericExceptionCaught")
internal fun decodePendingForwardRequest(encoded: ByteArray): PendingForwardRequest? =
    try {
        val json = JSONObject(encoded.decodeToString())
        val requestId = json.getString(KEY_REQUEST_ID)
        if (json.getInt(KEY_VERSION) != FORMAT_VERSION || requestId.isBlank()) {
            null
        } else {
            val payloadsJson = json.getJSONArray(KEY_PAYLOADS)
            PendingForwardRequest(
                requestId = requestId,
                sourceAccountRef = json.getString(KEY_SOURCE_ACCOUNT),
                originGroupIdHex = json.getString(KEY_ORIGIN_GROUP),
                destinationAccountRef =
                    json.optString(KEY_DESTINATION_ACCOUNT).takeIf {
                        !json.isNull(KEY_DESTINATION_ACCOUNT) && it.isNotBlank()
                    },
                selectedGroupIds =
                    json.getJSONArray(KEY_SELECTED_GROUPS).let { array ->
                        List(array.length()) { index -> array.getString(index) }
                    },
                payloads =
                    List(payloadsJson.length()) { index ->
                        decodePayload(payloadsJson.getJSONObject(index))
                    },
            ).takeIf { it.payloads.isNotEmpty() }
        }
    } catch (malformed: Exception) {
        // Any malformed or version-skewed entry is unrecoverable state, never a crash.
        null
    }

/** Encodes one payload, preserving its kind, source identity, and order. */
private fun encodePayload(payload: ForwardMessagePayload): JSONObject =
    when (payload) {
        is ForwardMessagePayload.Text ->
            JSONObject()
                .put(KEY_KIND, KIND_TEXT)
                .put(KEY_SOURCE_GROUP, payload.sourceGroupIdHex)
                .put(KEY_SOURCE_MESSAGE, payload.sourceMessageIdHex)
                .put(KEY_TEXT, payload.text)
                .put(KEY_EXPIRES_AT, payload.expiresAtSeconds?.toString() ?: JSONObject.NULL)
        is ForwardMessagePayload.Media ->
            JSONObject()
                .put(KEY_KIND, KIND_MEDIA)
                .put(KEY_SOURCE_GROUP, payload.sourceGroupIdHex)
                .put(KEY_SOURCE_MESSAGE, payload.sourceMessageIdHex)
                .put(KEY_CAPTION, payload.caption ?: JSONObject.NULL)
                .put(KEY_EXPIRES_AT, payload.expiresAtSeconds?.toString() ?: JSONObject.NULL)
                .put(
                    KEY_ATTACHMENTS,
                    JSONArray(
                        payload.attachments.map { attachment ->
                            JSONObject()
                                .put(KEY_ATTACHMENT_INDEX, attachment.attachmentIndex)
                                .put(KEY_REFERENCE, attachment.reference?.let(::encodeReference) ?: JSONObject.NULL)
                                .put(
                                    KEY_NATIVE_SOURCE_MESSAGE,
                                    attachment.nativeSourceMessageIdHex ?: JSONObject.NULL,
                                )
                        },
                    ),
                )
    }

/** Decodes one payload back into its typed form. */
private fun decodePayload(json: JSONObject): ForwardMessagePayload =
    when (val kind = json.getString(KEY_KIND)) {
        KIND_TEXT ->
            ForwardMessagePayload.Text(
                sourceGroupIdHex = json.getString(KEY_SOURCE_GROUP),
                sourceMessageIdHex = json.getString(KEY_SOURCE_MESSAGE),
                text = json.getString(KEY_TEXT),
                // Text saved before forwards carried a deadline has no key, so it decodes as none (#6383).
                expiresAtSeconds = json.optNullableString(KEY_EXPIRES_AT)?.toULong(),
            )
        KIND_MEDIA -> {
            val attachments = json.getJSONArray(KEY_ATTACHMENTS)
            ForwardMessagePayload.Media(
                sourceGroupIdHex = json.getString(KEY_SOURCE_GROUP),
                sourceMessageIdHex = json.getString(KEY_SOURCE_MESSAGE),
                caption = json.optNullableString(KEY_CAPTION),
                expiresAtSeconds = json.optNullableString(KEY_EXPIRES_AT)?.toULong(),
                attachments =
                    List(attachments.length()) { index ->
                        val attachment = attachments.getJSONObject(index)
                        ForwardAttachmentSource(
                            attachmentIndex = attachment.getInt(KEY_ATTACHMENT_INDEX),
                            reference =
                                if (attachment.isNull(KEY_REFERENCE)) {
                                    null
                                } else {
                                    decodeReference(attachment.getJSONObject(KEY_REFERENCE))
                                },
                            nativeSourceMessageIdHex = attachment.optNullableString(KEY_NATIVE_SOURCE_MESSAGE),
                        )
                    },
            )
        }
        else -> throw IllegalArgumentException("unknown forward payload kind: $kind")
    }

/** Encodes every field of one media attachment reference. */
private fun encodeReference(reference: MediaAttachmentReferenceFfi): JSONObject =
    JSONObject()
        .put(
            KEY_LOCATORS,
            JSONArray(
                reference.locators.map { locator ->
                    JSONObject()
                        .put(KEY_LOCATOR_KIND, locator.kind)
                        .put(KEY_LOCATOR_VALUE, locator.value)
                },
            ),
        ).put(KEY_CIPHERTEXT_SHA256, reference.ciphertextSha256)
        .put(KEY_PLAINTEXT_SHA256, reference.plaintextSha256)
        .put(KEY_NONCE_HEX, reference.nonceHex)
        .put(KEY_FILE_NAME, reference.fileName)
        .put(KEY_DISPLAY_NAME, reference.displayName)
        .put(KEY_MEDIA_TYPE, reference.mediaType)
        .put(KEY_MEDIA_VERSION, reference.version.name)
        .put(KEY_SOURCE_EPOCH, reference.sourceEpoch.toString())
        // Source references come from received history, which MDK projects with no upload identity, so this
        // is null in practice; it is kept only so the encoding stays field for field.
        .put(KEY_SOURCE_EPOCH_IDENTITY, reference.sourceEpochIdentity ?: JSONObject.NULL)
        .put(KEY_DIM, reference.dim ?: JSONObject.NULL)
        .put(KEY_THUMBHASH, reference.thumbhash ?: JSONObject.NULL)

/** Decodes one media attachment reference field-for-field. */
private fun decodeReference(json: JSONObject): MediaAttachmentReferenceFfi {
    val locators = json.getJSONArray(KEY_LOCATORS)
    return MediaAttachmentReferenceFfi(
        locators =
            List(locators.length()) { index ->
                val locator = locators.getJSONObject(index)
                MediaLocatorFfi(
                    kind = locator.getString(KEY_LOCATOR_KIND),
                    value = locator.getString(KEY_LOCATOR_VALUE),
                )
            },
        ciphertextSha256 = json.getString(KEY_CIPHERTEXT_SHA256),
        plaintextSha256 = json.getString(KEY_PLAINTEXT_SHA256),
        nonceHex = json.getString(KEY_NONCE_HEX),
        fileName = json.getString(KEY_FILE_NAME),
        displayName = json.optString(KEY_DISPLAY_NAME, ""),
        mediaType = json.getString(KEY_MEDIA_TYPE),
        version = EncryptedMediaVersionFfi.valueOf(json.getString(KEY_MEDIA_VERSION)),
        sourceEpoch = json.getString(KEY_SOURCE_EPOCH).toULong(),
        // Requests stored before MarmotKit carried upload branch identity omit the key.
        sourceEpochIdentity = json.optNullableString(KEY_SOURCE_EPOCH_IDENTITY),
        dim = json.optNullableString(KEY_DIM),
        thumbhash = json.optNullableString(KEY_THUMBHASH),
    )
}

/** The string at [key], or null when the value is JSON null or the key is absent. */
private fun JSONObject.optNullableString(key: String): String? = if (isNull(key)) null else getString(key)

/** True while [accountRef] can still own one side of a forwarding operation. */
internal fun WhiteNoiseAppState.isForwardOwnerSignedIn(accountRef: String): Boolean =
    accounts.any {
        it.label == accountRef && it.isSignedInSigningAccount()
    }
