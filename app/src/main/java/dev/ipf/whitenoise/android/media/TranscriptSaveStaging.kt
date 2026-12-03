package dev.ipf.whitenoise.android.media

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

private const val LEGACY_SAVE_PREFIX = "transcript-save-"
private const val PROCESS_MARKER = "process-"
private val processId = "${UUID.randomUUID()}-"

/** Creates an account-owned working directory outside the FileProvider roots. */
internal fun createTranscriptSaveDirectory(
    cacheRoot: File,
    accountRef: String,
): File {
    val root = File(cacheRoot, MediaCacheDirs.TRANSCRIPT_SAVES)
    check(root.isDirectory || root.mkdirs()) { "could not create transcript staging root" }
    val prefix = "${legacySharedPlaintextPrefix(accountRef)}$PROCESS_MARKER$processId"
    return Files.createTempDirectory(root.toPath(), prefix).toFile()
}

/** Reaps abandoned saves, preserving a save already started by this process. */
internal fun sweepOrphanedTranscriptSaves(cacheRoot: File) {
    deleteTranscriptSaveDirectories(
        cacheRoot,
        matches = { !it.name.substringAfter(PROCESS_MARKER, "").startsWith(processId) },
        onFailure = { _, _ -> },
    )
}

/** Retires this account's private staging while preserving other accounts' saved work. */
internal fun wipeTranscriptSaveStaging(
    cacheRoot: File,
    ownerPrefixes: Set<String>,
    onFailure: (String, Throwable) -> Unit,
) {
    deleteTranscriptSaveDirectories(cacheRoot, { entry -> ownerPrefixes.any(entry.name::startsWith) }, onFailure)
}

private fun deleteTranscriptSaveDirectories(
    cacheRoot: File,
    matches: (File) -> Boolean,
    onFailure: (String, Throwable) -> Unit,
) {
    val name = MediaCacheDirs.TRANSCRIPT_SAVES
    val directory = File(cacheRoot, name)
    // Older builds never wrote the managed root. Their unowned temporary directories have no live reader.
    val legacy = listTranscriptSaveDirectories(cacheRoot, onFailure).filter {
        it.isDirectory &&
            it.name.startsWith(LEGACY_SAVE_PREFIX) &&
            it.name.removePrefix(LEGACY_SAVE_PREFIX).toULongOrNull() != null
    }
    val managed = listTranscriptSaveDirectories(directory, onFailure).filter(matches)
    (legacy + managed).forEach { entry ->
        runCatching {
            check(entry.deleteRecursively()) { "could not delete transcript staging" }
        }.onFailure { onFailure(name, it) }
    }
}

private fun listTranscriptSaveDirectories(
    directory: File,
    onFailure: (String, Throwable) -> Unit,
): List<File> =
    runCatching {
        if (directory.exists()) {
            directory.listFiles()?.toList() ?: throw IOException("could not list transcript staging")
        } else {
            emptyList()
        }
    }.onFailure { onFailure(MediaCacheDirs.TRANSCRIPT_SAVES, it) }.getOrDefault(emptyList())
