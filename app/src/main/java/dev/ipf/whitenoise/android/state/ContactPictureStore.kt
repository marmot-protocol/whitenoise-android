package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.core.PRIVATE_CONTACT_KEY_PREFIX
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.PRIVATE_CONTACT_PICTURE_EDGE
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import java.io.File
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import java.util.Locale
import java.util.UUID

internal data class ContactPictureReference(
    val owner: String,
    val contact: String,
    val fileName: String,
) {
    val cacheKey: String get() = cacheKeyPrefix(owner, contact) + fileName

    companion object {
        fun cacheKeyPrefix(
            owner: String,
            contact: String,
        ): String = "${PRIVATE_CONTACT_KEY_PREFIX}$owner:$contact:"
    }
}

internal sealed interface ContactPictureChange {
    data object Keep : ContactPictureChange

    data object Clear : ContactPictureChange

    class Replace(
        val bytes: ByteArray,
    ) : ContactPictureChange
}

/** Account-private encrypted image files committed atomically with nickname/notes via [ContactDetailsSecureStore]. */
@Suppress("TooManyFunctions")
internal class ContactPictureStore(
    internal val detailsStore: ContactDetailsSecureStore,
    private val root: File,
    deleteDirectory: (File) -> Boolean = File::deleteRecursively,
) {
    constructor(
        preferences: SharedPreferences,
        root: File,
        deleteDirectory: (File) -> Boolean = File::deleteRecursively,
    ) : this(ContactDetailsSecureStore.forPreferences(preferences), root, deleteDirectory)

    private val bytes = ContactPictureBytes(detailsStore, deleteDirectory)
    val records = CommittedContactDetails(detailsStore)

    fun reference(
        account: String?,
        contact: String,
    ): ContactPictureReference? {
        val key = key(account, contact) ?: return null
        return records[key]?.takeIf(FILE_NAME::matches)?.let { file ->
            ContactPictureReference(owner(account!!), contactDigest(contact), file)
        }
    }

    fun current(reference: ContactPictureReference): ContactPictureReference? =
        records[CONTACT_PICTURE_PREFIX + reference.owner + ":" + reference.contact]
            ?.takeIf(FILE_NAME::matches)
            ?.let { reference.copy(fileName = it) }

    fun belongsToAccount(
        reference: ContactPictureReference,
        account: String?,
    ): Boolean = account != null && reference.owner == owner(account)

    fun hasChoice(
        account: String,
        contact: String,
    ): Boolean = key(account, contact)?.let(records::contains) == true

    @Suppress("ReturnCount")
    fun read(reference: ContactPictureReference): ByteArray? {
        val record = CONTACT_PICTURE_PREFIX + reference.owner + ":" + reference.contact
        val selected = FILE_NAME.matches(reference.fileName) && records[record] == reference.fileName
        val directory = File(root, reference.owner)
        val file = File(directory, reference.fileName)
        if (!selected || !file.isFile) return null
        if (reference.fileName.endsWith(ENCRYPTED_SUFFIX)) {
            val decrypted =
                EncryptedFileEnvelope.readEncryptedFile(
                    file = file,
                    maxPlaintextBytes = MAX_BYTES,
                    keyProvider = pictureKeyProvider,
                    aad = pictureAad(reference.owner, reference.fileName),
                ) ?: return null
            return decrypted.takeIf(::validPicture)
        }
        val plaintext = readLegacyPlaintext(file) ?: return null
        migrateLegacyPlaintextPicture(record, directory, file, reference.fileName, plaintext)
        return plaintext
    }

    private fun readLegacyPlaintext(file: File): ByteArray? {
        if (!file.isFile || file.length() !in 1..MAX_BYTES.toLong()) return null
        return runCatching { file.inputStream().use { MediaPipeline.readBoundedBytes(it, MAX_BYTES) } }
            .getOrNull()
            ?.takeIf(::validPicture)
    }

    private fun migrateLegacyPlaintextPicture(
        recordKey: String,
        directory: File,
        legacyFile: File,
        legacyFileName: String,
        plaintext: ByteArray,
    ) {
        var prepared: File? = null
        try {
            prepared = bytes.prepare(directory, plaintext)
            val committed =
                synchronized(lock) {
                    if (detailsStore.readAllLocked()[recordKey] != legacyFileName) {
                        false
                    } else {
                        records.loadLocked()
                        detailsStore.updateDurablyLocked(mapOf(recordKey to prepared!!.name)).also { updated ->
                            if (updated) {
                                bytes.releaseLocked(prepared!!)
                                records.publishLocked()
                            }
                        }
                    }
                }
            if (committed) {
                prepared = null
                legacyFile.delete()
            }
        } catch (_: GeneralSecurityException) {
            Log.w(LOG_TAG, "legacy_contact_picture_migration_unavailable")
        } catch (_: ProviderException) {
            Log.w(LOG_TAG, "legacy_contact_picture_migration_unavailable")
        } finally {
            prepared?.let(bytes::discard)
        }
    }

    @Suppress("ReturnCount")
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
                prepared =
                    try {
                        bytes.prepare(directory, change.bytes)
                    } catch (_: GeneralSecurityException) {
                        return false
                    } catch (_: ProviderException) {
                        return false
                    }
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

    fun revokeAccountLocked(account: String): Boolean {
        val prefix = CONTACT_PICTURE_PREFIX + owner(account) + ":"
        records.loadLocked()
        val (_, committed) = detailsStore.removeMatchingDurablyLocked { it.startsWith(prefix) }
        if (committed) records.publishLocked()
        return committed
    }

    fun removeAccountBytes(account: String) = bytes.removeOwner(File(root, owner(account)))

    /**
     * Removes the nickname, notes and picture records, then the picture directories, of every account [match]
     * accepts, while [isCurrent] holds; it is asked again before the records commit and before each directory goes,
     * because a newer account list can arrive during the I/O. Directories go even when their records are already gone.
     * Throws if records or directories could not be removed. [allowUnreadableDetails] lets pre-import cleanup
     * continue when only the optional encrypted details cannot be read.
     */
    fun removeAccounts(
        match: AccountResidueMatch,
        allowUnreadableDetails: Boolean = false,
        isCurrent: () -> Boolean = { true },
    ) {
        synchronized(lock) {
            if (!isCurrent()) return
            records.loadLocked()
            // Loading can migrate and take a while, so finish it before the last check ahead of the commit.
            detailsStore.readAllOrNullLocked()
            if (isCurrent()) {
                val (_, committed) =
                    detailsStore.removeMatchingDurablyLocked(allowUnreadable = allowUnreadableDetails) {
                        isContactRecordOf(it, match)
                    }
                check(committed) { "contact details cleanup not saved" }
                records.publishLocked()
                val directories = root.listFiles()
                check(directories != null || !root.exists()) { "contact picture directories unreadable" }
                val departing = directories.orEmpty().filter { it.isDirectory && match.trimmedLabelToken(it.name) }
                var superseded = false
                for (directory in departing) {
                    if (!isCurrent()) {
                        superseded = true
                        break
                    }
                    bytes.removeOwner(directory)
                }
                if (!superseded) {
                    check(departing.none(File::exists)) { "contact picture files not removed" }
                }
            }
        }
    }

    fun cleanOrphans() {
        val snapshot =
            synchronized(lock) {
                records.loadLocked()
                detailsStore.readAllOrNullLocked()
            } ?: return
        migrateLegacyPictures(snapshot)
        val directories = root.listFiles().orEmpty().filter(File::isDirectory)
        val leftovers = synchronized(lock) { directories.flatMap(bytes::unreferencedLocked) }
        leftovers.forEach(File::delete)
        directories.forEach(bytes::removeIfEmpty)
    }

    private fun migrateLegacyPictures(snapshot: Map<String, String>) {
        snapshot.forEach { (recordKey, fileName) ->
            if (!recordKey.startsWith(CONTACT_PICTURE_PREFIX) || fileName.endsWith(ENCRYPTED_SUFFIX)) return@forEach
            if (!FILE_NAME.matches(fileName)) return@forEach
            val ownerDir = recordKey.removePrefix(CONTACT_PICTURE_PREFIX).substringBefore(':')
            if (ownerDir.isEmpty()) return@forEach
            val directory = File(root, ownerDir)
            val file = File(directory, fileName)
            val plaintext = readLegacyPlaintext(file) ?: return@forEach
            migrateLegacyPlaintextPicture(recordKey, directory, file, fileName, plaintext)
        }
    }

    @Suppress("LongParameterList")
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
        records.loadLocked()
        val updates =
            buildMap<String, String?> {
                put(nicknameKey, ProfileSanitizer.displayName(nickname))
                put(notesKey, normalizedTrimmed(notes))
                when (change) {
                    ContactPictureChange.Keep -> Unit
                    ContactPictureChange.Clear -> put(pictureKey, CLEARED)
                    is ContactPictureChange.Replace -> put(pictureKey, checkNotNull(prepared).name)
                }
            }
        val committed = detailsStore.updateDurablyLocked(updates)
        if (committed) {
            prepared?.let(bytes::releaseLocked)
            records.publishLocked()
        }
        return if (committed) bytes.unreferencedLocked(File(root, owner(account))) else null
    }

    companion object {
        const val MAX_BYTES = 2 * 1024 * 1024
        private const val CLEARED = "cleared"
        private const val LOG_TAG = "ContactPictureStore"
        private const val ENCRYPTED_SUFFIX = ".enc"
        private const val KEY_ALIAS = "whitenoise.contact_pictures.aes_gcm.v1"
        private val FILE_NAME = Regex("[a-f0-9-]{36}\\.(?:enc|png)")
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

        internal val pictureKeyProvider: SecureStoreKeyProvider
            get() = keyProviders.current

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)

        internal fun pictureAad(
            owner: String,
            fileName: String,
        ): ByteArray = listOf("contact-picture", "v1", owner, fileName).joinToString(":").toByteArray(Charsets.UTF_8)

        internal val lock = Any()

        @Suppress("ReturnCount")
        private fun validPicture(bytes: ByteArray): Boolean {
            if (bytes.size !in 1..MAX_BYTES) return false
            val info = IsolatedMediaDecoder.inspect(bytes) ?: return false
            return info.mime == "image/png" &&
                info.width == info.height &&
                info.width in 1..PRIVATE_CONTACT_PICTURE_EDGE
        }

        fun cacheKeyPrefix(
            account: String,
            contact: String,
        ): String? {
            key(account, contact) ?: return null
            return ContactPictureReference.cacheKeyPrefix(owner(account), contactDigest(contact))
        }

        private fun key(
            account: String?,
            contact: String,
        ): String? {
            ContactNicknamePreferences.preferenceKey(account, contact) ?: return null
            return CONTACT_PICTURE_PREFIX + owner(account!!) + ":" + contactDigest(contact)
        }

        private fun contactDigest(contact: String): String = digest(contact.trim().lowercase(Locale.ROOT))

        private fun owner(account: String): String = digest(account.trim())

        private fun digest(value: String): String {
            val bytes = value.toByteArray(Charsets.UTF_8)
            return MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
        }

        /** Logs when private picture records could not be removed during teardown. */
        internal fun logSurvivingRecords() {
            Log.w(LOG_TAG, "private picture records survived teardown; account-list cleanup retries")
        }
    }
}

internal const val CONTACT_PICTURE_PREFIX = "contact_picture:"

/** Whether [match] accepts the account that owns this nickname, notes or picture record key. */
private fun isContactRecordOf(
    key: String,
    match: AccountResidueMatch,
): Boolean =
    if (key.startsWith(CONTACT_PICTURE_PREFIX)) {
        match.trimmedLabelToken(key.removePrefix(CONTACT_PICTURE_PREFIX).substringBefore(':'))
    } else {
        listOf(ContactNicknamePreferences.KeyPrefix, ContactNotesPreferences.KeyPrefix).any { prefix ->
            lengthPrefixedAccount(key, prefix)?.let(match::trimmedLabel) == true
        }
    }

private class ContactPictureBytes(
    private val detailsStore: ContactDetailsSecureStore,
    private val deleteDirectory: (File) -> Boolean,
) {
    private val inFlight = mutableSetOf<File>()

    fun prepare(
        directory: File,
        bytes: ByteArray,
    ): File {
        val fileName = UUID.randomUUID().toString() + ".enc"
        val file = File(directory, fileName)
        synchronized(ContactPictureStore.lock) { inFlight += file }
        var written = false
        try {
            check(directory.isDirectory || directory.mkdirs())
            EncryptedFileEnvelope.writeEncryptedFile(
                file = file,
                plaintext = bytes,
                keyProvider = ContactPictureStore.pictureKeyProvider,
                aad = ContactPictureStore.pictureAad(directory.name, fileName),
            )
            written = true
        } finally {
            if (!written) discard(file)
        }
        return file
    }

    fun discard(file: File) {
        synchronized(ContactPictureStore.lock) { inFlight -= file }
        file.delete()
    }

    fun releaseLocked(file: File) {
        inFlight -= file
    }

    fun unreferencedLocked(directory: File): List<File> {
        val current = detailsStore.readAllOrNullLocked() ?: return emptyList()
        val prefix = CONTACT_PICTURE_PREFIX + directory.name + ":"
        val selected = current.filterKeys { it.startsWith(prefix) }.values.toSet()
        return directory.listFiles().orEmpty().filter { it.name !in selected && it !in inFlight }
    }

    fun removeIfEmpty(directory: File) {
        synchronized(ContactPictureStore.lock) {
            if (inFlight.none { it.parentFile == directory } && directory.listFiles()?.isEmpty() == true) {
                directory.delete()
            }
        }
    }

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

internal fun WhiteNoiseAppState.createContactPictureStore(): ContactPictureStore =
    ContactPictureStore(
        ContactDetailsSecureStore.create(appContext, preferences),
        appContext.noBackupFilesDir.resolve("contact-pictures"),
    )

/** Attaches process-wide avatar and startup policy hooks without performing disk I/O on Main. */
internal fun WhiteNoiseAppState.attachProcessStoreHooks(store: ContactPictureStore) {
    dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
        .attach(store) { activeAccountRef }
    dev.ipf.whitenoise.android.core.AvatarImageLoader
        .attachActiveAccount { activeAccountRef }
    EnforcedAttachmentPolicyAccounts.attachPreferences { preferences }
}

internal fun ContactPictureStore.clearAccount(account: String): Boolean {
    val revoked = synchronized(ContactPictureStore.lock) { revokeAccountLocked(account) }
    if (revoked) removeAccountBytes(account)
    return revoked
}

internal fun clearContactPrivateDetails(
    detailsStore: ContactDetailsSecureStore,
    account: String,
    pictures: ContactPictureStore,
): Boolean {
    val (nicknamesChanged, revoked) =
        synchronized(ContactPictureStore.lock) {
            pictures.records.loadLocked()
            val changed = ContactNicknamePreferences.clearAllForAccount(detailsStore, account)
            val notesChanged = ContactNotesPreferences.clearAllForAccount(detailsStore, account)
            val revoked = pictures.revokeAccountLocked(account)
            if (!revoked && (changed || notesChanged)) pictures.records.publishLocked()
            changed to revoked
        }
    if (revoked) pictures.removeAccountBytes(account) else ContactPictureStore.logSurvivingRecords()
    return nicknamesChanged
}

internal fun clearContactPrivateDetails(
    preferences: SharedPreferences,
    account: String,
    pictures: ContactPictureStore,
): Boolean = clearContactPrivateDetails(ContactDetailsSecureStore.forPreferences(preferences), account, pictures)
