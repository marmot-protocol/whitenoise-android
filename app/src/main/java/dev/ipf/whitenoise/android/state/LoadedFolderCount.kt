package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.FolderTruth
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.smartFolderMatches

/** One folder's counts, as its Settings row and its chip show them. */
internal data class LoadedFolderCount(
    val chats: Int,
    val unread: Int,
    /** The folder may hold more chats than the loaded rows show (#6387). */
    val lowerBound: Boolean = false,
    /** A people rule still waits for the members of a loaded chat. */
    val pending: Boolean = false,
    /** Only the first page of the folder's loaded chats is counted yet, and it may hold others. */
    val firstPageOnly: Boolean = false,
)

/**
 * The loaded rows one round of folder counts reads: a folder's rule matches over [active] and [archived], and the
 * matches among [countedActive] and [countedArchived] are counted. Only the unread filter makes the two differ. The
 * lists compare by identity, since the controller publishes new ones whenever rows change.
 */
internal class LoadedFolderRows(
    val active: List<ChatListItem>,
    val archived: List<ChatListItem>,
    val accountIdHex: String?,
    val countedActive: List<ChatListItem> = active,
    val countedArchived: List<ChatListItem> = archived,
) {
    /** Whether the rules match other rows than the ones counted. */
    val filtered: Boolean get() = active !== countedActive || archived !== countedArchived

    /** Whether chats were added to the windows [rule] matches or counts since the [earlier] rows. */
    fun grewSince(
        earlier: LoadedFolderRows,
        rule: ChatFolderRule?,
    ): Boolean =
        if (rule?.smartFilter != null) {
            // Read the sizes without materializing the combined rows on the calling thread.
            active.size + archived.size > earlier.active.size + earlier.archived.size ||
                countedActive.size + countedArchived.size > earlier.countedActive.size + earlier.countedArchived.size
        } else {
            source(rule).size > earlier.source(rule).size || countedSource(rule).size > earlier.countedSource(rule).size
        }

    // Computed once per rows by the thread that counts them, however many folders ask.
    private val everyRow by lazy { allLoadedFolderChats(active, archived) }
    private val everyCountedRow by lazy {
        if (filtered) allLoadedFolderChats(countedActive, countedArchived) else everyRow
    }
    private val mutedActive by lazy { active.mutedFolderIds() }
    private val mutedArchived by lazy { archived.mutedFolderIds() }

    /** Whether a row in the legacy [rule]'s source is muted. */
    fun isMuted(
        rule: ChatFolderRule?,
        groupIdHex: String,
    ): Boolean = groupIdHex in if (rule?.archivedOnly == true) mutedArchived else mutedActive

    /** The rows [rule] is matched over, as [chatFolderSource] selects them. */
    fun source(rule: ChatFolderRule?): List<ChatListItem> =
        when {
            rule?.smartFilter != null -> everyRow
            else -> chatFolderSource(rule, active, archived)
        }

    /** The rows whose matches of [rule] are counted. */
    fun countedSource(rule: ChatFolderRule?): List<ChatListItem> =
        if (rule?.smartFilter != null) everyCountedRow else chatFolderSource(rule, countedActive, countedArchived)

    /** Whether [rule] matches and counts the same lists in [other], without walking their rows. */
    fun sameCountSources(
        other: LoadedFolderRows,
        rule: ChatFolderRule?,
    ): Boolean =
        if (rule?.smartFilter != null) {
            this == other
        } else {
            accountIdHex == other.accountIdHex &&
                source(rule) === other.source(rule) &&
                countedSource(rule) === other.countedSource(rule)
        }

    /**
     * These rows when neither the matched nor the counted ones exceed [limit], otherwise the first [limit] of each.
     * Archived chats take at most half of a page that the active ones could fill.
     */
    fun firstPage(limit: Int): LoadedFolderRows {
        if (active.size + archived.size <= limit && countedActive.size + countedArchived.size <= limit) return this
        val matched = firstPageOf(active, archived, limit)
        val counted = if (filtered) firstPageOf(countedActive, countedArchived, limit) else matched
        return LoadedFolderRows(matched.first, matched.second, accountIdHex, counted.first, counted.second)
    }

    /** Whether [rule] reads the same rows from [page], which [firstPage] cut from these, as from all of them. */
    fun sameSource(
        page: LoadedFolderRows,
        rule: ChatFolderRule?,
    ): Boolean =
        page === this ||
            rule?.smartFilter == null &&
            page.source(rule).size == source(rule).size &&
            page.countedSource(rule).size == countedSource(rule).size

    /** At most [limit] chats of both lists together, the first ones of each. */
    private fun firstPageOf(
        active: List<ChatListItem>,
        archived: List<ChatListItem>,
        limit: Int,
    ): Pair<List<ChatListItem>, List<ChatListItem>> {
        val archivedPage = minOf(archived.size, maxOf(limit / 2, limit - active.size))
        return active.take(limit - archivedPage) to archived.take(archivedPage)
    }

    /** Equal for the very same row lists of the same account. */
    override fun equals(other: Any?): Boolean {
        val rows = other as? LoadedFolderRows ?: return false
        return accountIdHex == rows.accountIdHex &&
            active === rows.active &&
            archived === rows.archived &&
            countedActive === rows.countedActive &&
            countedArchived === rows.countedArchived
    }

    /** Hashes the row lists' identities, consistent with [equals]. */
    override fun hashCode(): Int =
        listOf(active, archived, countedActive, countedArchived)
            .fold(accountIdHex.hashCode()) { hash, rows -> hash * 31 + System.identityHashCode(rows) }
}

/** IDs of muted rows in one side of the archive split. */
private fun List<ChatListItem>.mutedFolderIds(): Set<String> =
    mapNotNullTo(HashSet()) { row ->
        row.group.groupIdHex.takeIf { row.engineMuted() }
    }

/** What a title rule's matches depend on besides the rows: the title copy and the names' revision. */
internal data class LoadedFolderTitles(
    val copy: GroupTitleCopy,
    val revision: Any?,
)

/** Everything one folder's count depends on, captured on the main thread. Equal inputs have equal counts. */
internal data class LoadedFolderInput(
    val rows: LoadedFolderRows,
    val rule: ChatFolderRule?,
    val manualChatIds: Set<String>,
    val excludedChatIds: Set<String>,
    val accountFacts: SmartFolderAccountFacts,
    /** MarmotKit has no query for this folder, so its count may only be a lower bound. */
    val loadedRowsOnly: Boolean = false,
    val rowsMayMissChats: Boolean = false,
    /** The chat list itself had not loaded every chat yet, so later rows may be ones the account already had. */
    val listLoading: Boolean = false,
    /** Null unless the rule matches titles, so a renamed profile recounts only those folders. */
    val titles: LoadedFolderTitles? = null,
    /** MarmotKit's exact count, which needs no evaluation. */
    val native: LoadedFolderCount? = null,
) {
    /** Whether [other] counts the same sources and uses the same inputs to decide what belongs. */
    fun sameCountInputs(other: LoadedFolderInput): Boolean {
        if (this == other) return true
        return rows.sameCountSources(other.rows, rule) && copy(rows = other.rows) == other
    }

    /**
     * Whether the folder still asks for the same chats as in the [earlier] input: its rule, the chats added or left
     * out by hand, and what the account knows. Other names are not compared, since they arrive one by one on a start
     * and would make an empty folder flash each time.
     */
    fun asksForSameChats(earlier: LoadedFolderInput): Boolean =
        rule == earlier.rule &&
            manualChatIds == earlier.manualChatIds &&
            excludedChatIds == earlier.excludedChatIds &&
            accountFacts == earlier.accountFacts
}

/** Counts one folder: MarmotKit's exact answer when it has one, otherwise the loaded rows its rule matches. */
internal fun LoadedFolderInput.count(displayTitle: (ChatListItem) -> String): LoadedFolderCount {
    native?.let { return it }
    val source = rows.source(rule)
    val ids =
        chatFolderChatIds(
            items = source,
            manualChatIds = manualChatIds,
            excludedChatIds = excludedChatIds,
            rule = rule,
            activeAccountIdHex = rows.accountIdHex,
            isMuted = { groupIdHex -> rows.isMuted(rule, groupIdHex) },
            displayTitle = displayTitle,
            accountFacts = accountFacts,
        )
    val counted = rows.countedSource(rule)
    var chats = 0
    var unread = 0
    counted.forEach { item ->
        if (item.foldedId in ids) {
            chats++
            if (item.effectiveHasUnread(rows.accountIdHex)) unread++
        }
    }
    val placed = manualChatIds + excludedChatIds
    return LoadedFolderCount(
        chats = chats,
        unread = unread,
        lowerBound =
            loadedRowsOnly &&
                source.heldRowCountIsLowerBound(rowsMayMissChats, rule, placed, accountFacts, displayTitle),
        pending = memberBasedFolderPending(rule, counted),
    )
}

/**
 * Whether a held-row folder's count over these rows is only a lower bound: the held rows may still miss chats
 * ([rowsMayMissChats]), or [rule] cannot yet judge a held chat it could still add, one not [placed] in or out by
 * hand. That is a people rule waiting for the chat's members, or an automatic rule that evaluates the chat as unknown
 * with the evaluation that counts it, such as a direct chat whose counterpart is unresolved.
 */
internal fun List<ChatListItem>.heldRowCountIsLowerBound(
    rowsMayMissChats: Boolean,
    rule: ChatFolderRule?,
    placed: Set<String>,
    accountFacts: SmartFolderAccountFacts,
    displayTitle: (ChatListItem) -> String,
): Boolean {
    if (rowsMayMissChats) return true
    val undecided = filterNot { it.foldedId in placed }
    // An empty automatic rule is manual-only, so its unknown answers never hide a chat.
    val automatic =
        rule
            ?.smartFilter
            ?.let(SmartFolderCodec::decode)
            ?.takeIf { it.children.isNotEmpty() && SmartFolderCodec.valid(it) }
    return memberBasedFolderPending(rule, undecided) ||
        (
            automatic != null &&
                undecided.any { smartFolderMatches(automatic, it, accountFacts, displayTitle) == FolderTruth.UNKNOWN }
        )
}

/** An unresolved roster is not an authoritative empty member-rule answer. */
internal fun memberBasedFolderPending(
    rule: ChatFolderRule?,
    items: Iterable<ChatListItem>,
): Boolean {
    val participants =
        if (rule?.smartFilter != null) {
            SmartFolderCodec
                .decode(rule.smartFilter)
                ?.takeIf(SmartFolderCodec::valid)
                ?.references(FolderField.PARTICIPANTS) == true
        } else {
            rule?.includeMemberPubkeys?.isNotEmpty() == true
        }
    return participants && items.any { it.memberSnapshot == null }
}
