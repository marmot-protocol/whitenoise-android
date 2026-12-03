package dev.ipf.whitenoise.android.ui.common

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException

/** Removes a failed CREATE_DOCUMENT output, or truncates it when the provider does not support deletion. */
internal fun discardIncompleteCreatedDocument(
    resolver: ContentResolver,
    uri: Uri,
) {
    val deleted =
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: Exception) {
            false
        }
    if (!deleted) {
        val output =
            resolver.openOutputStream(uri, "wt")
                ?: throw IOException("Could not clear the incomplete export")
        output.close()
    }
}
