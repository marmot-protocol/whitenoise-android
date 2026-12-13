@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import dev.ipf.whitenoise.android.core.DiagnosticErrorMetadata
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

private const val DOCUMENT_SAVE_DESTINATION_PREFS = "whitenoise.document_save_destination"
private const val KEY_MODE = "mode"
private const val KEY_FOLDER_TREE_URI = "folder_tree_uri"
private const val KEY_FOLDER_DISPLAY_NAME = "folder_display_name"
private const val MAX_UNIQUE_NAME_ATTEMPTS = 10_000
private const val PERSISTABLE_TREE_FLAGS =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** User preference controlling where explicit chat document saves are written. */
internal enum class DocumentSaveDestinationMode(
    val storageValue: String,
) {
    DEFAULT_DOWNLOADS("default_downloads"),
    CHOSEN_FOLDER("chosen_folder"),
    ASK_EACH_TIME("ask_each_time"),
    ;

    companion object {
        fun fromStorageValue(value: String?): DocumentSaveDestinationMode =
            entries
                .firstOrNull { it.storageValue == value }
                ?: DEFAULT_DOWNLOADS
    }
}

/** Persisted destination choice for explicit chat document saves. */
internal data class DocumentSaveDestinationPreference(
    val mode: DocumentSaveDestinationMode = DocumentSaveDestinationMode.DEFAULT_DOWNLOADS,
    val folderTreeUri: String? = null,
    val folderDisplayName: String? = null,
) {
    val parsedFolderTreeUri: Uri?
        get() = folderTreeUri?.takeIf { it.isNotBlank() }?.let(Uri::parse)
}

/**
 * Raised when the user's chosen SAF folder was removed or its persisted permission was revoked.
 * Callers must report this outcome and never fall back silently to Downloads.
 */
internal class DocumentFolderUnavailableException(
    cause: Throwable? = null,
) : IOException("chosen document save folder is unavailable", cause),
    DiagnosticErrorMetadata {
    override val diagnosticErrorCode: String = "IO"
    override val diagnosticTechnicalDetail: String = "stage=DOCUMENT_FOLDER_UNAVAILABLE"
}

/** Platform seam for SAF document-tree operations so unit tests can exercise revocation, collisions and cleanup. */
internal interface DocumentTreeAccess {
    fun takePersistablePermission(
        context: Context,
        treeUri: Uri,
    )

    fun releasePersistablePermission(
        context: Context,
        treeUri: Uri,
    )

    fun isAccessible(
        context: Context,
        treeUri: Uri,
    ): Boolean

    fun resolveDisplayName(
        context: Context,
        treeUri: Uri,
    ): String?

    fun listChildDisplayNames(
        context: Context,
        treeUri: Uri,
    ): Set<String>

    fun createDocument(
        context: Context,
        treeUri: Uri,
        mimeType: String,
        displayName: String,
    ): Uri?

    fun deleteDocument(
        context: Context,
        documentUri: Uri,
    ): Boolean
}

internal object AndroidDocumentTreeAccess : DocumentTreeAccess {
    override fun takePersistablePermission(
        context: Context,
        treeUri: Uri,
    ) {
        context.contentResolver.takePersistableUriPermission(treeUri, PERSISTABLE_TREE_FLAGS)
    }

    override fun releasePersistablePermission(
        context: Context,
        treeUri: Uri,
    ) {
        try {
            context.contentResolver.releasePersistableUriPermission(treeUri, PERSISTABLE_TREE_FLAGS)
        } catch (_: SecurityException) {
            // Grant may already have been revoked by the user or system.
        } catch (_: IllegalArgumentException) {
            // Provider or URI is no longer valid.
        }
    }

    override fun isAccessible(
        context: Context,
        treeUri: Uri,
    ): Boolean {
        val resolver = context.contentResolver
        val hasPersistedGrant =
            runCatching {
                resolver.persistedUriPermissions.any { permission ->
                    permission.uri == treeUri && permission.isReadPermission && permission.isWritePermission
                }
            }.getOrDefault(false)
        if (!hasPersistedGrant) return false
        return queryTreeDirectoryWritable(context, treeUri)
    }

    override fun resolveDisplayName(
        context: Context,
        treeUri: Uri,
    ): String? {
        val fromQuery =
            runCatching {
                val treeDocUri = treeDocumentUri(treeUri) ?: return@runCatching null
                context.contentResolver
                    .query(
                        treeDocUri,
                        arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        if (cursor.moveToFirst() && column >= 0 && !cursor.isNull(column)) {
                            cursor.getString(column)?.trim()?.takeIf { it.isNotEmpty() }
                        } else {
                            null
                        }
                    }
            }.getOrNull()
        return fromQuery ?: fallbackFolderDisplayName(treeUri)
    }

    override fun listChildDisplayNames(
        context: Context,
        treeUri: Uri,
    ): Set<String> {
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return emptySet()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeId)
        val names = HashSet<String>()
        try {
            context.contentResolver
                .query(
                    childrenUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    val column = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (column < 0) return@use
                    while (cursor.moveToNext()) {
                        if (!cursor.isNull(column)) {
                            cursor.getString(column)?.takeIf { it.isNotBlank() }?.let(names::add)
                        }
                    }
                }
        } catch (_: SecurityException) {
            // Fall through to createDocument, which surfaces revocation cleanly.
        } catch (_: IllegalArgumentException) {
            // Fall through to createDocument, which surfaces missing tree cleanly.
        }
        return names
    }

    override fun createDocument(
        context: Context,
        treeUri: Uri,
        mimeType: String,
        displayName: String,
    ): Uri? {
        val parentUri = treeDocumentUri(treeUri) ?: return null
        return DocumentsContract.createDocument(context.contentResolver, parentUri, mimeType, displayName)
    }

    override fun deleteDocument(
        context: Context,
        documentUri: Uri,
    ): Boolean =
        runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, documentUri)
        }.getOrDefault(false)

    private fun queryTreeDirectoryWritable(
        context: Context,
        treeUri: Uri,
    ): Boolean =
        runCatching {
            val treeDocUri = treeDocumentUri(treeUri) ?: return@runCatching false
            val projection =
                arrayOf(
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_FLAGS,
                )
            context.contentResolver.query(treeDocUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val mimeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val flagsColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                val mime = if (mimeColumn >= 0 && !cursor.isNull(mimeColumn)) cursor.getString(mimeColumn) else null
                val flags = if (flagsColumn >= 0 && !cursor.isNull(flagsColumn)) cursor.getInt(flagsColumn) else 0
                mime == DocumentsContract.Document.MIME_TYPE_DIR &&
                    (flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0
            } == true
        }.getOrDefault(false)

    private fun treeDocumentUri(treeUri: Uri): Uri? =
        runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        }.getOrNull()
}

/** Device-level Storage setting store for explicit chat document saves (#5166). */
internal object DocumentSaveDestinationPreferences {
    private val mutationLock = Any()
    private val activeSavesByTreeUri = mutableMapOf<Uri, Int>()
    private val pendingGrantReleases = mutableMapOf<Uri, DocumentTreeAccess>()
    private val revisionFlow = MutableStateFlow(0L)

    /** Monotonic counter incremented whenever the persisted preference changes in this process. */
    val revision: StateFlow<Long> = revisionFlow.asStateFlow()

    fun read(context: Context): DocumentSaveDestinationPreference = synchronized(mutationLock) { readLocked(context) }

    fun acquireFolderSaveLease(treeUri: Uri) {
        synchronized(mutationLock) {
            activeSavesByTreeUri[treeUri] = (activeSavesByTreeUri[treeUri] ?: 0) + 1
        }
    }

    fun releaseFolderSaveLease(
        context: Context,
        treeUri: Uri,
    ) {
        synchronized(mutationLock) {
            val remaining = (activeSavesByTreeUri[treeUri] ?: 0) - 1
            if (remaining > 0) {
                activeSavesByTreeUri[treeUri] = remaining
            } else {
                activeSavesByTreeUri.remove(treeUri)
                val pendingAccess = pendingGrantReleases.remove(treeUri)
                if (pendingAccess != null && readLocked(context).parsedFolderTreeUri != treeUri) {
                    pendingAccess.releasePersistablePermission(context, treeUri)
                }
            }
        }
    }

    fun setDefaultDownloads(
        context: Context,
        treeAccess: DocumentTreeAccess = AndroidDocumentTreeAccess,
    ): Boolean =
        setNonFolderMode(
            context = context,
            mode = DocumentSaveDestinationMode.DEFAULT_DOWNLOADS,
            treeAccess = treeAccess,
        )

    fun setAskEachTime(
        context: Context,
        treeAccess: DocumentTreeAccess = AndroidDocumentTreeAccess,
    ): Boolean =
        setNonFolderMode(
            context = context,
            mode = DocumentSaveDestinationMode.ASK_EACH_TIME,
            treeAccess = treeAccess,
        )

    /**
     * Persists [treeUri] as the chosen writable folder after taking persistable read+write permission and confirming
     * the folder accepts document creation. Leaves the prior valid preference and its grant intact on failure.
     */
    fun setChosenFolder(
        context: Context,
        treeUri: Uri,
        treeAccess: DocumentTreeAccess = AndroidDocumentTreeAccess,
    ): Boolean =
        synchronized(mutationLock) {
            val previous = readLocked(context)
            val previousUri = previous.parsedFolderTreeUri
            val granted =
                runCatching {
                    treeAccess.takePersistablePermission(context, treeUri)
                    treeAccess.isAccessible(context, treeUri)
                }.getOrDefault(false)
            val committed =
                if (granted) {
                    val label = treeAccess.resolveDisplayName(context, treeUri) ?: fallbackFolderDisplayName(treeUri)
                    val target =
                        DocumentSaveDestinationPreference(
                            mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                            folderTreeUri = treeUri.toString(),
                            folderDisplayName = label,
                        )
                    writeAndReconcile(context, target, previous)
                } else {
                    false
                }
            if (committed) {
                pendingGrantReleases.remove(treeUri)
                if (previousUri != null && previousUri != treeUri) {
                    scheduleOrReleaseGrantLocked(context, previousUri, treeAccess)
                }
            } else if (previousUri != treeUri) {
                scheduleOrReleaseGrantLocked(context, treeUri, treeAccess)
            }
            committed
        }

    private fun setNonFolderMode(
        context: Context,
        mode: DocumentSaveDestinationMode,
        treeAccess: DocumentTreeAccess,
    ): Boolean =
        synchronized(mutationLock) {
            val previous = readLocked(context)
            val previousUri = previous.parsedFolderTreeUri
            val committed = writeAndReconcile(context, DocumentSaveDestinationPreference(mode), previous)
            if (committed && previousUri != null) {
                scheduleOrReleaseGrantLocked(context, previousUri, treeAccess)
            }
            committed
        }

    private fun scheduleOrReleaseGrantLocked(
        context: Context,
        uri: Uri,
        treeAccess: DocumentTreeAccess,
    ) {
        if ((activeSavesByTreeUri[uri] ?: 0) > 0) {
            pendingGrantReleases[uri] = treeAccess
        } else {
            pendingGrantReleases.remove(uri)
            treeAccess.releasePersistablePermission(context, uri)
        }
    }

    private fun readLocked(context: Context): DocumentSaveDestinationPreference {
        val snapshot = preferences(context).all
        val rawMode = DocumentSaveDestinationMode.fromStorageValue(snapshot[KEY_MODE] as? String)
        val uri = (snapshot[KEY_FOLDER_TREE_URI] as? String)?.takeIf { it.isNotBlank() }
        val displayName = (snapshot[KEY_FOLDER_DISPLAY_NAME] as? String)?.takeIf { it.isNotBlank() }
        return DocumentSaveDestinationPreference(
            mode = rawMode,
            folderTreeUri = uri,
            folderDisplayName = displayName,
        )
    }

    private fun writeAndReconcile(
        context: Context,
        preference: DocumentSaveDestinationPreference,
        fallbackOnFailure: DocumentSaveDestinationPreference,
    ): Boolean {
        val committed = commitPreference(context, preference)
        if (!committed) {
            commitPreference(context, fallbackOnFailure)
        }
        revisionFlow.value += 1L
        return committed
    }

    private fun commitPreference(
        context: Context,
        preference: DocumentSaveDestinationPreference,
    ): Boolean {
        val editor = preferences(context).edit().putString(KEY_MODE, preference.mode.storageValue)
        if (preference.folderTreeUri != null) {
            editor.putString(KEY_FOLDER_TREE_URI, preference.folderTreeUri)
        } else {
            editor.remove(KEY_FOLDER_TREE_URI)
        }
        if (preference.folderDisplayName != null) {
            editor.putString(KEY_FOLDER_DISPLAY_NAME, preference.folderDisplayName)
        } else {
            editor.remove(KEY_FOLDER_DISPLAY_NAME)
        }
        return editor.commit()
    }

    private fun preferences(context: Context) =
        context.applicationContext
            .getSharedPreferences(DOCUMENT_SAVE_DESTINATION_PREFS, Context.MODE_PRIVATE)
}

/** Builds the system folder-picker intent with persistable read/write flags. */
internal fun openDocumentTreeIntent(initialTreeUri: Uri? = null): Intent =
    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            PERSISTABLE_TREE_FLAGS or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
        if (initialTreeUri != null) {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialTreeUri)
        }
    }

/** Best-effort folder label derived from a SAF tree URI when the provider supplies no display name. */
internal fun fallbackFolderDisplayName(treeUri: Uri): String? {
    val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
    val raw = treeId?.substringAfter(':', treeId) ?: treeUri.lastPathSegment
    return raw
        ?.trim('/')
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() }
}

/**
 * Picks a collision-free sanitized display name against [existingDisplayNames] (case-insensitive), preserving
 * extensions (e.g. `report.pdf` -> `report (1).pdf`).
 */
internal fun resolveUniqueDocumentDisplayName(
    requestedFileName: String,
    existingDisplayNames: Set<String>,
): String {
    val safeName = safeDocumentDisplayName(requestedFileName)
    val existingLower = existingDisplayNames.mapTo(HashSet(existingDisplayNames.size)) { it.lowercase(Locale.ROOT) }
    val resolved =
        if (safeName.lowercase(Locale.ROOT) !in existingLower) {
            safeName
        } else {
            val (stem, extension) = splitDisplayNameStemAndExtension(safeName)
            (1..MAX_UNIQUE_NAME_ATTEMPTS)
                .asSequence()
                .map { suffix -> "$stem ($suffix)$extension" }
                .firstOrNull { candidate -> candidate.lowercase(Locale.ROOT) !in existingLower }
                ?: "$stem (${System.currentTimeMillis()})$extension"
        }
    return resolved
}

private fun splitDisplayNameStemAndExtension(name: String): Pair<String, String> {
    val dot = name.lastIndexOf('.')
    return if (dot > 0 && dot < name.lastIndex) {
        name.substring(0, dot) to name.substring(dot)
    } else {
        name to ""
    }
}

/**
 * Writes [source] into a fresh collision-free document inside [treeUri].
 * Throws [DocumentFolderUnavailableException] when access was revoked or the folder was removed.
 * On an interrupted write or lost owner, deletes the newly created incomplete document and rethrows accurately.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun saveDocumentToChosenFolder(
    context: Context,
    treeUri: Uri,
    source: File,
    fileName: String,
    mediaType: String,
    beforePublish: () -> Unit,
    treeAccess: DocumentTreeAccess = AndroidDocumentTreeAccess,
) {
    DocumentSaveDestinationPreferences.acquireFolderSaveLease(treeUri)
    try {
        beforePublish()
        if (!treeAccess.isAccessible(context, treeUri)) {
            throw DocumentFolderUnavailableException()
        }
        AttachmentPlaintextCache.protectPublicationFile(source)
        try {
            val existingNames = treeAccess.listChildDisplayNames(context, treeUri)
            val displayName = resolveUniqueDocumentDisplayName(fileName, existingNames)
            beforePublish()
            val createdUri =
                createDocumentInTree(context, treeUri, normalizeDocumentMime(mediaType), displayName, treeAccess)
            val writeContext = currentCoroutineContext()
            try {
                copyDocumentToDestination(
                    context = context,
                    source = source,
                    destination = createdUri,
                    checkCancellation = { writeContext.ensureActive() },
                    requireOwner = beforePublish,
                )
            } catch (failure: Throwable) {
                withContext(NonCancellable) {
                    cleanupIncompleteCreatedDocument(context, createdUri, failure, treeAccess)
                }
                throw failure
            }
        } finally {
            AttachmentPlaintextCache.unprotectPublicationFile(source)
        }
    } finally {
        DocumentSaveDestinationPreferences.releaseFolderSaveLease(context, treeUri)
    }
}

private fun createDocumentInTree(
    context: Context,
    treeUri: Uri,
    mimeType: String,
    displayName: String,
    treeAccess: DocumentTreeAccess,
): Uri =
    try {
        treeAccess.createDocument(context, treeUri, mimeType, displayName)
            ?: throw DocumentFolderUnavailableException()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (unavailable: DocumentFolderUnavailableException) {
        throw unavailable
    } catch (security: SecurityException) {
        throw DocumentFolderUnavailableException(security)
    } catch (invalid: IllegalArgumentException) {
        throw DocumentFolderUnavailableException(invalid)
    } catch (failure: IOException) {
        throw createDocumentFailure(context, treeUri, treeAccess, failure)
    } catch (failure: IllegalStateException) {
        throw createDocumentFailure(context, treeUri, treeAccess, failure)
    } catch (failure: UnsupportedOperationException) {
        throw createDocumentFailure(context, treeUri, treeAccess, failure)
    }

@Suppress("TooGenericExceptionCaught")
private fun createDocumentFailure(
    context: Context,
    treeUri: Uri,
    treeAccess: DocumentTreeAccess,
    failure: Throwable,
): Throwable =
    if (!runCatching { treeAccess.isAccessible(context, treeUri) }.getOrDefault(false)) {
        DocumentFolderUnavailableException(failure)
    } else {
        AttachmentSaveException(AttachmentSaveStage.DOCUMENT_DESTINATION_OPEN, failure)
    }

@Suppress("TooGenericExceptionCaught")
private fun cleanupIncompleteCreatedDocument(
    context: Context,
    createdUri: Uri,
    originalFailure: Throwable,
    treeAccess: DocumentTreeAccess,
) {
    val deleted =
        runCatching { treeAccess.deleteDocument(context, createdUri) }
            .onFailure { cleanupFailure ->
                if (cleanupFailure !== originalFailure) originalFailure.addSuppressed(cleanupFailure)
            }.getOrDefault(false)
    if (!deleted) {
        runCatching {
            context.contentResolver.openOutputStream(createdUri, "wt")?.use {}
                ?: throw IOException("Could not clear incomplete created document")
        }.exceptionOrNull()
            ?.takeIf { it !== originalFailure }
            ?.let(originalFailure::addSuppressed)
    }
}
