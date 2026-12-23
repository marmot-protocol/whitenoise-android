package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ChatListMessageSearch
import dev.ipf.whitenoise.android.core.MessageSearchConstraints
import dev.ipf.whitenoise.android.core.searchTextContains
import dev.ipf.whitenoise.android.media.attachmentLabel
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.state.MDK_ANY_ATTACHMENT
import dev.ipf.whitenoise.android.state.isRetentionExpiredForSearch
import dev.ipf.whitenoise.android.state.messageSearchSnippet
import dev.ipf.whitenoise.android.state.nativeSenderFilter
import dev.ipf.whitenoise.android.state.retentionDeadlineForSearch
import dev.ipf.whitenoise.android.state.searchPage
import dev.ipf.whitenoise.android.state.searchableAttachments
import dev.ipf.whitenoise.android.state.searchableTimelineRecord
import dev.ipf.whitenoise.android.ui.markdownDocumentProfileReferenceBech32s
import java.util.Locale

private const val MILLIS_PER_SECOND = 1_000L

/** MDK's attachment-type codes on `TimelineMessageQueryFfi.attachmentType`. */
private const val MDK_ATTACHMENT_ANY = 0u
private const val MDK_ATTACHMENT_AUDIO = 3u
private const val MDK_ATTACHMENT_FILE = 4u

/** The largest chat scope read chat by chat; larger scopes use one account-wide query narrowed on the host. */
internal const val GLOBAL_SEARCH_FAN_OUT_MAX_CHATS = 10

/**
 * MDK pages through plaintext matches and, for typed searches, attachment candidates whose names [admit] checks.
 * The typed pages share sender, time and content constraints. [groups] is null for every chat and holds the
 * scoped chats' original IDs otherwise. An empty set matches nothing. A small scope of two to
 * [GLOBAL_SEARCH_FAN_OUT_MAX_CHATS] chats is read chat by chat ([fanOutGroups]) and merged, so a few scoped chats
 * are never buried under newer matches elsewhere in the account.
 */
internal data class GlobalSearchResultsQuery(
    val needle: String,
    val groups: Set<String>? = null,
    val constraints: MessageSearchConstraints? = null,
) {
    private val canonicalGroups: Set<String>? = groups?.mapTo(mutableSetOf()) { it.lowercase(Locale.ROOT) }
    private val mdkNeedle: String = needle.trim().lowercase(Locale.ROOT)

    // A copied destination can differ from the stored text (bare www, default ports, or IDN hosts).
    private val urlNeedle =
        mdkNeedle.startsWith("https://") || mdkNeedle.startsWith("http://") || mdkNeedle.startsWith("www.")
    private val urlFragment = ('.' in mdkNeedle && '/' in mdkNeedle) || "xn--" in mdkNeedle
    private val linksFilter = GlobalSearchContentKind.LINKS in constraints?.contentKinds.orEmpty()
    private val searchesCanonicalLinks =
        mdkNeedle.isNotEmpty() && (urlNeedle || urlFragment || linksFilter)

    /** A literal body read plus an attachment-name read is enough for ordinary text queries. */
    val searchesAttachmentNames: Boolean get() = mdkNeedle.isNotEmpty() && !searchesCanonicalLinks

    /** The scoped chats read one by one and merged, or null when one query covers the scope. */
    val fanOutGroups: List<String>? = groups?.sorted()?.takeIf { it.size in 2..GLOBAL_SEARCH_FAN_OUT_MAX_CHATS }

    /** Whether [groupIdHex] is inside this query's chat scope; every chat is when no scope is set. */
    fun coversGroup(groupIdHex: String): Boolean {
        val scope = canonicalGroups ?: return true
        return groupIdHex.lowercase(Locale.ROOT) in scope
    }

    /** True when no message can match, so the list shows its empty state without a native read. */
    val matchesNothing: Boolean get() = groups?.isEmpty() == true

    /**
     * The typed MDK page from [cursor], at most [limit] rows, in [groupIdHex] when given. One scoped chat is
     * searched directly; a large scope is searched account-wide and narrowed by [admit].
     */
    fun toFfi(
        cursor: GlobalSearchCursor?,
        limit: UInt,
        groupIdHex: String? = groups?.singleOrNull(),
        filenameCandidates: Boolean = false,
    ): TimelineMessageQueryFfi {
        val bounds = constraints?.dateBounds
        val attachmentType = mdkAttachmentType(constraints?.contentKinds.orEmpty())
        val candidateType =
            if (filenameCandidates && attachmentType == MDK_ATTACHMENT_ANY) MDK_ANY_ATTACHMENT else attachmentType
        return TimelineMessageQueryFfi.searchPage(
            groupIdHex = groupIdHex,
            search = needle.takeIf { searchesAttachmentNames && !filenameCandidates },
            sender = nativeSenderFilter(constraints?.senderIds),
            since = bounds?.let { ceilSeconds(it.startEpochMillisInclusive) },
            until = bounds?.let { ceilSeconds(it.endEpochMillisExclusive) },
            attachmentType = candidateType,
            cursor = cursor?.let { Triple(it.timelineAt, it.messageIdHex, it.groupIdHex) },
            limit = limit,
        )
    }

    /**
     * The result row for one MDK record, or null when it must not show: outside the scoped chats, hidden on this
     * device, past its disappearing deadline, not user-authored text (reactions, deletions, system JSON), deleted,
     * invalidated on a losing branch the group never accepted, or failing a filter MDK could only approximate.
     * The same predicate applies to records from either native page and from live projection updates. A chat whose
     * [hiddenIds] answer is null, because its "Delete for me" list cannot be read, admits nothing (#5909).
     */
    fun admit(
        record: TimelineMessageRecordFfi,
        hiddenIds: (groupIdHex: String) -> Set<String>?,
        nowMillis: Long,
    ): GlobalSearchResult? {
        val inScope = coversGroup(record.groupIdHex)
        val media = searchableAttachments(record)
        val searchable = searchableTimelineRecord(record, media)
        val eligible = inScope && ChatListMessageSearch.isEligibleMatch(searchable, mdkNeedle, constraints)
        val visible =
            eligible &&
                !isRetentionExpiredForSearch(record, nowMillis) &&
                hiddenIds(record.groupIdHex)?.none { it.equals(record.messageIdHex, ignoreCase = true) } == true
        if (!visible) return null
        val mentionBech32s =
            record.contentTokens
                .takeIf { tokens -> tokens.blocks.isNotEmpty() }
                ?.let { tokens ->
                    markdownDocumentProfileReferenceBech32s(tokens)
                        .map { bech32 -> bech32.lowercase(Locale.ROOT) }
                        .toSet()
                }
        // A match past the snippet window still gets a leading snippet.
        val snippet =
            messageSearchSnippet(searchable, needle, allowedMentionBech32s = mentionBech32s)
                ?: ChatListMessageSearch.buildFilteredSnippet(searchable.plaintext, searchable.mediaLabels)
        return snippet?.let {
            GlobalSearchResult(
                groupIdHex = record.groupIdHex,
                messageIdHex = record.messageIdHex,
                senderIdHex = record.sender,
                timelineAt = record.timelineAt,
                snippet = it,
                attachment = globalSearchResultAttachment(media, mdkNeedle),
                expiresAt = retentionDeadlineForSearch(record),
                mentionBech32s = mentionBech32s,
            )
        }
    }
}

/**
 * Builds the results query from the search screen's state. [scopedChatIds] is null when no chat, folder or
 * chat-type filter is set, the same scope rule the attachment library uses.
 */
internal fun globalSearchResultsQuery(
    rawQuery: String,
    constraints: MessageSearchConstraints?,
    scopedChatIds: Collection<String>?,
): GlobalSearchResultsQuery =
    GlobalSearchResultsQuery(
        needle = rawQuery.trim(),
        groups = scopedChatIds?.toSet(),
        constraints = constraints?.takeIf { it.isActive },
    )

/**
 * The one mode rule of global search (#1944). Any nonblank text query, and any sender, date or content filter,
 * shows paginated message results under the chat-name matches. A query shaped like an npub or NIP-05 address
 * shows its identifier result above them as well, since the same text can appear in messages. Attachment-only
 * content filters show the Files & media library instead, and folder, chat-type or chat filters alone keep the
 * compact chat list.
 */
internal fun globalSearchShowsMessageResults(
    searchActive: Boolean,
    browsingAttachments: Boolean,
    query: String,
    messageFiltersActive: Boolean,
): Boolean = searchActive && !browsingAttachments && (messageFiltersActive || query.isNotBlank())

/** The cursor of one MDK record, in MDK's account-search order. */
internal fun TimelineMessageRecordFfi.globalSearchCursor(): GlobalSearchCursor =
    GlobalSearchCursor(timelineAt = timelineAt, messageIdHex = messageIdHex, groupIdHex = groupIdHex)

/** The first unix second at or after [millis], so `seconds * 1000 >= millis` exactly matches the bound. */
private fun ceilSeconds(millis: Long): ULong {
    val seconds = Math.floorDiv(millis + MILLIS_PER_SECOND - 1, MILLIS_PER_SECOND)
    return seconds.coerceAtLeast(0L).toULong()
}

/**
 * MDK's attachment class for the selected content kinds. Text and link kinds need no attachment, so MDK is not
 * narrowed then; a single audio or file kind maps exactly, and any other attachment selection asks for any
 * attachment and leaves the exact kind to [GlobalSearchResultsQuery.admit].
 */
private fun mdkAttachmentType(kinds: Set<GlobalSearchContentKind>): UInt =
    when {
        kinds.isEmpty() || GlobalSearchContentKind.TEXT in kinds || GlobalSearchContentKind.LINKS in kinds ->
            MDK_ATTACHMENT_ANY
        kinds == setOf(GlobalSearchContentKind.VOICE_AUDIO) -> MDK_ATTACHMENT_AUDIO
        kinds == setOf(GlobalSearchContentKind.FILES_DOCUMENTS) -> MDK_ATTACHMENT_FILE
        else -> MDK_ANY_ATTACHMENT
    }

/**
 * Name the attachment that matched the query, or the first accepted attachment for a body or filter-only match.
 */
private fun globalSearchResultAttachment(
    references: List<MediaAttachmentReferenceFfi>,
    lowerNeedle: String,
): GlobalSearchResultAttachment? {
    val reference =
        references.firstOrNull { searchTextContains(it.attachmentLabel, lowerNeedle) }
            ?: references.firstOrNull()
            ?: return null
    val type = reference.mediaType
    val kind =
        when {
            type.startsWith("image/", ignoreCase = true) -> GlobalSearchResultAttachmentKind.IMAGE
            type.startsWith("video/", ignoreCase = true) -> GlobalSearchResultAttachmentKind.VIDEO
            type.startsWith("audio/", ignoreCase = true) -> GlobalSearchResultAttachmentKind.AUDIO
            else -> GlobalSearchResultAttachmentKind.FILE
        }
    return GlobalSearchResultAttachment(kind, reference.attachmentLabel, references.size)
}

internal const val CHAT_LIST_SEARCH_GROUPS_HEADER_KEY = "chat-list-search-groups-header"
internal const val CHAT_LIST_SEARCH_MESSAGES_HEADER_KEY = "chat-list-search-messages-header"
internal const val CHAT_LIST_SEARCH_GROUPS_HEADER_TAG = CHAT_LIST_SEARCH_GROUPS_HEADER_KEY
internal const val CHAT_LIST_SEARCH_MESSAGES_HEADER_TAG = CHAT_LIST_SEARCH_MESSAGES_HEADER_KEY
internal const val CHAT_LIST_SEARCH_HEADER_CONTENT_TYPE = "search-section-header"

// Debounce before global message results read their first MDK page (#1944). Sits inside the existing
// 250–300 ms chat-list input debounce band so a fast typist doesn't trigger a query per keystroke.
internal const val CHAT_LIST_SEARCH_DEBOUNCE_MS: Long = 275L
