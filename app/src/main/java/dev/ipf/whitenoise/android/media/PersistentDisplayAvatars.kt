package dev.ipf.whitenoise.android.media

import android.util.AtomicFile
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import javax.crypto.SecretKey
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Identifies one rendered derivative of the current account and selected source. [stillOnly] marks a person's
 * picture: only its stored bytes can animate it, so its copy is written and read only when its pixels are known to be
 * still. It is not part of the entry's identity on disk.
 */
internal data class DisplayAvatarKey(
    val accountRef: String,
    val groupIdHex: String,
    val target: String,
    val reference: String,
    val revision: ULong,
    val stillOnly: Boolean = false,
) {
    /** Whether this key may store or show [pixels]: a person's copy only when its pixels are known still. */
    fun admits(pixels: DisplayAvatarPixels): Boolean = !stillOnly || pixels.animated == false

    /**
     * [pixels] read from disk, or null, recycling them, when this key may not show them.
     * Another surface may have written an animated copy of the same picture under the plain key.
     */
    fun admit(pixels: DisplayAvatarPixels): DisplayAvatarPixels? =
        pixels.takeIf(::admits) ?: run {
            pixels.bitmap.recycle()
            null
        }

    /** Stable key bytes: hashed account, group, target and reference plus revision and edge size. */
    fun canonical(): ByteArray =
        encodeFields {
            writeInt(DISPLAY_AVATAR_KEY_VERSION)
            write(sha256(accountRef.encodeToByteArray()))
            write(sha256(groupIdHex.lowercase().encodeToByteArray()))
            write(sha256(target.encodeToByteArray()))
            write(sha256(reference.encodeToByteArray()))
            writeLong(revision.toLong())
            writeInt(DISPLAY_AVATAR_MAX_EDGE)
        }
}

/** Generation snapshot captured before async work so late results for a retired account can be dropped. */
internal data class DisplayAvatarGeneration(
    val accountRef: String,
    val all: Long,
    val account: Long,
)

/** A disposable, account-scoped store for authenticated display pixels. All methods that touch disk run off main. */
@Suppress("TooManyFunctions") // Serialization and invalidation share the same file publication lock.
internal class PersistentDisplayAvatars(
    private val root: File,
    private val keyProvider: EnvelopeCacheKeyProvider,
) {
    private val rwLock = ReentrantReadWriteLock()
    private val generations = GenerationTokenTracker<String>()
    private val budget = DirectoryLruBudgetPruner(root, MAX_BYTES)
    private val retiredSelections = mutableMapOf<String, MutableSet<DisplayAvatarKey>>()
    private val retirementEpochs = mutableMapOf<String, Long>()

    @Volatile
    private var cachedKey: SecretKey? = null

    /** Returns the cached key or initializes/recovers it under [rwLock] write lock to keep lock ordering strict. */
    private fun keyForRead(): SecretKey = cachedKey ?: rwLock.write { keyLocked() }

    /** Returns or creates the active encryption key while the caller already holds [rwLock] write lock. */
    private fun keyLocked(): SecretKey = cachedKey ?: keyProvider.getOrCreate().also { cachedKey = it }

    /** Capture before starting an asynchronous decode or disk read. */
    fun generation(accountRef: String): DisplayAvatarGeneration {
        val (all, account) = generations.capture(accountRef)
        return DisplayAvatarGeneration(accountRef, all, account)
    }

    /** Runs [publish] under the generation lock only if [generation] is still current. */
    fun publishIfCurrent(
        generation: DisplayAvatarGeneration,
        publish: () -> Unit,
    ) = generations.publishIfCurrent(generation.accountRef, generation.all, generation.account, publish)

    /** True when [generation] belongs to [accountRef] and neither it nor the global generation was retired. */
    private fun isCurrent(
        accountRef: String,
        generation: DisplayAvatarGeneration,
    ): Boolean =
        generation.accountRef == accountRef &&
            generations.isCurrent(accountRef, generation.all, generation.account)

    /** Invalidation is visible before the blocking deletion begins. */
    fun retirePending(accountRef: String) = generations.retireScope(accountRef)

    /** Records disk evictions before allowing work under the next account generation. */
    fun retireSelections(
        accountRef: String,
        keys: List<DisplayAvatarKey>,
    ) = generations.withLock {
        generations.retireScope(accountRef)
        retirementEpochs[accountRef] = (retirementEpochs[accountRef] ?: 0L) + 1L
        retiredSelections.getOrPut(accountRef) { mutableSetOf() }.addAll(keys)
    }

    /** Off-main presence hint for writeback. Rendering always requires an authenticated read. */
    fun hasEntry(key: DisplayAvatarKey): Boolean {
        if (hasPendingRetirement(key.accountRef)) {
            evictRetiredSelections(key.accountRef)
        }
        return rwLock.read {
            entry(key, key.canonical()).baseFile.isFile
        }
    }

    /** Returns whether [account] still has retired selections awaiting on-disk eviction. */
    private fun hasPendingRetirement(account: String): Boolean = generations.withLock { account in retiredSelections }

    /** Reads and decodes one entry, returning null on a miss, a disallowed key, or a retired [generation]. */
    fun read(
        key: DisplayAvatarKey,
        generation: DisplayAvatarGeneration,
    ): DisplayAvatarPixels? {
        val canonical = key.canonical()
        val file = entry(key, canonical)
        val spec = VersionedEnvelopeSpec(ENTRY_MAGIC, ENVELOPE_VERSION, canonical, DisplayAvatarCodec.MAX_ENCODED_BYTES)
        val stored =
            rwLock.read {
                if (isCurrent(key.accountRef, generation)) readVersionedAtomicEnvelopeBytes(file, spec) else null
            }
        val encoded =
            stored?.let { decryptVersionedAtomicEnvelopeBytes(it, file, spec, ::keyForRead) }
                ?: return null
        val pixels = DisplayAvatarCodec.decode(encoded)?.let(key::admit)
        return if (isCurrent(key.accountRef, generation)) {
            pixels
        } else {
            pixels?.bitmap?.recycle()
            null
        }
    }

    /** Encodes and seals [pixels] under [key] if the key admits them and [generation] is still current. */
    fun write(
        key: DisplayAvatarKey,
        pixels: DisplayAvatarPixels,
        generation: DisplayAvatarGeneration,
    ) {
        if (!key.admits(pixels)) return
        val encoded = DisplayAvatarCodec.encode(pixels) ?: return
        val canonical = key.canonical()
        rwLock.write {
            evictRetiredSelectionsLocked(key.accountRef)
            if (isCurrent(key.accountRef, generation)) {
                seal(entry(key, canonical), ENTRY_MAGIC, canonical, encoded)
            }
        }
    }

    /** Reads one pack, selecting only exact keys from the current model. */
    fun readStartupPack(
        accountRef: String,
        keys: Collection<DisplayAvatarKey>,
        generation: DisplayAvatarGeneration,
    ): Map<DisplayAvatarKey, DisplayAvatarPixels> {
        val file = pack(accountRef)
        val spec = VersionedEnvelopeSpec(PACK_MAGIC, ENVELOPE_VERSION, packAssociatedData(accountRef), MAX_PACK_BYTES)
        val stored =
            rwLock.read {
                if (isCurrent(accountRef, generation) && keys.isNotEmpty()) {
                    readVersionedAtomicEnvelopeBytes(file, spec)
                } else {
                    null
                }
            }
        val encoded =
            stored?.let { decryptVersionedAtomicEnvelopeBytes(it, file, spec, ::keyForRead) }
                ?: return emptyMap()
        val selected = keys.filter { it.accountRef == accountRef }.associateBy { sha256(it.canonical()).toHex() }
        val matches = unpack(encoded, selected)
        return if (isCurrent(accountRef, generation)) {
            matches
        } else {
            matches.values.forEach { it.bitmap.recycle() }
            emptyMap()
        }
    }

    /** Rebuilds a pack from already published entries while their common owner remains current. */
    fun writeStartupPack(
        accountRef: String,
        keys: List<DisplayAvatarKey>,
        generation: DisplayAvatarGeneration,
    ) {
        if (hasPendingRetirement(accountRef)) {
            evictRetiredSelections(accountRef)
        }
        val retirementEpoch = generations.withLock { retirementEpochs[accountRef] ?: 0L }
        // Read raw envelopes under rwLock.read, then decrypt outside the lock so key recovery can acquire rwLock.write.
        val rawEntries =
            rwLock.read {
                if (!isCurrent(accountRef, generation)) return
                keys
                    .asSequence()
                    .filter { it.accountRef == accountRef }
                    .distinct()
                    .take(PACK_COUNT)
                    .mapNotNull { key ->
                        val canonical = key.canonical()
                        val file = entry(key, canonical)
                        val spec =
                            VersionedEnvelopeSpec(
                                ENTRY_MAGIC,
                                ENVELOPE_VERSION,
                                canonical,
                                DisplayAvatarCodec.MAX_ENCODED_BYTES,
                            )
                        readVersionedAtomicEnvelopeBytes(file, spec)?.let { Triple(file, spec, it) }
                    }.toList()
            }
        val entries =
            rawEntries.mapNotNull { (file, spec, stored) ->
                decryptVersionedAtomicEnvelopeBytes(stored, file, spec, ::keyForRead)
                    ?.let { spec.aad to it }
            }
        val payload =
            encodeFields {
                writeShort(entries.size)
                entries.forEach { (canonical, pixels) ->
                    writeShort(canonical.size)
                    write(canonical)
                    writeInt(pixels.size)
                    write(pixels)
                }
            }
        rwLock.write {
            val evicted = evictRetiredSelectionsLocked(accountRef)
            val epochUnchanged = generations.withLock { (retirementEpochs[accountRef] ?: 0L) == retirementEpoch }
            if (!evicted && epochUnchanged && isCurrent(accountRef, generation)) {
                seal(pack(accountRef), PACK_MAGIC, packAssociatedData(accountRef), payload)
            }
        }
    }

    /** Decodes the pack's entries that match [selected]; any malformed or trailing data yields an empty map. */
    private fun unpack(
        encoded: ByteArray,
        selected: Map<String, DisplayAvatarKey>,
    ): Map<DisplayAvatarKey, DisplayAvatarPixels> =
        try {
            DataInputStream(encoded.inputStream()).use { input ->
                val count = input.readUnsignedShort()
                if (count > PACK_COUNT) throw IOException("Display avatar pack exceeds its entry limit")
                buildMap {
                    repeat(count) {
                        val keyBytes = input.readUnsignedShort()
                        if (keyBytes != CANONICAL_BYTES) throw IOException("Invalid display avatar pack key size")
                        val canonical = ByteArray(keyBytes).also(input::readFully)
                        val size = input.readInt()
                        if (size !in 1..DisplayAvatarCodec.MAX_ENCODED_BYTES) {
                            throw IOException("Invalid display avatar size")
                        }
                        val bytes = ByteArray(size).also(input::readFully)
                        selected[sha256(canonical).toHex()]?.let { key ->
                            DisplayAvatarCodec.decode(bytes)?.let(key::admit)?.let { put(key, it) }
                        }
                    }
                    if (input.read() != -1) throw IOException("Invalid trailing bytes in display avatar pack")
                }
            }
        } catch (_: IOException) {
            emptyMap()
        }

    /** Retires pending work and deletes every entry of [accountRef]; returns whether deletion succeeded. */
    fun clearAccount(accountRef: String): Boolean =
        rwLock.write {
            retirePending(accountRef)
            budget.deleteDirectory(accountDir(accountRef))
        }

    /** Removes obsolete files before a newer producer can replace them. */
    fun evictRetiredSelections(accountRef: String) {
        rwLock.write {
            evictRetiredSelectionsLocked(accountRef)
        }
    }

    /** Deletes retired per-selection files and startup pack for [accountRef], returning whether any were evicted. */
    private fun evictRetiredSelectionsLocked(accountRef: String): Boolean {
        val keys = generations.withLock { retiredSelections.remove(accountRef) } ?: return false
        pack(accountRef).delete()
        keys.forEach { entry(it, it.canonical()).delete() }
        budget.invalidateEstimate()
        return true
    }

    /** Retires pending work and deletes one group's entries plus the account pack; returns whether both are gone. */
    fun evictGroup(
        accountRef: String,
        groupIdHex: String,
    ): Boolean =
        rwLock.write {
            retirePending(accountRef)
            val startupPack = pack(accountRef)
            startupPack.delete()
            budget.deleteDirectory(groupDir(accountRef, groupIdHex)) && !startupPack.baseFile.exists()
        }

    /** Retires all pending work and resets the encryption key so every stored entry becomes unreadable. */
    fun clearAll() {
        rwLock.write {
            cachedKey = null
            generations.retireAll()
            keyProvider.clear()
            budget.invalidateEstimate()
        }
    }

    /** Repairs interrupted cleanup. [runIfCurrent] guards generation changes, and I/O uses the cache lock. */
    fun retainAccounts(
        accountRefs: Set<String>,
        runIfCurrent: (() -> Unit) -> Boolean,
    ) {
        val kept = accountRefs.mapTo(mutableSetOf()) { accountDir(it).name }
        rwLock.write {
            if (kept.isEmpty()) {
                if (runIfCurrent(generations::retireAll)) {
                    cachedKey = null
                    keyProvider.clear()
                }
                return
            }
            val orphaned = root.listFiles()?.filter { it.isDirectory && it.name !in kept }.orEmpty()
            // Capture registers accounts even if a write has not yet created their directory.
            val accepted = runIfCurrent { generations.retireUnretained(accountRefs) }
            if (accepted) {
                orphaned.forEach { if (runIfCurrent {}) check(it.deleteRecursively()) }
                budget.invalidateEstimate()
            }
        }
    }

    /** Exact on-disk size of the cache; recomputes the tracked estimate. */
    fun residentBytes(): Long = rwLock.write { budget.residentBytes() }

    /** Serializes derivative deletion during key recovery under the write lock and invalidates pending work. */
    internal fun clearDerivativesForKeyRecovery(): Boolean =
        rwLock.write {
            cachedKey = null
            generations.retireAll()
            val deleted = root.deleteRecursively()
            budget.invalidateEstimate()
            deleted
        }

    /** Fast-path write-side pruning: skips recursive filesystem walks while tracked bytes stay within budget. */
    fun pruneIfOverBudget() = rwLock.write { budget.pruneIfOverBudget() }

    /** Authoritative budget sweep. Point reads never scan the cache directory. */
    fun prune() {
        rwLock.write { budget.prune() }
    }

    /** Per-account directory named by a hash of [accountRef]. */
    private fun accountDir(accountRef: String): File {
        val hash = sha256(accountRef.encodeToByteArray()).toHex()
        return File(root, "acct-$hash")
    }

    /** Per-group directory under the account, named by a hash of the lowercase group id. */
    private fun groupDir(
        accountRef: String,
        groupIdHex: String,
    ): File = File(accountDir(accountRef), sha256(groupIdHex.lowercase().encodeToByteArray()).toHex())

    /** Atomic file for one entry, named by the hash of its canonical key. */
    private fun entry(
        key: DisplayAvatarKey,
        canonical: ByteArray,
    ): AtomicFile = AtomicFile(File(groupDir(key.accountRef, key.groupIdHex), "${sha256(canonical).toHex()}.dav1"))

    /** Atomic startup-pack file for [accountRef]. */
    private fun pack(accountRef: String): AtomicFile = AtomicFile(File(accountDir(accountRef), "startup_pack_v1.enc"))

    /** AAD binding a startup pack to its account. */
    private fun packAssociatedData(accountRef: String): ByteArray =
        encodeFields {
            writeUTF("startup-pack-v1")
            write(sha256(accountRef.encodeToByteArray()))
        }

    /** Encrypts [payload] into [file] and updates the budget estimate; faults skip the write as a cache miss. */
    private fun seal(
        file: AtomicFile,
        magic: Int,
        aad: ByteArray,
        payload: ByteArray,
    ) {
        val previousSize = budget.previousFileSize(file.baseFile)
        val written =
            sealVersionedAtomicEnvelope(
                file = file,
                spec = VersionedEnvelopeSpec(magic, ENVELOPE_VERSION, aad),
                payload = payload,
                keyProvider = ::keyLocked,
            )
        if (written != null) budget.recordWrite(previousSize, written)
    }

    private companion object {
        const val ENTRY_MAGIC = 0x574E4131
        const val PACK_MAGIC = 0x574E5031
        const val ENVELOPE_VERSION: Byte = 1
        const val PACK_COUNT = 24
        const val MAX_PACK_BYTES = 2 + PACK_COUNT * (6 + CANONICAL_BYTES + DisplayAvatarCodec.MAX_ENCODED_BYTES)
        const val MAX_BYTES = 48L * 1024 * 1024
    }
}

private const val DISPLAY_AVATAR_KEY_VERSION = 1
private const val CANONICAL_BYTES = 4 * 32 + 16

/** Serializes the fields written by [write] into a byte array. */
private fun encodeFields(write: DataOutputStream.() -> Unit): ByteArray =
    ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use(write) }.toByteArray()
