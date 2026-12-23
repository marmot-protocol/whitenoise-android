package dev.ipf.whitenoise.android.media

import android.content.Context
import java.io.IOException

internal const val SHARED_MEDIA_MESSAGE_INDEX = "shared_media_message_index"
internal const val MESSAGE_TAG_DOMAIN = "msg"
internal const val CIPHERTEXT_TAG_DOMAIN = "sha256"
internal const val UNKNOWN_ATTACHMENT_INDEX = -1
private const val ENTRY_DELIMITER = "|"
private const val MIN_ENTRY_FIELD_COUNT = 3
private const val LEGACY_SLOT_FIELD_COUNT = 4
private const val MAX_ENTRY_FIELD_COUNT = 7
private const val ATTACHMENT_INDEX_FIELD = 3
private const val ACCOUNT_TAG_FIELD = 4
private const val GROUP_TAG_FIELD = 5
private const val SOURCE_MESSAGE_TAG_FIELD = 6
private val VALID_ENTRY_FIELD_COUNTS = setOf(MIN_ENTRY_FIELD_COUNT, LEGACY_SLOT_FIELD_COUNT, MAX_ENTRY_FIELD_COUNT)

/** Host provenance for an attachment copy; the display id and original slot are supplied by its staging caller. */
internal data class SharedMediaOwnership(
    val accountRef: String,
    val groupIdHex: String,
    val sourceMessageIdHex: String,
)

/** Durable ownership of a staged FileProvider copy; identifiers are installation-local tags. */
internal data class TrackedSharedMediaEntry(
    val fileName: String,
    val messageTag: String,
    val ciphertextTag: String,
    val attachmentIndex: Int = UNKNOWN_ATTACHMENT_INDEX,
    val accountTag: String = "",
    val groupTag: String = "",
    val sourceMessageTag: String = "",
) {
    /** Encodes ownership alongside the original display identity, retaining compatibility with older entries. */
    fun encode(): String {
        require(isSafeSharedFileName(fileName)) { "unsafe shared media filename" }
        val fields =
            listOf(
                fileName,
                messageTag,
                ciphertextTag,
                attachmentIndex.toString(),
                accountTag,
                groupTag,
                sourceMessageTag,
            )
        require(fields.none { it.contains(ENTRY_DELIMITER) }) { "shared media index field contains delimiter" }
        return fields.joinToString(ENTRY_DELIMITER)
    }
}

/** Reads the complete durable index, refusing corrupt ownership rather than acknowledging incomplete cleanup. */
internal fun readTrackedEntries(context: Context): List<TrackedSharedMediaEntry> {
    val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
    val raw = preferences.getStringSet(SHARED_MEDIA_MESSAGE_INDEX, emptySet()).orEmpty()
    return raw.map { decodeEntry(it) ?: throw IOException("invalid shared media ownership entry") }
}

/** Commits index mutations synchronously before their caller can acknowledge removal. */
internal fun writeTrackedEntries(
    context: Context,
    entries: List<TrackedSharedMediaEntry>,
): Boolean {
    val preferences = context.getSharedPreferences(WIPE_PREFERENCES, Context.MODE_PRIVATE)
    val encoded = entries.mapTo(HashSet()) { it.encode() }
    return preferences.edit().putStringSet(SHARED_MEDIA_MESSAGE_INDEX, encoded).commit()
}

/** Decodes legacy records and the account/group/source ownership extension. */
private fun decodeEntry(raw: String): TrackedSharedMediaEntry? {
    val parts = raw.split(ENTRY_DELIMITER)
    if (parts.size !in VALID_ENTRY_FIELD_COUNTS || !isSafeSharedFileName(parts[0])) return null
    val index = parts.getOrNull(ATTACHMENT_INDEX_FIELD)?.toIntOrNull() ?: UNKNOWN_ATTACHMENT_INDEX
    return TrackedSharedMediaEntry(
        fileName = parts[0],
        messageTag = parts[1],
        ciphertextTag = parts[2],
        attachmentIndex = index,
        accountTag = parts.getOrNull(ACCOUNT_TAG_FIELD).orEmpty(),
        groupTag = parts.getOrNull(GROUP_TAG_FIELD).orEmpty(),
        sourceMessageTag = parts.getOrNull(SOURCE_MESSAGE_TAG_FIELD).orEmpty(),
    )
}

/** Rejects empty, delimiter-containing, NUL, or path-traversal filenames before joining under shared storage. */
internal fun isSafeSharedFileName(name: String): Boolean {
    val relative = name == "." || name == ".."
    return name.isNotEmpty() &&
        !name.contains('/') &&
        !name.contains(ENTRY_DELIMITER) &&
        !name.contains('\u0000') &&
        !relative
}
