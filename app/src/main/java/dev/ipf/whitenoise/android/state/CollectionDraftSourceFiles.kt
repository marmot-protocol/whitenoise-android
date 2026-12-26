package dev.ipf.whitenoise.android.state

import android.content.Context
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
    private val originalRoots =
        listOf(
            OutgoingMediaDirs.camera(noBackupDirectory),
            OutgoingMediaDirs.composerPaste(noBackupDirectory),
            File(cacheDirectory, MediaCacheDirs.CAMERA),
            File(cacheDirectory, MediaCacheDirs.COMPOSER_PASTE),
        )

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
        sources().filter { (_, owner) -> owner == key }.forEach { (file, _) -> file.delete() }
    }

    /** Bounds sources left if the process stopped before the operation's journal was committed. */
    fun sweepOrphans(
        held: Set<String>,
        cutoff: Long,
    ) {
        sources().forEach { (file, owner) ->
            if (owner !in held && file.lastModified() < cutoff) file.delete()
        }
    }

    /** Releases the copies of one account, including any left without a record by a stopped process. */
    fun deleteOwnedBy(accountPrefix: String) {
        sources().forEach { (file, _) -> if (file.name.startsWith(accountPrefix)) file.delete() }
    }

    /** Releases camera and paste originals by name, for records that are removed with their account or chat. */
    fun deleteOriginals(names: Set<String>) {
        originalRoots.forEach { directory -> names.forEach { File(directory, it).delete() } }
    }

    /** Enumerates only the files owned by collection operations, including partial copies. */
    private fun sources(): List<Pair<File, String>> =
        listOf(root, legacyRoot).flatMap { it.listFiles().orEmpty().asList() }.mapNotNull { file ->
            val match = sourceName.matchEntire(file.name)
            match?.groupValues?.get(1)?.let { file to it }
        }
}
