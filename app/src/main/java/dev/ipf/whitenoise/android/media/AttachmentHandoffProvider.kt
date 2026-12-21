package dev.ipf.whitenoise.android.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.ipf.whitenoise.android.PushWakeRecoveryStart
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

/**
 * Dedicated, non-exported read-only [ContentProvider] serving MDK attachment handoff leases strictly by opaque
 * in-memory tokens (`content://<authority>/handoff/<token>/<verifiedFileName>`). Never exposes account roots or
 * `FileProvider` directories, rejects unknown/released/traversal URIs, and reports every call to
 * [PushWakeRecoveryStart].
 */
@Suppress("TooManyFunctions") // ContentProvider overrides every platform read/write/metadata entry point.
class AttachmentHandoffProvider : ContentProvider() {
    /** Performs no storage I/O at process start; live leases are registered on demand. */
    override fun onCreate(): Boolean = true

    /** Serves only [OpenableColumns.DISPLAY_NAME] and [OpenableColumns.SIZE] for a validated live token. */
    @Suppress("MissingUseCall") // Caller owns and closes the returned Cursor.
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        PushWakeRecoveryStart.providerAsked()
        val entry =
            when (val lookup = resolve(uri)) {
                is HandoffProviderLookup.Valid -> lookup.entry
                HandoffProviderLookup.NotFound -> return null
                is HandoffProviderLookup.Rejected -> throw SecurityException("Invalid attachment handoff URI")
            }
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(
                columns.map { column ->
                    when (column) {
                        OpenableColumns.DISPLAY_NAME -> entry.displayName
                        OpenableColumns.SIZE -> entry.canonicalFile.length()
                        else -> null
                    }
                },
            )
        }
    }

    /** Returns the verified MIME type for a live registered token; rejects malformed/traversal URIs. */
    override fun getType(uri: Uri): String? {
        PushWakeRecoveryStart.providerAsked()
        return when (val lookup = resolve(uri)) {
            is HandoffProviderLookup.Valid -> lookup.entry.verifiedMime
            HandoffProviderLookup.NotFound -> null
            is HandoffProviderLookup.Rejected -> throw SecurityException("Invalid attachment handoff URI")
        }
    }

    /** Never advertises MIME metadata to callers without a URI grant. */
    override fun getTypeAnonymous(uri: Uri): String? {
        PushWakeRecoveryStart.providerAsked()
        return null
    }

    /** Advertises only the lease's verified MIME type when it matches [mimeTypeFilter]. */
    override fun getStreamTypes(
        uri: Uri,
        mimeTypeFilter: String,
    ): Array<String>? {
        PushWakeRecoveryStart.providerAsked()
        val entry =
            when (val lookup = resolve(uri)) {
                is HandoffProviderLookup.Valid -> lookup.entry
                HandoffProviderLookup.NotFound -> return null
                is HandoffProviderLookup.Rejected -> throw SecurityException("Invalid attachment handoff URI")
            }
        return if (mimeMatchesFilter(entry.verifiedMime, mimeTypeFilter)) arrayOf(entry.verifiedMime) else null
    }

    /** Opens a read-only descriptor for a validated live token; rejects write modes and invalid URIs. */
    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        PushWakeRecoveryStart.providerAsked()
        return openReadOnlyDescriptor(uri, mode)
    }

    /** Routes asset-descriptor opens through the same read-only token validation. */
    override fun openAssetFile(
        uri: Uri,
        mode: String,
    ): AssetFileDescriptor {
        PushWakeRecoveryStart.providerAsked()
        val descriptor = openReadOnlyDescriptor(uri, mode)
        return AssetFileDescriptor(descriptor, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    /** Routes typed-descriptor opens through the same read-only validation and verified MIME check. */
    override fun openTypedAssetFile(
        uri: Uri,
        mimeTypeFilter: String,
        opts: Bundle?,
    ): AssetFileDescriptor {
        PushWakeRecoveryStart.providerAsked()
        val entry = requireValidForOpen(uri)
        if (!mimeMatchesFilter(entry.verifiedMime, mimeTypeFilter)) {
            throw FileNotFoundException("Unsupported MIME type filter for attachment handoff")
        }
        val descriptor = ParcelFileDescriptor.open(entry.canonicalFile, ParcelFileDescriptor.MODE_READ_ONLY)
        return AssetFileDescriptor(descriptor, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    /** Reports the request and declines canonicalization. */
    override fun canonicalize(url: Uri): Uri? {
        PushWakeRecoveryStart.providerAsked()
        return null
    }

    /** Reports the request and returns the URI unchanged without expanding grants. */
    override fun uncanonicalize(url: Uri): Uri? {
        PushWakeRecoveryStart.providerAsked()
        return null
    }

    /** Attachment handoffs are strictly read-only. */
    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? {
        PushWakeRecoveryStart.providerAsked()
        throw UnsupportedOperationException("Attachment handoff provider is read-only")
    }

    /** Attachment handoffs are strictly read-only. */
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        PushWakeRecoveryStart.providerAsked()
        throw UnsupportedOperationException("Attachment handoff provider is read-only")
    }

    /** Lease release owns deletion; external callers cannot delete handoff copies. */
    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        PushWakeRecoveryStart.providerAsked()
        throw UnsupportedOperationException("Attachment handoff provider is read-only")
    }

    /** Rejects non-read modes and opens a read-only descriptor for a validated live handoff entry. */
    private fun openReadOnlyDescriptor(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Attachment handoff provider is read-only")
        val entry = requireValidForOpen(uri)
        return ParcelFileDescriptor.open(entry.canonicalFile, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** Resolves [uri] for descriptor opening, mapping missing and malformed entries to platform exceptions. */
    private fun requireValidForOpen(uri: Uri): RegisteredAttachmentHandoff =
        when (val lookup = resolve(uri)) {
            is HandoffProviderLookup.Valid -> lookup.entry
            HandoffProviderLookup.NotFound -> throw FileNotFoundException("Attachment handoff unavailable")
            is HandoffProviderLookup.Rejected -> throw SecurityException("Invalid attachment handoff URI")
        }

    /** Looks up [uri] in the active registry confined beneath the app's MDK accounts root. */
    private fun resolve(uri: Uri): HandoffProviderLookup {
        val appContext = context ?: return HandoffProviderLookup.NotFound
        val authority = attachmentHandoffAuthority(appContext)
        val allowedRoot = allowedRootOverride ?: attachmentHandoffAccountsRoot(appContext)
        return registryOverride.resolveForProvider(authority, uri, allowedRoot)
    }

    internal companion object {
        @Volatile
        internal var registryOverride: AttachmentHandoffRegistry = AttachmentHandoffRegistry.shared

        @Volatile
        internal var allowedRootOverride: File? = null
    }
}

/** Matches a verified MIME type against an exact, wildcard-subtype, or catch-all MIME filter. */
private fun mimeMatchesFilter(
    actualMime: String,
    filter: String,
): Boolean {
    val normalizedActual = actualMime.substringBefore(';').trim().lowercase(Locale.ROOT)
    val normalizedFilter = filter.substringBefore(';').trim().lowercase(Locale.ROOT)
    if (normalizedFilter == "*/*" || normalizedFilter == normalizedActual) return true
    if (normalizedFilter.endsWith("/*")) {
        val family = normalizedFilter.substringBefore('/')
        return family.isNotEmpty() && normalizedActual.startsWith("$family/")
    }
    return false
}
