package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import java.io.File

private val sourceName = Regex("""account_[0-9a-f]{64}_collection-([0-9a-f]{32})-[0-9]+\.[a-zA-Z0-9]+(?:\.partial)?""")

/** These files have their own journal-backed expiry, separate from ordinary short-lived exports. */
internal fun isCollectionDraftSource(name: String): Boolean = sourceName.matches(name)

/** Private, operation-owned sources independent of composer presentation, keyed like the metadata journal. */
internal class CollectionDraftSourceFiles(
    noBackupDirectory: File,
    private val cacheDirectory: File,
) {
    constructor(context: Context) : this(context.noBackupFilesDir, context.cacheDir)

    private val root = OutgoingMediaDirs.collections(noBackupDirectory)

    /** Where older builds kept copies; journals written then still point here, so cleanup covers it too. */
    private val legacyRoot = File(cacheDirectory, MediaCacheDirs.SHARED)

    /** Where camera and paste originals a record may point to are kept, now and by older builds. */
    private val originalRoots = OutgoingMediaDirs.originals(cacheDirectory, noBackupDirectory).map { it.second }

    /** Names the copy so both the collection journal and existing account wipe can release it. */
    fun fileFor(
        context: Context,
        operation: AttachmentCollectionOperation,
        position: Int,
        suffix: String,
    ): File {
        val owner = sharedPlaintextPrefix(context, operation.accountRef)
        return File(root, "${owner}collection-${journalHash(operation.id)}-$position$suffix")
    }

    /** Releases only files named by this operation's journal key. */
    fun deleteKey(key: String) {
        sources().first.filter { (_, owner) -> owner == key }.forEach { (file, _) -> file.delete() }
    }

    /** Bounds sources left if the process stopped before the operation's journal was committed. */
    fun sweepOrphans(
        held: Set<String>,
        cutoff: Long,
    ) {
        sources().first.forEach { (file, owner) ->
            if (owner !in held && file.lastModified() < cutoff) file.delete()
        }
    }

    /**
     * Releases the copies of one account, including any left without a record by a stopped process. False when a
     * folder could not be listed or a copy is still there.
     */
    fun deleteOwnedBy(accountPrefix: String): Boolean {
        val (files, listed) = sources()
        val owned = files.map { it.first }.filter { it.name.startsWith(accountPrefix) }
        owned.forEach { it.delete() }
        return listed && owned.none(File::exists)
    }

    /**
     * Releases camera and paste originals by name, once no reader holds them, for records that are being removed.
     * False when one is still there.
     */
    fun deleteOriginals(names: Set<String>): Boolean {
        val files = originalRoots.flatMap { directory -> names.map { File(directory, it) } }
        files.forEach(AttachmentPlaintextCache::deleteNowOrOnRelease)
        return files.none(File::exists)
    }

    /**
     * Enumerates only the files owned by collection operations, including partial copies, and reports whether every
     * existing folder could be listed.
     */
    private fun sources(): Pair<List<Pair<File, String>>, Boolean> {
        val listings = listOf(root, legacyRoot).map { if (it.exists()) it.listFiles() else emptyArray() }
        val files =
            listings.filterNotNull().flatMap { it.asList() }.mapNotNull { file ->
                val match = sourceName.matchEntire(file.name)
                match?.groupValues?.get(1)?.let { file to it }
            }
        return files to listings.none { it == null }
    }
}
