@file:Suppress("ReturnCount") // Guard returns keep encrypted-store failures explicit and fail closed.

package dev.ipf.whitenoise.android.media.editor

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.media.MediaPipeline
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal interface EditorEncryptedPayloadStore {
    fun prepare()

    fun contains(key: String): Boolean

    fun get(key: String): ByteArray?

    fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean

    /** Deletes [key], or returns false while a file of it is left. */
    fun remove(key: String): Boolean

    /** Removes payloads with no session or active pick reference, including payloads missing a lease record. */
    fun retainOnly(keys: Set<String>): Boolean

    /** Deletes every encrypted original and retires the disk keys when no session may use them. */
    fun clear()
}

internal data class EditorSourceLease(
    val id: String,
    val sha256Hex: String,
    val plaintextBytes: Int,
    val references: Int,
    val createdAtMs: Long,
)

/** A single pick admitted for [accountRef], including the time spent waiting for its provider. */
internal class EditorSourceStaging internal constructor(
    val accountRef: String,
)

internal sealed interface EditorSourceStageResult {
    /**
     * The stored [lease] and the [sourceBytes] it holds, which a caller prepares from instead of reading the
     * encrypted store back. A reused lease matched the same digest and size, so its payload equals these bytes.
     */
    class Success(
        val lease: EditorSourceLease,
        val sourceBytes: ByteArray,
    ) : EditorSourceStageResult

    data object Empty : EditorSourceStageResult

    data object TooLarge : EditorSourceStageResult

    data object BudgetExceeded : EditorSourceStageResult

    data object Unavailable : EditorSourceStageResult
}

@Suppress("TooManyFunctions") // Cohesive lifecycle API for encrypted source leases.
internal class EditorSourceStore(
    private val payloads: EditorEncryptedPayloadStore,
    private val records: EditorStringStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val maxSourceBytes: Int = MAX_SOURCE_BYTES,
    private val maxTotalBytes: Long = MAX_TOTAL_SOURCE_BYTES,
) {
    private val lock = Any()
    private var loaded = false
    private var leases = linkedMapOf<String, EditorSourceLease>()
    private val staging = linkedMapOf<EditorSourceStaging, String?>()

    /** Opens the pick before provider I/O so an account wipe can see it even before the lease exists. */
    fun beginStaging(pick: EditorSourceStaging) {
        synchronized(lock) { staging[pick] = null }
    }

    fun prepare() {
        payloads.prepare()
        synchronized(lock) { ensureLoadedLocked() }
    }

    /** Reads a bounded provider URI into an encrypted source lease using [openStream] for abort/progress hooks. */
    @Suppress("MissingUseCall") // Default opener returns a stream closed immediately by stageUri's use block.
    fun stageUri(
        contentResolver: ContentResolver,
        uri: Uri,
        pick: EditorSourceStaging? = null,
        openStream: (ContentResolver, Uri) -> InputStream? = { resolver, source -> resolver.openInputStream(source) },
    ): EditorSourceStageResult {
        val bytes =
            try {
                val stream = openStream(contentResolver, uri) ?: return EditorSourceStageResult.Unavailable
                stream.use {
                    MediaPipeline.readBoundedBytes(it, maxSourceBytes)
                } ?: return EditorSourceStageResult.TooLarge
            } catch (_: IOException) {
                return EditorSourceStageResult.Unavailable
            } catch (_: SecurityException) {
                return EditorSourceStageResult.Unavailable
            }
        return stageBytes(bytes, pick)
    }

    /**
     * Stores [bytes] encrypted under a new lease, or adds a reference to a lease with the same digest and size, and
     * returns them with the lease. A live [pick] pins that lease under the same lock until [finishStaging] runs.
     * An abandoned provider read cannot create another lease after its pick closes.
     */
    fun stageBytes(
        bytes: ByteArray,
        pick: EditorSourceStaging? = null,
    ): EditorSourceStageResult {
        if (bytes.isEmpty()) return EditorSourceStageResult.Empty
        if (bytes.size > maxSourceBytes) return EditorSourceStageResult.TooLarge
        val digest = sha256Hex(bytes)
        synchronized(lock) {
            if (pick != null && (pick !in staging || staging[pick] != null)) return EditorSourceStageResult.Unavailable
            if (!ensureLoadedLocked()) return EditorSourceStageResult.Unavailable
            leases.values
                .firstOrNull { it.sha256Hex == digest && it.plaintextBytes == bytes.size && payloads.contains(it.id) }
                ?.let { existing ->
                    val retained = existing.copy(references = existing.references + 1)
                    if (!persistLocked(leases + (existing.id to retained))) {
                        return EditorSourceStageResult.Unavailable
                    }
                    leases[existing.id] = retained
                    return stageResultLocked(retained, bytes, pick)
                }
            val resident = leases.values.sumOf { it.plaintextBytes.toLong() }
            if (resident + bytes.size > maxTotalBytes) return EditorSourceStageResult.BudgetExceeded
            val lease =
                EditorSourceLease(
                    id = newId(),
                    sha256Hex = digest,
                    plaintextBytes = bytes.size,
                    references = 1,
                    createdAtMs = nowMs(),
                )
            if (!storeNewLeaseLocked(lease, bytes)) return EditorSourceStageResult.Unavailable
            return stageResultLocked(lease, bytes, pick)
        }
    }

    /** Returns the stored bytes and pins the lease for an admitted pick until its callback finishes. */
    private fun stageResultLocked(
        lease: EditorSourceLease,
        bytes: ByteArray,
        pick: EditorSourceStaging?,
    ): EditorSourceStageResult.Success {
        if (pick != null) staging[pick] = lease.id
        return EditorSourceStageResult.Success(lease, bytes)
    }

    /** Records the lease before writing encrypted bytes and unwinds a failed write only after checked deletion. */
    private fun storeNewLeaseLocked(
        lease: EditorSourceLease,
        bytes: ByteArray,
    ): Boolean {
        if (!persistLocked(leases + (lease.id to lease))) return false
        val stored = payloads.put(lease.id, bytes)
        if (!stored && payloads.remove(lease.id)) {
            persistLocked(leases)
        } else {
            leases[lease.id] = lease
        }
        return stored
    }

    /** Closes the pick and keeps its original only if a session or another pick still needs it. */
    fun finishStaging(
        pick: EditorSourceStaging,
        sessions: EditorSessionStore,
    ): Boolean =
        synchronized(lock) {
            val leaseId = staging.remove(pick) ?: return true
            ensureLoadedLocked() && reconcileLeaseLocked(leaseId, sessions)
        }

    /** The payload for a known lease, or null. */
    fun bytes(leaseId: String): ByteArray? =
        withLoaded(null) {
            if (leaseId !in leases) null else payloads.get(leaseId)
        }

    /** The lease record for [leaseId], or null. */
    fun lease(leaseId: String): EditorSourceLease? = withLoaded(null) { leases[leaseId] }

    /** Adds a reference to the lease, or returns null when the lease or payload is missing or the write fails. */
    fun retain(leaseId: String): EditorSourceLease? =
        withLoaded(null) {
            val current = leases[leaseId]?.takeIf { payloads.contains(leaseId) } ?: return null
            val retained = current.copy(references = current.references + 1)
            if (!persistLocked(leases + (leaseId to retained))) return null
            leases[leaseId] = retained
            retained
        }

    /** Drops a reference to the lease and deletes it at zero; false when it is missing or a write or delete fails. */
    fun release(leaseId: String): Boolean =
        withLoaded(false) {
            val current = leases[leaseId] ?: return false
            if (current.references > 1) {
                val retained = current.copy(references = current.references - 1)
                if (!persistLocked(leases + (leaseId to retained))) return false
                leases[leaseId] = retained
            } else {
                if (!retireLocked(leases - leaseId, setOf(leaseId))) return false
            }
            true
        }

    /**
     * Reconciles a single [leaseId] against current [sessions] and in-flight pins under [lock] after a session removal
     * or replacement, so an intervening wipe reconciliation cannot cause a double-decrement that deletes a surviving
     * draft's shared original.
     */
    fun releaseForRemovedSession(
        leaseId: String,
        sessions: EditorSessionStore,
    ): Boolean = withLoaded(false) { reconcileLeaseLocked(leaseId, sessions) }

    /** Uses current [sessions] and pins to update or retire the loaded lease under [lock]. */
    private fun reconcileLeaseLocked(
        leaseId: String,
        sessions: EditorSessionStore,
    ): Boolean {
        val current = leases[leaseId] ?: return true
        val liveSessions = sessions.sourceLeaseReferenceCounts() ?: return false
        val live = liveSessions[leaseId] ?: 0
        val pinned = staging.values.count { it == leaseId }
        val desired = if (pinned > 0) (live + pinned).coerceAtMost(current.references) else live
        if (desired == 0) return retireLocked(leases - leaseId, setOf(leaseId))
        if (current.references == desired) return true
        val updated = current.copy(references = desired)
        if (!persistLocked(leases + (leaseId to updated))) return false
        leases[leaseId] = updated
        return true
    }

    fun reconcile(liveLeaseIds: Set<String>): Int? = reconcile(liveLeaseIds.associateWith { 1 })

    /**
     * Reconciles leases against live [sessions] and in-flight pins atomically under [lock], closing the window between
     * session snapshot capture and in-flight pin handoff.
     */
    fun reconcile(sessions: EditorSessionStore): Int? =
        withLoaded(null) {
            val liveLeaseReferences = sessions.sourceLeaseReferenceCounts() ?: return null
            reconcileLocked(liveLeaseReferences)
        }

    /** A wipe stays owed while its own picks can still commit. Other accounts' picks remain pinned. */
    fun reconcileAfterAccountWipe(
        accountRef: String,
        sessions: EditorSessionStore,
    ): Boolean =
        synchronized(lock) {
            reconcile(sessions) != null && staging.keys.none { it.accountRef == accountRef }
        }

    /** Reconciles both ownership and deduplicated reference counts, preserving leases pinned by in-flight picks. */
    fun reconcile(liveReferences: Map<String, Int>): Int? = withLoaded(null) { reconcileLocked(liveReferences) }

    /** Reconciles loaded leases against [liveLeaseReferences] and picks while holding [lock]. */
    private fun reconcileLocked(liveLeaseReferences: Map<String, Int>): Int? {
        val validReferences = linkedMapOf<String, Int>()
        liveLeaseReferences.forEach { (id, count) -> if (count > 0) validReferences[id] = count }
        staging.values.filterNotNull().forEach { id ->
            val combined = (validReferences[id] ?: 0) + 1
            validReferences[id] = leases[id]?.references?.let { combined.coerceAtMost(it) } ?: combined
        }
        val stale = leases.keys - validReferences.keys
        val updated =
            leases
                .filterKeys { it in validReferences }
                .mapValues { (id, lease) -> lease.copy(references = requireNotNull(validReferences[id])) }
        if ((stale.isNotEmpty() || updated != leases) && !retireLocked(updated, stale)) return null
        val swept = if (validReferences.isEmpty()) clearIfUnused() else payloads.retainOnly(validReferences.keys)
        return stale.size.takeIf { swept }
    }

    /**
     * Makes [kept] the leases and deletes the payloads of [retired], whose records stay on disk until those payloads
     * are gone, so a crash in between leaves leases the next reconcile finds. Returns false when the store cannot
     * write, which deletes nothing, or when a payload could not be deleted, which keeps its lease for that reconcile.
     */
    private fun retireLocked(
        kept: Map<String, EditorSourceLease>,
        retired: Set<String>,
    ): Boolean {
        val owed = leases.filterKeys { it in retired }
        if (!persistLocked(owed + kept)) return false
        val undeleted = owed.filterKeys { !payloads.remove(it) }
        leases = LinkedHashMap(kept + undeleted)
        // A failed write here only keeps records without a payload, which the next lease change or reconcile drops.
        if (undeleted.size < owed.size) persistLocked(leases)
        return undeleted.isEmpty()
    }

    /** Runs [block] under the lock once records are loaded, or returns [fallback] when they cannot be read. */
    private inline fun <T> withLoaded(
        fallback: T,
        block: () -> T,
    ): T = synchronized(lock) { if (ensureLoadedLocked()) block() else fallback }

    /**
     * Once no lease is left, as after the last account with photo drafts is wiped, deletes every payload and retires
     * the payload keys. Returns false when the records cannot be read or a payload could not be deleted.
     */
    fun clearIfUnused(): Boolean =
        withLoaded(false) {
            leases.isNotEmpty() || runCatching { payloads.clear() }.isSuccess
        }

    fun clear() {
        synchronized(lock) {
            leases.clear()
            staging.clear()
            loaded = true
            records.clear()
            payloads.clear()
        }
    }

    private fun ensureLoadedLocked(): Boolean {
        if (loaded) return true
        val persisted = records.readAll() ?: return false
        leases =
            persisted
                .mapNotNull { (id, encoded) -> decodeLease(id, encoded)?.let { id to it } }
                .toMap(LinkedHashMap())
        loaded = true
        return true
    }

    private fun persistLocked(updated: Map<String, EditorSourceLease>): Boolean =
        records.replaceAll(
            updated.mapValues { (_, lease) -> encodeLease(lease) },
        )

    private fun encodeLease(lease: EditorSourceLease): String =
        JSONObject()
            .put("sha256", lease.sha256Hex)
            .put("bytes", lease.plaintextBytes)
            .put("references", lease.references)
            .put("created_at_ms", lease.createdAtMs)
            .toString()

    private fun decodeLease(
        id: String,
        encoded: String,
    ): EditorSourceLease? =
        runCatching {
            val json = JSONObject(encoded)
            EditorSourceLease(
                id = id,
                sha256Hex = json.getString("sha256"),
                plaintextBytes = json.getInt("bytes"),
                references = json.getInt("references"),
                createdAtMs = json.getLong("created_at_ms"),
            ).takeIf {
                it.sha256Hex.length == SHA256_HEX_LENGTH &&
                    it.plaintextBytes in 1..maxSourceBytes &&
                    it.references > 0
            }
        }.getOrNull()

    companion object {
        const val MAX_SOURCE_BYTES: Int = 32 * 1024 * 1024
        const val MAX_TOTAL_SOURCE_BYTES: Long = 256L * 1024L * 1024L
        private const val SOURCE_CACHE_ENVELOPE_ALLOWANCE_BYTES = 32L * 1024L * 1024L
        private const val SHA256_HEX_LENGTH = 64
        private const val SOURCE_RECORD_KEY_ALIAS = "whitenoise.photo_editor_source_records.aes_gcm.v1"
        private const val SOURCE_RECORD_FILE = "whitenoise.photo_editor_source_records"

        /** The app's store: payloads under a Keystore-wrapped software key (#5965), lease records in the Keystore. */
        fun create(context: Context): EditorSourceStore {
            val app = context.applicationContext
            val payloads =
                createEditorSourcePayloads(
                    context = app,
                    maxBytes = MAX_TOTAL_SOURCE_BYTES + SOURCE_CACHE_ENVELOPE_ALLOWANCE_BYTES,
                    maxEntryBytes = MAX_SOURCE_BYTES.toLong(),
                )
            val records =
                KeystoreEditorStringStore(
                    context = app,
                    fileName = SOURCE_RECORD_FILE,
                    keyAlias = SOURCE_RECORD_KEY_ALIAS,
                )
            return EditorSourceStore(payloads = payloads, records = records)
        }
    }
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(bytes)
        .joinToString(separator = "") { "%02x".format(it) }
