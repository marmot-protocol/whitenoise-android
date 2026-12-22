package dev.ipf.whitenoise.android.core

import java.util.Locale

/**
 * Hydrated account-wide MDK facts used by Smart Folder matching.
 *
 * A `null` set means the query has not hydrated yet or failed for the active account/runtime, so
 * absence cannot be proven (`FolderMode.NONE` remains `UNKNOWN` for pending sends). A non-null set
 * (including `emptySet()`) is authoritative for the bound account and runtime generation.
 */
internal data class SmartFolderAccountFacts(
    val pendingSendGroupIds: Set<String>? = null,
    val unreadMentionGroupIds: Set<String>? = null,
) {
    companion object {
        val UNKNOWN = SmartFolderAccountFacts()

        /** Normalizes raw hex group IDs into the folded lowercase form used by `ChatListItem.foldedId`. */
        fun of(
            pendingSends: Iterable<String>? = null,
            unreadMentions: Iterable<String>? = null,
        ): SmartFolderAccountFacts =
            SmartFolderAccountFacts(
                pendingSendGroupIds = pendingSends?.normalizeGroupIds(),
                unreadMentionGroupIds = unreadMentions?.normalizeGroupIds(),
            )

        /** Trims and lowercases non-blank group IDs for canonical lookup. */
        private fun Iterable<String>.normalizeGroupIds(): Set<String> =
            mapNotNullTo(HashSet()) { raw ->
                raw.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty)
            }
    }
}
