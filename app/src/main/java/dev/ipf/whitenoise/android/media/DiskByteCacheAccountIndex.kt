package dev.ipf.whitenoise.android.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * Authenticated, durable mapping from opaque `.enc` slot names to owning account labels.
 *
 * Stored encrypted with the cache's own AES-256-GCM key so no account names or groupings leak on disk.
 * Missing or unreadable records fail closed by returning null, causing account-scoped resets to evict
 * unowned or legacy envelopes while preserving envelopes durably attributed to other accounts.
 */
internal class DiskByteCacheAccountIndex(
    private val directory: File,
    private val keyProvider: DiskByteCacheKeyProvider,
) {
    private val indexFile = File(directory, ACCOUNT_OWNER_INDEX_FILE)
    private val lock = Any()
    private val random = SecureRandom()
    private val owners = HashMap<String, String>()
    private val pendingRemovals = HashSet<String>()
    private var loaded = false

    /** Records [hashed] as belonging to [account] after the final `.enc` rename succeeds. */
    fun record(
        hashed: String,
        account: String,
    ) = synchronized(lock) {
        val canPersist = ensureLoadedLocked()
        pendingRemovals.remove(hashed)
        if (owners.put(hashed, account) != account && canPersist) persistLocked()
    }

    /** Returns the durably attributed account for [hashed], or null when legacy/unmapped (fail-closed). */
    fun accountFor(hashed: String): String? =
        synchronized(lock) {
            ensureLoadedLocked()
            owners[hashed]
        }

    /** Drops [hashed] after its backing files have been deleted. */
    fun remove(hashed: String) = removeAll(listOf(hashed))

    /** Drops every slot in [hashedNames] in a single encrypted rewrite. */
    fun removeAll(hashedNames: Collection<String>) {
        if (hashedNames.isEmpty()) return
        synchronized(lock) {
            val canPersist = ensureLoadedLocked()
            var changed = false
            hashedNames.forEach { hashed ->
                if (owners.remove(hashed) != null) changed = true
                if (!canPersist) pendingRemovals += hashed
            }
            if (canPersist && changed) persistLocked()
        }
    }

    /** Prunes owner entries whose slots are no longer present in [liveSlots] in a single encrypted rewrite. */
    fun retainAll(liveSlots: Set<String>) =
        synchronized(lock) {
            if (!ensureLoadedLocked()) return@synchronized
            if (owners.keys.retainAll(liveSlots)) persistLocked()
        }

    /** Returns the currently loaded entry count for bounded-growth verification. */
    internal fun entryCount(): Int =
        synchronized(lock) {
            ensureLoadedLocked()
            owners.size
        }

    /** Clears all in-memory and on-disk ownership records during a global cache clear. */
    fun clear() =
        synchronized(lock) {
            owners.clear()
            pendingRemovals.clear()
            loaded = true
            runCatching { Files.deleteIfExists(indexFile.toPath()) }
            runCatching { Files.deleteIfExists(File(directory, ACCOUNT_OWNER_INDEX_TMP).toPath()) }
        }

    /**
     * Loads the encrypted index once. Permanent corruption resets fail-closed; transient Keystore or I/O faults keep
     * [loaded] false so the existing on-disk index is never overwritten and is retried after recovery.
     */
    @Suppress("ReturnCount")
    private fun ensureLoadedLocked(): Boolean {
        if (loaded) return true
        if (!indexFile.isFile) {
            pendingRemovals.clear()
            loaded = true
            return true
        }
        return try {
            val merged = HashMap(readEncryptedLocked())
            merged.keys.removeAll(pendingRemovals)
            merged.putAll(owners)
            owners.clear()
            owners.putAll(merged)
            pendingRemovals.clear()
            loaded = true
            true
        } catch (_: AEADBadTagException) {
            discardCorruptIndexLocked()
            true
        } catch (_: EOFException) {
            discardCorruptIndexLocked()
            true
        } catch (_: IllegalStateException) {
            discardCorruptIndexLocked()
            true
        } catch (_: ProviderException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    /** Drops a permanently corrupted or key-mismatched owner index so future writes start clean. */
    private fun discardCorruptIndexLocked() {
        runCatching { Files.deleteIfExists(indexFile.toPath()) }
        pendingRemovals.clear()
        loaded = true
    }

    /** Encrypts and atomically replaces [indexFile] so crashes never leave a half-written owner map. */
    private fun persistLocked() {
        runCatching {
            if (owners.isEmpty()) {
                Files.deleteIfExists(indexFile.toPath())
                return
            }
            directory.mkdirs()
            val plaintext = encodeDiskCacheOwnerEntries(owners)
            val iv = ByteArray(GCM_IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreate(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(INDEX_AAD)
            val ciphertext = cipher.doFinal(plaintext)
            val temporary = File(directory, ACCOUNT_OWNER_INDEX_TMP)
            try {
                FileOutputStream(temporary).use { output ->
                    output.write(iv)
                    output.write(ciphertext)
                    output.flush()
                }
                Files.move(
                    temporary.toPath(),
                    indexFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                Files.deleteIfExists(temporary.toPath())
            }
        }
    }

    /** Authenticates and parses [indexFile]. */
    private fun readEncryptedLocked(): Map<String, String> {
        val raw = indexFile.readBytes()
        if (raw.size <= GCM_IV_BYTES) return emptyMap()
        val iv = raw.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = raw.copyOfRange(GCM_IV_BYTES, raw.size)
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreate(), GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(INDEX_AAD)
        val plaintext = cipher.doFinal(ciphertext)
        return decodeDiskCacheOwnerEntries(plaintext)
    }

    private companion object {
        const val ACCOUNT_OWNER_INDEX_FILE = "account-owners.idx"
        const val ACCOUNT_OWNER_INDEX_TMP = "account-owners.idx.tmp"
        const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        val INDEX_AAD = "whitenoise-disk-cache-account-owners-v1".toByteArray(Charsets.UTF_8)
    }
}

private const val MAX_OWNER_ENTRIES = 65_536

/** Encodes the map into a compact length-prefixed binary stream. */
private fun encodeDiskCacheOwnerEntries(entries: Map<String, String>): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { out ->
        out.writeInt(entries.size)
        entries.forEach { (hashed, account) ->
            out.writeUTF(hashed)
            out.writeUTF(account)
        }
    }
    return buffer.toByteArray()
}

/** Decodes and bounds a length-prefixed owner table from authenticated plaintext. */
private fun decodeDiskCacheOwnerEntries(plaintext: ByteArray): Map<String, String> =
    ByteArrayInputStream(plaintext).use { bytes ->
        DataInputStream(bytes).use { input ->
            val count = input.readInt()
            check(count in 0..MAX_OWNER_ENTRIES) { "invalid disk cache owner index size" }
            val decoded = HashMap<String, String>(count)
            repeat(count) {
                val hashed = input.readUTF()
                val account = input.readUTF()
                decoded[hashed] = account
            }
            check(input.read() == -1) { "trailing disk cache owner index data" }
            decoded
        }
    }

/** Holds immutable cache-level parameters for fenced `.tmp` creation, ownership tracking, and checked sweeping. */
internal class DiskByteCacheTempPolicy(
    val cacheDir: File,
    val suffix: String,
    val tmpSuffix: String,
    val bodyFenceAccount: ((String) -> String)?,
    val accountOwners: DiskByteCacheAccountIndex? = null,
) {
    /** True when [hashed] is either unmapped (fail-closed) or attributed to [account], or when [account] is null. */
    fun matchesRemovalAccount(
        hashed: String,
        account: String?,
    ): Boolean = account == null || accountOwners?.accountFor(hashed).let { it == null || it == account }

    /** Batch-prunes deleted slots from [accountOwners] under [publicationLock] while they remain absent from [live]. */
    fun pruneRemovedOwners(
        publicationLock: Any,
        candidates: Collection<String>,
        live: () -> Set<String>,
    ) {
        val owners = accountOwners ?: return
        if (candidates.isEmpty()) return
        synchronized(publicationLock) {
            val active = live()
            val removable = candidates.filter { it !in active }
            if (removable.isNotEmpty()) owners.removeAll(removable)
        }
    }

    /** Retains only live hydrated slots in [accountOwners] under [publicationLock]. */
    fun retainLiveOwners(
        publicationLock: Any,
        live: () -> Set<String>,
    ) {
        val owners = accountOwners ?: return
        synchronized(publicationLock) { owners.retainAll(live()) }
    }

    companion object {
        /** Builds a policy with a durable account-owner index when account fencing is enabled. */
        fun create(
            cacheDir: File,
            suffix: String,
            tmpSuffix: String,
            bodyFenceAccount: ((String) -> String)?,
            keyProvider: DiskByteCacheKeyProvider,
        ): DiskByteCacheTempPolicy =
            DiskByteCacheTempPolicy(
                cacheDir = cacheDir,
                suffix = suffix,
                tmpSuffix = tmpSuffix,
                bodyFenceAccount = bodyFenceAccount,
                accountOwners = bodyFenceAccount?.let { DiskByteCacheAccountIndex(cacheDir, keyProvider) },
            )
    }
}
