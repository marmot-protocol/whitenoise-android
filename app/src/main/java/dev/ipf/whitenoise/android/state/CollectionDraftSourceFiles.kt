package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.Uri
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.OutgoingMediaDirs
import dev.ipf.whitenoise.android.media.sharedPlaintextPrefix
import java.io.File
import java.nio.file.Files

private val sourceName = Regex("""account_[0-9a-f]{64}_collection-([0-9a-f]{32})-[0-9]+\.[a-zA-Z0-9]+(?:\.partial)?""")

/** These files have their own journal-backed expiry, separate from ordinary short-lived exports. */
internal fun isCollectionDraftSource(name: String): Boolean = sourceName.matches(name)

/** Private, operation-owned sources independent of composer presentation, keyed like the metadata journal. */
internal class CollectionDraftSourceFiles(
    noBackupDirectory: File,
    private val cacheDirectory: File,
    private val fileAuthority: String? = null,
) {
    constructor(context: Context) :
        this(context.noBackupFilesDir, context.cacheDir, "${context.packageName}.fileprovider")

    private val root = OutgoingMediaDirs.collections(noBackupDirectory)

    /** Where older builds kept copies; journals written then still point here, so cleanup covers it too. */
    private val legacyRoot = File(cacheDirectory, MediaCacheDirs.SHARED)

    /** Where camera and paste originals a record may point to are kept, now and by older builds. */
    private val originalRoots = OutgoingMediaDirs.originals(cacheDirectory, noBackupDirectory).map { it.second }

    /** Where each of the file provider's outgoing path names leads; keep in step with `file_paths.xml`. */
    private val providerRoots =
        mapOf(
            OutgoingMediaDirs.ROOT to OutgoingMediaDirs.root(noBackupDirectory),
            MediaCacheDirs.CAMERA to File(cacheDirectory, MediaCacheDirs.CAMERA),
            MediaCacheDirs.COMPOSER_PASTE to File(cacheDirectory, MediaCacheDirs.COMPOSER_PASTE),
        )

    /**
     * Whether every item of [operation] that reads one of this app's outgoing files still finds it. Other providers'
     * URIs are theirs to keep, so they always count.
     */
    fun holdsSources(operation: AttachmentCollectionOperation): Boolean =
        operation.cleanupOnly ||
            operation.items.all { item ->
                outgoingFile(item.uri)?.let { file -> file.isFile && file.canRead() } != false
            }

    /** The outgoing file behind [uri], or null when it is not one of this app's. */
    private fun outgoingFile(uri: String): File? {
        val authority = fileAuthority ?: return null
        val parsed = Uri.parse(uri).takeIf { it.scheme == "content" && it.authority == authority } ?: return null
        val segments = parsed.pathSegments
        val directory = providerRoots[segments.firstOrNull()]
        return directory?.let { File(it, segments.drop(1).joinToString("/")) }
    }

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

    /** Proves a damaged record has no operation copies or possible originals on this installation. */
    fun hasNoSourcesFor(key: String): Boolean =
        runCatching {
            val (copies, listedAll) = sources()
            listedAll &&
                copies.none { (_, owner) -> owner == key } &&
                originalRoots.all { directory ->
                    Files.notExists(directory.toPath()) || directory.list()?.none(::isOutgoingOriginalName) == true
                }
        }.getOrDefault(false)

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

    /** Only a direct child of our own camera or paste provider root can be released by this send. */
    fun ownedOriginals(operation: AttachmentCollectionOperation): Set<File> =
        operation.items.mapNotNullTo(mutableSetOf()) { item ->
            outgoingFile(item.uri)?.takeIf { it.parentFile in originalRoots && isOutgoingOriginalName(it.name) }
        }

    /** Release only the exact private files this collection used, once no other record names them. */
    fun deleteOriginals(
        originals: Set<File>,
        shared: Set<String>,
    ): Boolean {
        val files = originals.filterNot { it.name in shared }
        files.forEach(AttachmentPlaintextCache::deleteNowOrOnRelease)
        return files.none(File::exists)
    }

    /**
     * Enumerates only the files owned by collection operations, including partial copies, and reports whether every
     * existing folder could be listed.
     */
    private fun sources(): Pair<List<Pair<File, String>>, Boolean> {
        val listings =
            listOf(root, legacyRoot).map { directory ->
                if (Files.notExists(directory.toPath())) emptyArray() else directory.listFiles()
            }
        val files =
            listings.filterNotNull().flatMap { it.asList() }.mapNotNull { file ->
                val match = sourceName.matchEntire(file.name)
                match?.groupValues?.get(1)?.let { file to it }
            }
        return files to listings.none { it == null }
    }
}
