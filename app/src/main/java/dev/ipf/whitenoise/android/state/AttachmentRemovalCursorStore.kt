package dev.ipf.whitenoise.android.state

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Exact runtime label and normalized native account ID; labels are never trimmed or case folded. */
internal class AttachmentRemovalOwner(
    val label: String,
    accountIdHex: String,
) {
    val accountIdHex: String = accountIdHex.trim().lowercase(Locale.ROOT)

    /** Compares both components, including exact label whitespace. */
    override fun equals(other: Any?): Boolean {
        if (other !is AttachmentRemovalOwner) return false
        return label == other.label && accountIdHex == other.accountIdHex
    }

    /** Hashes the same exact owner pair used by [equals]. */
    override fun hashCode(): Int = 31 * label.hashCode() + accountIdHex.hashCode()
}

/**
 * One atomic checkpoint file per native owner under Android's no-backup directory. A failed replacement leaves
 * the prior file intact; there is no optimistic in-memory checkpoint. Disk operations serialize on a
 * directory-scoped IO lock, keeping Main-thread session updates free of storage waits.
 */
internal class AttachmentRemovalCursorStore(
    noBackupDirectory: File,
    private val replace: (File, File) -> Unit = { source, destination ->
        Files.move(
            source.toPath(),
            destination.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
        Unit
    },
) {
    private val directory = File(noBackupDirectory, "attachment-removal-cursors-v1")
    private val fileLock = lockFor(directory)

    /** Reads the exact opaque cursor from disk, or null before this owner has a successful checkpoint. */
    fun read(owner: AttachmentRemovalOwner): String? =
        synchronized(fileLock) {
            val file = file(owner)
            if (!file.exists()) return@synchronized null
            val record = readOrDiscard(file) ?: return@synchronized null
            if (record.first == owner) {
                record.second
            } else {
                delete(file)
                null
            }
        }

    /**
     * Writes and syncs a temporary file before atomic replacement. Serializes with retirement/cleanup on
     * [fileLock] while checking [current] only at entry and commit, preventing a retired session from recreating
     * its checkpoint without blocking Main-thread callers on disk sync.
     */
    fun commit(
        owner: AttachmentRemovalOwner,
        cursor: String,
        current: () -> Boolean = { true },
    ) = synchronized(fileLock) {
        check(current()) { "attachment removal session retired" }
        check(directory.isDirectory || directory.mkdirs()) { "attachment removal cursor directory unavailable" }
        val temporary = File.createTempFile("checkpoint-", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { output ->
                DataOutputStream(output).use { record ->
                    record.writeUTF(owner.label)
                    record.writeUTF(owner.accountIdHex)
                    record.writeUTF(cursor)
                    record.flush()
                    output.fd.sync()
                }
            }
            check(current()) { "attachment removal session retired" }
            replace(temporary, file(owner))
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
    }

    /** Deletes only this exact owner's checkpoint; a refused deletion remains visible for retry. */
    fun clear(owner: AttachmentRemovalOwner) = synchronized(fileLock) { delete(file(owner)) }

    /** Deletes every checkpoint and abandoned temporary file, without writing a replacement checkpoint. */
    fun clearAll() = synchronized(fileLock) { files().forEach(::delete) }

    /** Removes checkpoints for departed labels or owner pairs absent from the accepted account inventory. */
    fun removeAccounts(
        match: AccountResidueMatch,
        isCurrent: () -> Boolean = { true },
        beforeDelete: () -> Unit = {},
    ) = synchronized(fileLock) {
        if (!isCurrent()) return@synchronized
        beforeDelete()
        files().filter { it.extension == "cursor" || it.extension == "tmp" }.forEach { file ->
            if (!isCurrent()) return@synchronized
            val owner = readOrDiscard(file)?.first
            if (owner != null && match.owner(owner.label, owner.accountIdHex)) delete(file)
        }
    }

    /** Enumerates this private directory, distinguishing an absent directory from a failed listing. */
    private fun files(): List<File> =
        if (!directory.exists()) {
            emptyList()
        } else {
            checkNotNull(directory.listFiles()) { "cursor directory unreadable" }.toList()
        }

    /** Unlinks atomically without following symlinks, throwing IOException on genuine deletion failure. */
    private fun delete(file: File) {
        Files.deleteIfExists(file.toPath())
    }

    /** Discards unreadable checkpoints conservatively so the next drain must reconcile from a missing cursor. */
    private fun readOrDiscard(file: File): Pair<AttachmentRemovalOwner, String>? =
        try {
            readRecord(file)
        } catch (_: IOException) {
            delete(file)
            null
        } catch (_: IllegalStateException) {
            delete(file)
            null
        }

    /** Reads an owner-bound checkpoint and rejects malformed/trailing data. */
    private fun readRecord(file: File): Pair<AttachmentRemovalOwner, String> =
        file.inputStream().use { stream ->
            DataInputStream(stream).use { input ->
                val owner = AttachmentRemovalOwner(input.readUTF(), input.readUTF())
                val cursor = input.readUTF()
                check(input.read() == -1) { "attachment removal cursor has trailing data" }
                owner to cursor
            }
        }

    /** Length-prefixes the exact components before hashing so delimiter-containing labels remain distinct. */
    private fun file(owner: AttachmentRemovalOwner): File {
        val digest = MessageDigest.getInstance("SHA-256")
        for (component in listOf(owner.label, owner.accountIdHex)) {
            val bytes = component.toByteArray(Charsets.UTF_8)
            digest.update(
                java.nio.ByteBuffer
                    .allocate(Int.SIZE_BYTES)
                    .putInt(bytes.size)
                    .array(),
            )
            digest.update(bytes)
        }
        val name = digest.digest().joinToString("") { "%02x".format(it) }
        return File(directory, "$name.cursor")
    }

    private companion object {
        private val directoryLocks = ConcurrentHashMap<String, Any>()

        /** Shares one IO lock across all store instances pointing at the same cursor directory. */
        fun lockFor(directory: File): Any =
            directoryLocks.computeIfAbsent(
                directory
                    .toPath()
                    .toAbsolutePath()
                    .normalize()
                    .toString(),
            ) { Any() }
    }
}
