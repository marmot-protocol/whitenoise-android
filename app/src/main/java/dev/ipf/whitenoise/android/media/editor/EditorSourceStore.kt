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

    fun clear()
}

internal data class EditorSourceLease(
    val id: String,
    val sha256Hex: String,
    val plaintextBytes: Int,
    val references: Int,
    val createdAtMs: Long,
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
    private val pinnedInFlight = linkedMapOf<String, Int>()

    fun prepare() {
        payloads.prepare()
        synchronized(lock) { ensureLoadedLocked() }
    }

    /** Reads a bounded provider URI into an encrypted source lease using [openStream] for abort/progress hooks. */
    @Suppress("MissingUseCall") // Default opener returns a stream closed immediately by stageUri's use block.
    fun stageUri(
        contentResolver: ContentResolver,
        uri: Uri,
        pinInFlight: Boolean = false,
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
        return stageBytes(bytes, pinInFlight = pinInFlight)
    }

    /**
     * Stores [bytes] encrypted under a new lease, or adds a reference to a lease with the same digest and size, and
     * returns them with the lease. When [pinInFlight] is true, pins the lease in memory under the same lock until
     * [finishStaging] runs, so a concurrent wipe reconciliation cannot delete an uncommitted pick's source.
     */
    fun stageBytes(
        bytes: ByteArray,
        pinInFlight: Boolean = false,
    ): EditorSourceStageResult {
        if (bytes.isEmpty()) return EditorSourceStageResult.Empty
        if (bytes.size > maxSourceBytes) return EditorSourceStageResult.TooLarge
        val digest = sha256Hex(bytes)
        synchronized(lock) {
            if (!ensureLoadedLocked()) return EditorSourceStageResult.Unavailable
            leases.values
                .firstOrNull { it.sha256Hex == digest && it.plaintextBytes == bytes.size && payloads.contains(it.id) }
                ?.let { existing ->
                    val retained = existing.copy(references = existing.references + 1)
                    if (!persistLocked(leases + (existing.id to retained))) {
                        return EditorSourceStageResult.Unavailable
                    }
                    leases[existing.id] = retained
                    pinIfRequestedLocked(existing.id, pinInFlight)
                    return EditorSourceStageResult.Success(retained, bytes)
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
            // The record goes first: a crash before the payload leaves a lease the next reconcile drops, while a
            // payload without a record could never be found again.
            if (!persistLocked(leases + (lease.id to lease))) return EditorSourceStageResult.Unavailable
            if (!payloads.put(lease.id, bytes)) {
                persistLocked(leases)
                return EditorSourceStageResult.Unavailable
            }
            leases[lease.id] = lease
            pinIfRequestedLocked(lease.id, pinInFlight)
            return EditorSourceStageResult.Success(lease, bytes)
        }
    }

    /** Records an in-flight staging pin under [lock] when [pinInFlight] is true. */
    private fun pinIfRequestedLocked(
        leaseId: String,
        pinInFlight: Boolean,
    ) {
        if (pinInFlight) pinnedInFlight[leaseId] = (pinnedInFlight[leaseId] ?: 0) + 1
    }

    /** Drops one staging pin and keeps its original only if a session or another pick still needs it. */
    fun finishStaging(
        leaseId: String,
        sessions: EditorSessionStore,
    ): Boolean =
        withLoaded(false) {
            val remaining = (pinnedInFlight[leaseId] ?: return true) - 1
            if (remaining > 0) pinnedInFlight[leaseId] = remaining else pinnedInFlight.remove(leaseId)
            reconcileLeaseLocked(leaseId, sessions)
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
        val pinned = pinnedInFlight[leaseId] ?: 0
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

    /** Reconciles both ownership and deduplicated reference counts, preserving leases pinned by in-flight picks. */
    fun reconcile(liveReferences: Map<String, Int>): Int? = withLoaded(null) { reconcileLocked(liveReferences) }

    /** Reconciles loaded leases against [liveLeaseReferences] and [pinnedInFlight] while holding [lock]. */
    private fun reconcileLocked(liveLeaseReferences: Map<String, Int>): Int? {
        val validReferences = linkedMapOf<String, Int>()
        liveLeaseReferences.forEach { (id, count) -> if (count > 0) validReferences[id] = count }
        pinnedInFlight.forEach { (id, count) ->
            if (count > 0) {
                val combined = (validReferences[id] ?: 0) + count
                validReferences[id] = leases[id]?.references?.let { combined.coerceAtMost(it) } ?: combined
            }
        }
        val stale = leases.keys - validReferences.keys
        val updated =
            leases
                .filterKeys { it in validReferences }
                .mapValues { (id, lease) -> lease.copy(references = requireNotNull(validReferences[id])) }
        if (stale.isEmpty() && updated == leases) return 0
        if (!retireLocked(updated, stale)) return null
        return stale.size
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
            leases.isNotEmpty() || pinnedInFlight.isNotEmpty() || runCatching { payloads.clear() }.isSuccess
        }

    fun clear() {
        synchronized(lock) {
            leases.clear()
            pinnedInFlight.clear()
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
