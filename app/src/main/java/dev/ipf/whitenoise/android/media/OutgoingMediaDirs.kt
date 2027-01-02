package dev.ipf.whitenoise.android.media

import java.io.File
import java.nio.file.Files

/**
 * Private folders under `noBackupFilesDir` for outgoing originals that cannot be made again: collection copies of a
 * journaled send, in-app camera captures and pasted pictures. Android never clears them with the app cache, so every
 * account wipe, session wipe and orphan sweep has to cover them.
 */
internal object OutgoingMediaDirs {
    /** The folder the file provider exposes; keep `file_paths.xml` in step with it. */
    const val ROOT = "outgoing_media"

    /** The folder for operation-owned collection copies, each named with its account's prefix. */
    private const val COLLECTIONS = "collections"

    /** The parent of every durable outgoing folder. */
    fun root(noBackupFilesDir: File): File = File(noBackupFilesDir, ROOT)

    /** Where a journaled collection keeps its own copies. */
    fun collections(noBackupFilesDir: File): File = File(root(noBackupFilesDir), COLLECTIONS)

    /** Where the camera app writes composer captures. */
    fun camera(noBackupFilesDir: File): File = File(root(noBackupFilesDir), MediaCacheDirs.CAMERA)

    /** Where pictures pasted or dropped into the composer are kept. */
    fun composerPaste(noBackupFilesDir: File): File = File(root(noBackupFilesDir), MediaCacheDirs.COMPOSER_PASTE)

    /** Every camera and paste folder, the older builds' cache ones included, each with its cleanup area name. */
    fun originals(
        cacheDir: File,
        noBackupFilesDir: File,
    ): List<Pair<String, File>> =
        listOf(
            MediaCacheDirs.CAMERA to File(cacheDir, MediaCacheDirs.CAMERA),
            MediaCacheDirs.COMPOSER_PASTE to File(cacheDir, MediaCacheDirs.COMPOSER_PASTE),
            MediaCacheDirs.CAMERA to camera(noBackupFilesDir),
            MediaCacheDirs.COMPOSER_PASTE to composerPaste(noBackupFilesDir),
        )
}

/** Deletes eligible camera and paste entries except [kept]; a null [eligible] covers the entire folder. */
internal fun deleteUnkeptOriginals(
    directory: File,
    kept: Set<String>,
    eligible: Set<String>? = null,
): Boolean {
    val removable: (File) -> Boolean = { it.name !in kept && (eligible == null || it.name in eligible) }
    directory.listFiles()?.filter(removable)?.forEach { it.deleteRecursively() }
    return Files.notExists(directory.toPath()) || directory.listFiles()?.none(removable) == true
}
