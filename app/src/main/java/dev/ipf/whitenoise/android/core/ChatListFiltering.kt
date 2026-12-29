package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatMemberNameCached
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

/** The trimmed, case-folded form of a group ID, so two spellings of one ID name the same chat. */
internal fun canonicalChatListGroupId(groupIdHex: String): String = localeInvariantFold(groupIdHex.trim())

internal data class ChatListSearchCandidate<T>(
    val value: T,
    val groupIdHex: String,
    val nostrGroupIdHex: String,
    val displayTitle: String,
    val previewText: String,
    val description: String,
) {
    // Folded once per candidate, on the first query that compares it, and reused by every later query. Two queries of
    // the account-wide search can overlap on background threads, so either may publish the same folded text.
    val foldedGroupId: String by lazy(LazyThreadSafetyMode.PUBLICATION) { canonicalChatListGroupId(groupIdHex) }
    val foldedNostrGroupId: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        canonicalChatListGroupId(nostrGroupIdHex)
    }
    val foldedTitle: String by lazy(LazyThreadSafetyMode.PUBLICATION) { localeInvariantFold(displayTitle) }
    val foldedPreview: String by lazy(LazyThreadSafetyMode.PUBLICATION) { localeInvariantFold(previewText) }
    val foldedDescription: String by lazy(LazyThreadSafetyMode.PUBLICATION) { localeInvariantFold(description) }
}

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

/** How this chat matches the folded [ciNeedle] by its own text: a copied group ID first, then title, then the rest. */
@Suppress("ReturnCount") // Ordered guard clauses avoid computing lower-priority matches after a hit.
private fun <T> ChatListSearchCandidate<T>.synchronousMatch(ciNeedle: String): ChatListSynchronousSearchMatch {
    if (
        looksLikeGroupIdNeedle(ciNeedle) &&
        (foldedGroupId.contains(ciNeedle) || foldedNostrGroupId.contains(ciNeedle))
    ) {
        return ChatListSynchronousSearchMatch.IDENTIFIER
    }
    if (foldedTitle.contains(ciNeedle)) return ChatListSynchronousSearchMatch.TITLE
    if (foldedPreview.contains(ciNeedle)) return ChatListSynchronousSearchMatch.METADATA
    if (foldedDescription.contains(ciNeedle)) return ChatListSynchronousSearchMatch.METADATA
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
        val canonicalId = candidate.foldedGroupId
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
): ChatListSearchSections<ChatListItem> =
    projectChatListSearchSections(
        index = ChatListSearchIndex({ source }, appState, titleCopy, messageCopy),
        rawQuery = rawQuery,
        folderChatIds = folderChatIds,
        messageOnly = messageOnly,
    )

/**
 * The chats one search looks through and the text a query compares for each: its shown title, last message and
 * description. Preparing that text costs far more than matching a query, so a caller keeps the index while the user
 * types and replaces it when the chats, profiles or language change. An empty query never asks for the text.
 *
 * A chat named after a person whose name is not known yet keeps a stand-in title. Each query asks for such names again,
 * within the profile cooldown, and a name that arrives changes the profiles and so replaces the index.
 */
internal class ChatListSearchIndex(
    chats: () -> List<ChatListItem>,
    private val appState: WhiteNoiseAppState,
    private val titleCopy: GroupTitleCopy,
    private val messageCopy: MessageTextCopy,
) {
    val source: List<ChatListItem> by lazy(initializer = chats)

    /** The people whose name a title needs but nothing knows yet. */
    private val unnamed = mutableSetOf<String>()

    private val prepared: List<ChatListSearchCandidate<ChatListItem>> by lazy {
        source.map { item ->
            ChatListSearchCandidate(
                value = item,
                groupIdHex = item.group.groupIdHex,
                nostrGroupIdHex = item.group.nostrGroupIdHex,
                displayTitle = chatListItemTitle(item, appState::contactNickname, ::memberTitle, titleCopy),
                previewText = item.projectedPreviewText(copy = messageCopy, empty = ""),
                description = item.group.description,
            )
        }
    }

    /** The prepared chats for one more query, after asking again for the names still missing. */
    fun candidates(): List<ChatListSearchCandidate<ChatListItem>> {
        val chats = prepared
        unnamed.forEach(appState::chatMemberTitle)
        return chats
    }

    /** The name of [accountIdHex], or its stand-in when the name still has to be asked for again. */
    private fun memberTitle(accountIdHex: String): String {
        val name = appState.contactNickname(accountIdHex) ?: appState.profiles.chatMemberNameCached(accountIdHex)
        if (name == null) unnamed += accountIdHex
        return appState.chatMemberTitle(accountIdHex)
    }
}

/** Projects the chats of [index] into the search sections for one query. */
internal fun projectChatListSearchSections(
    index: ChatListSearchIndex,
    rawQuery: String,
    folderChatIds: Set<String>?,
    messageOnly: Boolean,
): ChatListSearchSections<ChatListItem> {
    if (rawQuery.trim().isEmpty()) {
        val canonicalFolderIds = folderChatIds?.mapTo(mutableSetOf(), ::canonicalChatListGroupId)
        val folderItems =
            when {
                // No chat matches a message filter without a query, so nothing needs its text.
                messageOnly -> emptyList()
                canonicalFolderIds == null -> index.source
                else -> index.source.filter { canonicalChatListGroupId(it.group.groupIdHex) in canonicalFolderIds }
            }
        return ChatListSearchSections(groups = folderItems)
    }

    return projectChatListSearchCandidates(
        candidates = index.candidates(),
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
