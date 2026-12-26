package dev.ipf.whitenoise.android.media

import java.io.File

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
}
