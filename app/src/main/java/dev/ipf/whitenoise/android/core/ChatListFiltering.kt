package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import java.util.Locale

internal fun localeInvariantFold(value: String): String = value.lowercase(Locale.ROOT)

/**
 * Deliberately narrower than `ChatListItem.removedFromGroup`, which answers
 * "is the row inert" for badge suppression. Only the engine's authoritative
 * `selfMembership` counts here, so a voluntary exit, an in-flight leave, a
 * disband, or a roster that hasn't loaded self yet never reads as an eviction —
 * an eviction is the one membership change the user gets no other signal for.
 */
internal fun chatListItemEvicted(item: ChatListItem): Boolean =
    item.group.selfMembership == SelfMembershipFfi.REMOVED ||
        item.projection?.selfMembership == SelfMembershipFfi.REMOVED

// At least as long as the truncated id prefix shown in group details, so a
// copied prefix matches while short hex-looking words ("cafe") stay plain text.
internal const val GROUP_ID_SEARCH_MIN_LENGTH = 8

internal fun looksLikeGroupIdNeedle(ciNeedle: String): Boolean =
    ciNeedle.length >= GROUP_ID_SEARCH_MIN_LENGTH && ciNeedle.all { it in '0'..'9' || it in 'a'..'f' }

internal fun canonicalChatListGroupId(groupIdHex: String): String = localeInvariantFold(groupIdHex.trim())

internal data class ChatListSearchCandidate<T>(
    val value: T,
    val groupIdHex: String,
    val nostrGroupIdHex: String,
    val displayTitle: String,
    val previewText: String,
    val description: String,
)

/**
 * The chat rows a search shows: identifier, title and metadata matches in that order. Matching messages are not
 * chat rows; they are paged separately as message results (#1944).
 */
internal data class ChatListSearchSections<T>(
    val groups: List<T>,
) {
    /** The rows in display order. */
    fun orderedItems(): List<T> = groups
}

private enum class ChatListSynchronousSearchMatch {
    IDENTIFIER,
    TITLE,
    METADATA,
    NONE,
}

private val ChatListSynchronousSearchMatch.priority: Int
    get() =
        when (this) {
            ChatListSynchronousSearchMatch.IDENTIFIER -> 4
            ChatListSynchronousSearchMatch.TITLE -> 3
            ChatListSynchronousSearchMatch.METADATA -> 2
            ChatListSynchronousSearchMatch.NONE -> 0
        }

@Suppress("ReturnCount") // Ordered guard clauses avoid computing lower-priority matches after a hit.
private fun <T> ChatListSearchCandidate<T>.synchronousMatch(ciNeedle: String): ChatListSynchronousSearchMatch {
    if (
        looksLikeGroupIdNeedle(ciNeedle) &&
        (
            canonicalChatListGroupId(groupIdHex).contains(ciNeedle) ||
                canonicalChatListGroupId(nostrGroupIdHex).contains(ciNeedle)
        )
    ) {
        return ChatListSynchronousSearchMatch.IDENTIFIER
    }
    if (localeInvariantFold(displayTitle).contains(ciNeedle)) return ChatListSynchronousSearchMatch.TITLE
    if (localeInvariantFold(previewText).contains(ciNeedle)) return ChatListSynchronousSearchMatch.METADATA
    if (localeInvariantFold(description).contains(ciNeedle)) return ChatListSynchronousSearchMatch.METADATA
    return ChatListSynchronousSearchMatch.NONE
}

/**
 * Classifies candidates by identifier, title or metadata match, the strongest winning per canonical id. With
 * [messageOnly] — a sender, date or content filter, which only messages can satisfy — only a copied group
 * identifier still lists its chat.
 */
internal fun <T> projectChatListSearchCandidates(
    candidates: List<ChatListSearchCandidate<T>>,
    rawQuery: String,
    folderChatIds: Set<String>? = null,
    messageOnly: Boolean = false,
): ChatListSearchSections<T> {
    val ciNeedle = localeInvariantFold(rawQuery.trim())
    val canonicalFolderIds = folderChatIds?.mapTo(mutableSetOf(), ::canonicalChatListGroupId)
    val classifiedById = linkedMapOf<String, Pair<T, ChatListSynchronousSearchMatch>>()

    candidates.forEach { candidate ->
        val canonicalId = canonicalChatListGroupId(candidate.groupIdHex)
        if (canonicalFolderIds != null && canonicalId !in canonicalFolderIds) return@forEach
        val synchronousMatch =
            if (ciNeedle.isEmpty()) ChatListSynchronousSearchMatch.METADATA else candidate.synchronousMatch(ciNeedle)
        val match =
            when {
                synchronousMatch == ChatListSynchronousSearchMatch.IDENTIFIER -> synchronousMatch
                messageOnly -> ChatListSynchronousSearchMatch.NONE
                else -> synchronousMatch
            }
        val previous = classifiedById[canonicalId]
        if (previous == null || match.priority > previous.second.priority) {
            classifiedById[canonicalId] = candidate.value to match
        }
    }
    return ChatListSearchSections(
        groups =
            classifiedById.values
                .filter { it.second == ChatListSynchronousSearchMatch.IDENTIFIER }
                .map(Pair<T, ChatListSynchronousSearchMatch>::first) +
                classifiedById.values
                    .filter { it.second == ChatListSynchronousSearchMatch.TITLE }
                    .map(Pair<T, ChatListSynchronousSearchMatch>::first) +
                classifiedById.values
                    .filter { it.second == ChatListSynchronousSearchMatch.METADATA }
                    .map(Pair<T, ChatListSynchronousSearchMatch>::first),
    )
}

/**
 * Projects the chat list into the search sections, applying the folder scope and the message-only rule. The last
 * message matches in the row's own language: [messageCopy] names placeholders such as a photo, a poll or a deleted
 * message, and a chat without messages has no preview text to match.
 */
internal fun projectChatListSearchSections(
    source: List<ChatListItem>,
    rawQuery: String,
    appState: WhiteNoiseAppState,
    titleCopy: GroupTitleCopy,
    messageCopy: MessageTextCopy,
    folderChatIds: Set<String>? = null,
    // The prototype hides plain chat rows while a sender / date / content
    // filter is active: the matching messages are listed as message results.
    messageOnly: Boolean = false,
): ChatListSearchSections<ChatListItem> {
    if (rawQuery.trim().isEmpty() && !messageOnly) {
        val canonicalFolderIds = folderChatIds?.mapTo(mutableSetOf(), ::canonicalChatListGroupId)
        val folderItems =
            if (canonicalFolderIds == null) {
                source
            } else {
                source.filter { canonicalChatListGroupId(it.group.groupIdHex) in canonicalFolderIds }
            }
        return ChatListSearchSections(groups = folderItems)
    }

    return projectChatListSearchCandidates(
        candidates =
            source.map { item ->
                ChatListSearchCandidate(
                    value = item,
                    groupIdHex = item.group.groupIdHex,
                    nostrGroupIdHex = item.group.nostrGroupIdHex,
                    displayTitle = chatListItemDisplayTitle(item, appState, titleCopy),
                    previewText = item.projectedPreviewText(copy = messageCopy, empty = ""),
                    description = item.group.description,
                )
            },
        rawQuery = rawQuery,
        folderChatIds = folderChatIds,
        messageOnly = messageOnly,
    )
}

/** The chat rows a search and folder scope leave visible, in display order. */
internal fun applyChatListSearchAndFilter(
    source: List<ChatListItem>,
    rawQuery: String,
    appState: WhiteNoiseAppState,
    titleCopy: GroupTitleCopy,
    messageCopy: MessageTextCopy,
    // Non-null when a folder chip is selected: the effective chat ids
    // (lowercased, manual plus rule matches) that folder contains. Every
    // folder — seeded defaults included — filters through this one path.
    folderChatIds: Set<String>? = null,
): List<ChatListItem> =
    projectChatListSearchSections(
        source = source,
        rawQuery = rawQuery,
        appState = appState,
        titleCopy = titleCopy,
        messageCopy = messageCopy,
        folderChatIds = folderChatIds,
    ).orderedItems()
