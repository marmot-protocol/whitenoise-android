package dev.ipf.whitenoise.android.media.editor

import android.content.Context
import android.util.AtomicFile
import dev.ipf.whitenoise.android.media.AndroidKeystoreDiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.EnvelopeCacheKeyProvider
import java.io.File
import java.io.IOException

/**
 * Editor sources sealed with a software key that one Android Keystore key wraps, the scheme #4321 gave the original
 * media and thumbnail caches (#5965). The Keystore unwraps the key once per process, so storing and reading a photo
 * costs no Keystore operation after that, however large it is.
 *
 * Unlike those caches, this store holds the originals of unsent drafts, so entries written before the upgrade under
 * the per-entry Keystore key stay in their own [legacy] directory and are still read, until their draft releases them.
 * New sources go only to [current]. A lost or unreadable wrapped key only strands [current]'s entries: they fail
 * authentication and are dropped, and the draft keeps its prepared photo, which can still be sent but not re-edited.
 */
internal class EnvelopeEditorPayloadStore(
    private val current: DiskByteCache,
    private val legacy: DiskByteCache,
    private val retireKeys: () -> Unit,
) : EditorEncryptedPayloadStore {
    /** Loads both indexes. The legacy index needs its Keystore key only while it still holds entries. */
    override fun prepare() {
        current.prepare()
        legacy.prepare()
    }

    /** Whether either store holds [key], after loading its index, without decrypting anything. */
    override fun contains(key: String): Boolean {
        if (current.containsAfterHydration(key)) return true
        return legacy.containsAfterHydration(key)
    }

    /** Reads [key] from the current store, falling back to a source written before the upgrade. */
    override fun get(key: String): ByteArray? = current.get(key) ?: legacy.get(key)

    /** Writes [bytes] to the current store only, and reports whether it now holds them. */
    override fun put(
        key: String,
        bytes: ByteArray,
    ): Boolean {
        current.put(key, bytes)
        return current.containsAfterHydration(key)
    }

    /** Removes [key] from whichever store holds it, or returns false while a file of it is left. */
    override fun remove(key: String): Boolean {
        val removed = current.checkedRemove(key)
        return legacy.checkedRemove(key) && removed
    }

    /** Sweeps obsolete payloads from both the original and legacy cache layouts. */
    override fun retainOnly(keys: Set<String>): Boolean {
        val retainedCurrent = current.checkedRetainKeys(keys)
        return legacy.checkedRetainKeys(keys) && retainedCurrent
    }

    /**
     * Deletes every entry in both stores, then retires the wrapped software key and its Keystore key, so nothing
     * written before can be decrypted again, and tries to delete the old per-entry key. Throws when an entry or the
     * wrapped key could not be deleted.
     */
    override fun clear() {
        if (!current.checkedClear() || !legacy.checkedClear()) throw IOException("Could not clear photo editor sources")
        retireKeys()
    }
}

/**
 * Builds the editor payload store: new sources in [currentDir], sealed by [envelope]'s software key, and sources from
 * before the upgrade in [legacyDir], still read with [legacyKey]. Clearing it retires [envelope], then tries
 * [retireLegacyKey].
 */
internal fun envelopeEditorPayloads(
    currentDir: File,
    legacyDir: File,
    envelope: EnvelopeCacheKeyProvider,
    legacyKey: DiskByteCacheKeyProvider,
    retireLegacyKey: () -> Unit,
    maxBytes: Long,
    maxEntryBytes: Long,
): EnvelopeEditorPayloadStore =
    EnvelopeEditorPayloadStore(
        current = DiskByteCache(currentDir, maxBytes, { envelope.getOrCreate() }, maxEntryBytes),
        legacy = DiskByteCache(legacyDir, maxBytes, legacyKey, maxEntryBytes),
        retireKeys = {
            envelope.clear()
            // Best effort: with its entries deleted the old key protects nothing, and a Keystore fault here must not
            // hold up a wipe whose payloads are already gone.
            runCatching(retireLegacyKey)
        },
    )

/**
 * The software key for editor sources, wrapped by [wrappingKey] in [wrapped]. These are originals of unsent drafts,
 * not a cache, so only an authentication failure counts as a lost key. Any other Keystore error is rethrown, and the
 * cache keeps its entries as transiently unreadable until the key works again (#5965).
 *
 * Stranded entries fail authentication when the index loads and are deleted there, so key recovery has no
 * derivatives of its own to clear, and clearing them here would re-enter the cache that asked for the key.
 */
internal fun editorSourceKeyEnvelope(
    wrapped: AtomicFile,
    wrappingKey: DiskByteCacheKeyProvider,
    resetWrappingKey: () -> Unit,
): EnvelopeCacheKeyProvider =
    EnvelopeCacheKeyProvider(
        wrapped,
        wrappingKey,
        resetWrappingKey,
        { true },
        recoverOnlyFromAuthenticationFailure = true,
    )

/** The production payload store in the app's no-backup directory, with its Keystore-wrapped software key. */
internal fun createEditorSourcePayloads(
    context: Context,
    maxBytes: Long,
    maxEntryBytes: Long,
): EnvelopeEditorPayloadStore {
    val wrappingKey = AndroidKeystoreDiskByteCacheKeyProvider(EDITOR_SOURCE_KEK_ALIAS)
    val wrapped = File(context.noBackupFilesDir, EDITOR_SOURCE_WRAPPED_KEY_FILE)
    val envelope = editorSourceKeyEnvelope(AtomicFile(wrapped), wrappingKey, wrappingKey::delete)
    val legacyKey = AndroidKeystoreDiskByteCacheKeyProvider(LEGACY_EDITOR_SOURCE_KEY_ALIAS)
    return envelopeEditorPayloads(
        currentDir = File(context.noBackupFilesDir, EDITOR_SOURCE_DIRECTORY),
        legacyDir = File(context.noBackupFilesDir, LEGACY_EDITOR_SOURCE_DIRECTORY),
        envelope = envelope,
        legacyKey = legacyKey,
        retireLegacyKey = legacyKey::delete,
        maxBytes = maxBytes,
        maxEntryBytes = maxEntryBytes,
    )
}

internal const val EDITOR_SOURCE_DIRECTORY = "photo-editor-sources-v2"
internal const val LEGACY_EDITOR_SOURCE_DIRECTORY = "photo-editor-sources"
internal const val EDITOR_SOURCE_WRAPPED_KEY_FILE = "photo_editor_sources_dek_v1.bin"
private const val EDITOR_SOURCE_KEK_ALIAS = "whitenoise.photo_editor_sources.kek.aes_gcm.v1"
private const val LEGACY_EDITOR_SOURCE_KEY_ALIAS = "whitenoise.photo_editor_sources.aes_gcm.v1"
