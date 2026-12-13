@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.ipf.whitenoise.android.core.CONTACTS_FILE_MAX_BYTES
import dev.ipf.whitenoise.android.core.ContactsFileCodec
import dev.ipf.whitenoise.android.core.ContactsFileParseResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.charset.StandardCharsets

internal sealed interface ContactsUriReadResult {
    data class Parsed(
        val parsed: ContactsFileParseResult.Parsed,
    ) : ContactsUriReadResult

    data object TooLarge : ContactsUriReadResult

    data object Invalid : ContactsUriReadResult

    data object Unreadable : ContactsUriReadResult
}

internal suspend fun writeContactsUtf8Document(
    context: Context,
    uri: Uri,
    payload: String,
) {
    withContext(Dispatchers.IO) {
        val written =
            context.contentResolver.openOutputStream(uri, "wt")?.use { stream ->
                stream.write(payload.toByteArray(StandardCharsets.UTF_8))
                stream.flush()
                true
            } ?: false
        if (!written) throw IOException("Could not open contacts export destination")
    }
}

@Suppress("TooGenericExceptionCaught")
internal fun readAndParseContactsUri(
    context: Context,
    uri: Uri,
): ContactsUriReadResult {
    val reportedSize = queryOpenableSizeBytes(context, uri)
    return if (reportedSize != null && reportedSize > CONTACTS_FILE_MAX_BYTES) {
        ContactsUriReadResult.TooLarge
    } else {
        readStreamAndParse(context, uri)
    }
}

@Suppress("TooGenericExceptionCaught")
private fun readStreamAndParse(
    context: Context,
    uri: Uri,
): ContactsUriReadResult =
    try {
        var opened = false
        val bytes =
            context.contentResolver.openInputStream(uri)?.use { stream ->
                opened = true
                ContactsFileCodec.readBoundedBytes(stream, CONTACTS_FILE_MAX_BYTES)
            }
        when {
            !opened -> ContactsUriReadResult.Unreadable
            bytes == null -> ContactsUriReadResult.TooLarge
            else ->
                when (val parsed = ContactsFileCodec.parse(bytes)) {
                    is ContactsFileParseResult.Parsed -> ContactsUriReadResult.Parsed(parsed)
                    ContactsFileParseResult.FileTooLarge -> ContactsUriReadResult.TooLarge
                    ContactsFileParseResult.InvalidFormat -> ContactsUriReadResult.Invalid
                }
        }
    } catch (_: Exception) {
        ContactsUriReadResult.Unreadable
    }

@Suppress("TooGenericExceptionCaught")
private fun queryOpenableSizeBytes(
    context: Context,
    uri: Uri,
): Long? =
    try {
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else null
            }
    } catch (_: Exception) {
        null
    }
