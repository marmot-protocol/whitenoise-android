package dev.ipf.whitenoise.android

import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider

/**
 * The app's file provider, unchanged in what it serves. A URI grant lets another app ask it after this process has
 * died, and that request starts the process and creates nothing in it, so every operation the library provider
 * implements reports itself to [PushWakeRecoveryStart] before the library answers or refuses.
 */
class WhiteNoiseFileProvider : FileProvider() {
    /** Reports the request, then answers as the library provider does. */
    @Suppress("MissingUseCall") // The caller owns the cursor, as with the library provider's own answer.
    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor {
        PushWakeRecoveryStart.providerAsked()
        return super.query(uri, projection, selection, selectionArgs, sortOrder)
    }

    /** Reports the request, then answers as the library provider does. */
    override fun getType(uri: Uri): String? {
        PushWakeRecoveryStart.providerAsked()
        return super.getType(uri)
    }

    /** Reports the request of a caller with no grant, then answers as the library provider does. */
    override fun getTypeAnonymous(uri: Uri): String? {
        PushWakeRecoveryStart.providerAsked()
        return super.getTypeAnonymous(uri)
    }

    /** Reports the request, then opens the file as the library provider does. */
    @Suppress("MissingUseCall") // The caller owns the descriptor, as with the library provider's own answer.
    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor? {
        PushWakeRecoveryStart.providerAsked()
        return super.openFile(uri, mode)
    }

    /**
     * Reports the request, then lets the library provider refuse it. The platform may pass no values, which the
     * library's signature does not allow for, so the refusal is asked for with empty ones.
     */
    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? {
        PushWakeRecoveryStart.providerAsked()
        return super.insert(uri, values ?: ContentValues())
    }

    /** Reports the request, then lets the library provider refuse it, with or without values as for [insert]. */
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int {
        PushWakeRecoveryStart.providerAsked()
        return super.update(uri, values ?: ContentValues(), selection, selectionArgs)
    }

    /** Reports the request, then deletes as the library provider does for a caller with a write grant. */
    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int {
        PushWakeRecoveryStart.providerAsked()
        return super.delete(uri, selection, selectionArgs)
    }
}
