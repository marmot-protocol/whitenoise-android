package dev.ipf.whitenoise.android.notifications

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import dev.ipf.whitenoise.android.PushWakeRecoveryStart
import java.io.FileNotFoundException

/**
 * Public, bundled audio only; no files, account data, grants or caller-controlled paths.
 *
 * Any app can ask this provider, and a request may be all that started the process, so every operation implemented
 * here reports itself to [PushWakeRecoveryStart] before it answers or refuses.
 */
class NotificationToneProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    /** Keeps a URI that names a bundled tone, and drops any other. */
    override fun canonicalize(uri: Uri): Uri? {
        PushWakeRecoveryStart.providerAsked()
        return tone(uri)?.let { uri }
    }

    /** A canonical tone URI is already the one this provider serves. */
    override fun uncanonicalize(uri: Uri): Uri? = canonicalize(uri)

    /** Reports the audio type of a bundled tone, and nothing for any other URI. */
    override fun getType(uri: Uri): String? {
        PushWakeRecoveryStart.providerAsked()
        return tone(uri)?.let { NotificationTone.mimeType }
    }

    /** Opens the current bundled audio for a named or legacy tone URI in read-only mode. */
    override fun openAssetFile(
        uri: Uri,
        mode: String,
    ): AssetFileDescriptor {
        PushWakeRecoveryStart.providerAsked()
        val tone =
            (if (mode == "r") tone(uri) else null)
                ?: throw FileNotFoundException(
                    if (mode == "r") "Unknown notification tone" else "Read-only notification tone",
                )
        return requireNotNull(context).resources.openRawResourceFd(tone.audio)
            ?: throw FileNotFoundException("Unavailable notification tone")
    }

    /** Describes a bundled tone by name, title and size, and answers nothing for any other URI. */
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        PushWakeRecoveryStart.providerAsked()
        val tone = tone(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val size = openAssetFile(uri, "r").use { it.length }
        return MatrixCursor(columns).apply {
            addRow(
                columns.map {
                    when (it) {
                        OpenableColumns.DISPLAY_NAME -> tone.filename
                        android.provider.MediaStore.Audio.Media.TITLE -> requireNotNull(context).getString(tone.title)
                        OpenableColumns.SIZE -> size
                        else -> null
                    }
                },
            )
        }
    }

    private fun tone(uri: Uri): NotificationTone? = NotificationTone.resolve(requireNotNull(context), uri)

    /** Refused: the tones are read only. */
    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = refuseWrite()

    /** Refused: the tones are read only. */
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = refuseWrite()

    /** Refused: the tones are read only. */
    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = refuseWrite()

    /** A refused write is still a request that may have started the process, so it reports before it throws. */
    private fun refuseWrite(): Nothing {
        PushWakeRecoveryStart.providerAsked()
        throw UnsupportedOperationException("Read only")
    }
}
