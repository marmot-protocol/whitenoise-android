package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import android.util.Log
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.STORED_AVATAR_KEY_PREFIX
import dev.ipf.whitenoise.android.core.nostr.toHex
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/** A private, immutable image selection; none of these values is a public profile URL or export input. */
internal data class ContactPictureReference(
    val owner: String,
    val contact: String,
    val fileName: String,
) {
    val cacheKey: String get() = cacheKeyPrefix(owner, contact) + fileName

    companion object {
        /** The cache-key prefix every picture [owner] chose for [contact] shares, current or replaced. */
        fun cacheKeyPrefix(
            owner: String,
            contact: String,
        ): String = "${STORED_AVATAR_KEY_PREFIX}private:$owner:$contact:"
    }
}

/** An editor keeps existing bytes, clears the selection, or replaces it with normalized static pixels. */
internal sealed interface ContactPictureChange {
    data object Keep : ContactPictureChange

    data object Clear : ContactPictureChange

    class Replace(
        val bytes: ByteArray,
    ) : ContactPictureChange
}

/**
 * Account-private image files and the existing nickname/notes keys commit as one preference edit.
 * Immutable files land before their record; failed/stale writes never replace the previous selection.
 * A process dying between those operations leaves only an orphan, removed by the next maintenance pass.
 * Only writers' preference reads and commits run under [lock]: bytes are written, read and deleted outside it,
 * and readers use [records], so composition-time readers never wait on a flush or a commit.
 */
internal class ContactPictureStore(
    private val preferences: SharedPreferences,
    private val root: File,
    deleteDirectory: (File) -> Boolean = File::deleteRecursively,
) {
    private val bytes = ContactPictureBytes(preferences, deleteDirectory)

    /** What readers see: the records as last committed, so they never take [lock] a writer holds across a commit. */
    val records = CommittedContactDetails(preferences)

    /** Memory-backed lookup of the committed record: composition never touches the filesystem or [lock]. */
    fun reference(
        account: String?,
        contact: String,
    ): ContactPictureReference? {
        val key = key(account, contact) ?: return null
        return records[key]?.takeIf(FILE_NAME::matches)?.let { file ->
            ContactPictureReference(owner(account!!), digest(contact.trim().lowercase(java.util.Locale.ROOT)), file)
        }
    }

    /** Resolve only the current immutable file for this opaque account/contact, including replaced handles. */
    fun current(reference: ContactPictureReference): ContactPictureReference? =
        records[CONTACT_PICTURE_PREFIX + reference.owner + ":" + reference.contact]
            ?.takeIf(FILE_NAME::matches)
            ?.let { reference.copy(fileName = it) }

    /** Hash comparison keeps active display ownership separate from notification reads for signed-in accounts. */
    fun belongsToAccount(
        reference: ContactPictureReference,
        account: String?,
    ): Boolean = account != null && reference.owner == owner(account)

    /** A cleared selection also overrides already-captured private notification pixels with the public fallback. */
    fun hasChoice(
        account: String,
        contact: String,
    ): Boolean = key(account, contact)?.let(records::contains) == true

    /** Reads only a currently selected, bounded file owned by this exact account/contact record. */
    fun read(reference: ContactPictureReference): ByteArray? {
        val record = CONTACT_PICTURE_PREFIX + reference.owner + ":" + reference.contact
        val selected = FILE_NAME.matches(reference.fileName) && records[record] == reference.fileName
        // Committed files are immutable, so a removal racing this read only yields the public fallback.
        val file = File(File(root, reference.owner), reference.fileName)
        if (!selected || !file.isFile || file.length() !in 1..MAX_BYTES.toLong()) return null
        return file
            .inputStream()
            .use {
                dev.ipf.whitenoise.android.media.MediaPipeline
                    .readBoundedBytes(it, MAX_BYTES)
            }?.takeIf(::validPicture)
    }

    /**
     * Durably saves all three editor fields. Replacement bytes are written and synced outside [lock]; the
     * captured screen/account owner is re-checked and the record committed under it, and the files that
     * record no longer references are removed outside it again.
     */
    fun save(
        account: String,
        contact: String,
        nickname: String,
        notes: String,
        change: ContactPictureChange,
        canWrite: () -> Boolean,
    ): Boolean {
        val pictureKey = key(account, contact)
        if (pictureKey == null || !canWrite()) return false
        val directory = File(root, owner(account))
        var prepared: File? = null
        try {
            if (change is ContactPictureChange.Replace) {
                require(validPicture(change.bytes))
                prepared = bytes.prepare(directory, change.bytes)
            }
            val superseded =
                synchronized(lock) { commit(account, contact, pictureKey, nickname, notes, change, prepared, canWrite) }
            if (superseded != null) {
                prepared = null
                superseded.forEach(File::delete)
                bytes.removeIfEmpty(directory)
            }
            return superseded != null
        } finally {
            prepared?.let(bytes::discard)
        }
    }

    /** Commits removal of every picture record of [account]; callers hold [lock] with the other private fields. */
    fun revokeAccountLocked(account: String): Boolean {
        val prefix = CONTACT_PICTURE_PREFIX + owner(account) + ":"
        val keys = preferences.all.keys.filter { it.startsWith(prefix) }
        val previous = keys.associateWith { preferences.getString(it, null) }
        records.loadLocked()
        val edit = preferences.edit()
        keys.forEach(edit::remove)
        val committed = edit.commit()
        if (committed) records.publishLocked() else restore(previous)
        return committed
    }

    /**
     * Deletes a revoked owner's bytes without the lock. Failed byte removal is retried by orphan maintenance,
     * so an inaccessible file cannot abort the remaining sign-out or wipe after ownership was revoked.
     */
    fun removeAccountBytes(account: String) = bytes.removeOwner(File(root, owner(account)))

    /**
     * Removes files left by replacement or interrupted writes without touching another storage domain. It seeds the
     * readers' copy in a short lock of its own first, so a composition read made during the walk below, which holds
     * [lock] across every directory, never needs the lock.
     */
    fun cleanOrphans() {
        synchronized(lock) { records.loadLocked() }
        val directories = root.listFiles().orEmpty().filter(File::isDirectory)
        val leftovers = synchronized(lock) { directories.flatMap(bytes::unreferencedLocked) }
        leftovers.forEach(File::delete)
        directories.forEach(bytes::removeIfEmpty)
    }

    /**
     * Re-checks admission and commits the three records; callers hold [lock]. Returns the files the
     * committed record no longer references, or null when the owner expired or the durable commit failed.
     */
    @Suppress("LongParameterList") // One transaction covers every field the editor commits together.
    private fun commit(
        account: String,
        contact: String,
        pictureKey: String,
        nickname: String,
        notes: String,
        change: ContactPictureChange,
        prepared: File?,
        canWrite: () -> Boolean,
    ): List<File>? {
        if (!canWrite()) return null
        val nicknameKey = requireNotNull(ContactNicknamePreferences.preferenceKey(account, contact))
        val notesKey = requireNotNull(ContactNotesPreferences.preferenceKey(account, contact))
        val previous = listOf(pictureKey, nicknameKey, notesKey).associateWith { preferences.getString(it, null) }
        records.loadLocked()
        val edit =
            preferences
                .edit()
                .putString(nicknameKey, ProfileSanitizer.displayName(nickname))
                .putString(notesKey, notes.trim().takeIf(String::isNotEmpty))
        when (change) {
            ContactPictureChange.Keep -> Unit
            ContactPictureChange.Clear -> edit.putString(pictureKey, CLEARED)
            is ContactPictureChange.Replace -> edit.putString(pictureKey, checkNotNull(prepared).name)
        }
        val committed = edit.commit()
        if (committed) {
            prepared?.let(bytes::releaseLocked)
            records.publishLocked()
        } else {
            restore(previous)
        }
        return if (committed) bytes.unreferencedLocked(File(root, owner(account))) else null
    }

    /** A failed commit has already altered Android's memory map; restore it before releasing readers. */
    private fun restore(previous: Map<String, String?>) {
        val editor = preferences.edit()
        previous.forEach { (key, value) -> if (value == null) editor.remove(key) else editor.putString(key, value) }
        editor.commit()
    }

    companion object {
        const val MAX_BYTES = 2 * 1024 * 1024
        private const val CLEARED = "cleared"
        private const val LOG_TAG = "ContactPictureStore"
        private val FILE_NAME = Regex("[a-f0-9-]{36}\\.png")

        /** Serializes writers' preference reads and commits; readers use [records] instead. */
        internal val lock = Any()

        /** Both encoded length and decoded geometry are checked before any image allocation. */
        @Suppress("ReturnCount") // Byte size and sandbox inspection fail closed before geometry checks.
        private fun validPicture(bytes: ByteArray): Boolean {
            if (bytes.size !in 1..MAX_BYTES) return false
            val info =
                dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
                    .inspect(bytes) ?: return false
            return info.mime == "image/png" &&
                info.width == info.height &&
                info.width in 1..dev.ipf.whitenoise.android.media.PRIVATE_CONTACT_PICTURE_EDGE
        }

        /**
         * The cache-key prefix of every private picture [account] chose for [contact], so a Save or Clear retires
         * only that contact's pixels (#3635). Null for an account or contact that can hold no picture.
         */
        fun cacheKeyPrefix(
            account: String,
            contact: String,
        ): String? =
            key(account, contact)?.let {
                val contactDigest = digest(contact.trim().lowercase(java.util.Locale.ROOT))
                ContactPictureReference.cacheKeyPrefix(owner(account), contactDigest)
            }

        /** Identical account/contact normalization to private nickname keys, with filenames containing neither. */
        private fun key(
            account: String?,
            contact: String,
        ): String? {
            ContactNicknamePreferences.preferenceKey(account, contact) ?: return null
            val contactDigest = digest(contact.trim().lowercase(java.util.Locale.ROOT))
            return CONTACT_PICTURE_PREFIX + owner(account!!) + ":" + contactDigest
        }

        /** Matches nickname ownership normalization without exposing the account label in paths. */
        private fun owner(account: String): String = digest(account.trim())

        /** Stable SHA-256 names keep contact identifiers out of local filenames and display handles. */
        private fun digest(value: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(value.toByteArray(Charsets.UTF_8))
                .toHex()

        /** Teardown reports a surviving picture record instead of aborting the remaining sign-out steps. */
        internal fun logSurvivingRecords() {
            Log.w(LOG_TAG, "private picture records survived teardown; orphan maintenance retries")
        }
    }
}

internal const val CONTACT_PICTURE_PREFIX = "contact_picture:"

/** Byte-level file work for one store; only the methods named `Locked` expect [ContactPictureStore.lock]. */
private class ContactPictureBytes(
    private val preferences: SharedPreferences,
    private val deleteDirectory: (File) -> Boolean,
) {
    /** Files an admitted Save is still writing; sweeps skip them until their record commits or fails. */
    private val inFlight = mutableSetOf<File>()

    /** Registers the opaque target before any byte lands so a concurrent sweep cannot treat it as an orphan. */
    fun prepare(
        directory: File,
        bytes: ByteArray,
    ): File {
        val file = File(directory, UUID.randomUUID().toString() + ".png")
        synchronized(ContactPictureStore.lock) { inFlight += file }
        var written = false
        try {
            check(directory.isDirectory || directory.mkdirs())
            FileOutputStream(file).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            written = true
        } finally {
            if (!written) discard(file)
        }
        return file
    }

    /** Forgets and deletes bytes whose record never committed. */
    fun discard(file: File) {
        synchronized(ContactPictureStore.lock) { inFlight -= file }
        file.delete()
    }

    /** A committed record now references [file], so sweeps may judge it by that record alone. */
    fun releaseLocked(file: File) {
        inFlight -= file
    }

    /** Files in one opaque owner directory that neither a committed record nor an admitted Save references. */
    fun unreferencedLocked(directory: File): List<File> {
        val prefix = CONTACT_PICTURE_PREFIX + directory.name + ":"
        val selected =
            preferences.all
                .filterKeys { it.startsWith(prefix) }
                .values
                .toSet()
        // The committed record is authoritative; unavailable orphan files can be retried on next startup.
        return directory.listFiles().orEmpty().filter { it.name !in selected && it !in inFlight }
    }

    /** Drops an owner directory once nothing committed or in flight still lives in it. */
    fun removeIfEmpty(directory: File) {
        synchronized(ContactPictureStore.lock) {
            if (inFlight.none { it.parentFile == directory } && directory.listFiles()?.isEmpty() == true) {
                directory.delete()
            }
        }
    }

    /** Deletes a revoked owner's bytes, sparing files an admitted Save is still writing. */
    fun removeOwner(directory: File) {
        if (!directory.exists()) return
        runCatching {
            val pending = synchronized(ContactPictureStore.lock) { inFlight.filter { it.parentFile == directory } }
            if (pending.isEmpty()) {
                deleteDirectory(directory)
            } else {
                directory
                    .listFiles()
                    .orEmpty()
                    .filter { it !in pending }
                    .forEach(File::delete)
            }
        }
    }
}

/** Revokes and removes one account's pictures in a single step for callers outside the shared teardown. */
internal fun ContactPictureStore.clearAccount(account: String): Boolean {
    val revoked = synchronized(ContactPictureStore.lock) { revokeAccountLocked(account) }
    if (revoked) removeAccountBytes(account)
    return revoked
}

/**
 * Account teardown cannot interleave any of the three private fields with an admitted asynchronous Save.
 * A failed durable picture commit is logged, never thrown: the remaining sign-out or wipe steps must run.
 */
internal fun clearContactPrivateDetails(
    preferences: SharedPreferences,
    account: String,
    pictures: ContactPictureStore,
): Boolean {
    val (nicknamesChanged, revoked) =
        synchronized(ContactPictureStore.lock) {
            pictures.records.loadLocked()
            val changed = ContactNicknamePreferences.clearAllForAccount(preferences, account)
            val notesChanged = ContactNotesPreferences.clearAllForAccount(preferences, account)
            val revoked = pictures.revokeAccountLocked(account)
            // A successful revoke publishes after the name and notes removals, so only a failed one leaves them to
            // publish here.
            if (!revoked && (changed || notesChanged)) pictures.records.publishLocked()
            changed to revoked
        }
    if (revoked) pictures.removeAccountBytes(account) else ContactPictureStore.logSurvivingRecords()
    return nicknamesChanged
}
