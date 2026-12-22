package dev.ipf.whitenoise.android.core

import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.references
import java.util.Locale

/**
 * Effective membership of one folder against the loaded chat list, used where MarmotKit's native folder query
 * cannot answer yet: participant rules, and any folder before its first native read lands. The
 * manually added chat ids plus every chat the folder's rule currently
 * matches. Purely derived — nothing is persisted, so membership follows the
 * live list: a chat joins the folder the moment a rule starts matching it
 * and drops out the moment it stops.
 *
 * Rule semantics:
 *   - member criterion (non-empty [ChatFolderRule.includeMemberPubkeys]) —
 *     the chat contains at least one of the listed pubkeys,
 *   - keyword criterion ([ChatFolderRule.keyword]) — the chat's visible
 *     title or its group description contains the keyword, with the same
 *     case-insensitive fold + substring containment the chat-list search
 *     applies; [displayTitle] must supply the same title the row renders,
 *   - the two criteria are additive: matching either puts the chat in,
 *   - [ChatFolderRule.unreadOnly] constrains matches to chats with unread
 *     messages; [ChatFolderRule.groupsOnly] constrains matches to group
 *     (non-DM) chats. With no member or keyword criterion these stand alone
 *     as pure category rules — the Unread and Groups defaults are exactly
 *     that,
 *   - [ChatFolderRule.unreadMentionsOnly] requires the engine's unread mention
 *     signal and effective unread state; a manual unread flag alone is not a mention,
 *   - [ChatFolderRule.directChatsOnly] selects DMs; [ChatFolderRule.pinnedOnly]
 *     requires the engine's live pin state. Every selected category must match,
 *   - [ChatFolderRule.archivedOnly] selects which side of the archive split
 *     the rule matches: an archived-only folder matches only archived chats
 *     (the Archived default is a pure archived rule), every other folder
 *     only active ones. Callers still choose which source list to render,
 *     but the match itself follows the row's own archived flag,
 *   - [ChatFolderRule.includeMuted] false (the default) drops muted chats
 *     from rule matches; manual members are the user's explicit choice and
 *     are never filtered here.
 */
@Suppress("LongParameterList", "ReturnCount") // Invalid/unsupported payloads must reject the automatic rule first.
internal fun chatFolderChatIds(
    items: List<ChatListItem>,
    manualChatIds: Set<String>,
    rule: ChatFolderRule?,
    activeAccountIdHex: String?,
    isMuted: (groupIdHex: String) -> Boolean,
    displayTitle: (ChatListItem) -> String,
    excludedChatIds: Set<String> = emptySet(),
    accountFacts: SmartFolderAccountFacts = SmartFolderAccountFacts.UNKNOWN,
): Set<String> {
    if (rule == null) return manualChatIds - excludedChatIds
    rule.smartFilter?.let { payload ->
        val filter =
            SmartFolderCodec.decode(payload)?.takeIf(SmartFolderCodec::valid)
                ?: return manualChatIds - excludedChatIds
        return (
            manualChatIds +
                items
                    .filter {
                        smartFolderMatches(
                            filter,
                            it,
                            accountFacts,
                            displayTitle,
                        ) == FolderTruth.TRUE
                    }.map {
                        it.foldedId
                    }
        ) - excludedChatIds
    }
    val criteria =
        FolderRuleCriteria(
            rule = rule,
            memberHexes = rule.includeMemberPubkeys.mapTo(HashSet()) { it.lowercase(Locale.ROOT) },
            ciKeyword =
                rule.keyword
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(::localeInvariantFold),
        )
    val matched = HashSet<String>(manualChatIds)
    items.forEach { item ->
        if (chatFolderRuleMatches(criteria, item, activeAccountIdHex, isMuted, displayTitle, accountFacts)) {
            matched.add(item.foldedId)
        }
    }
    return matched - excludedChatIds
}

// The rule with its match inputs pre-normalized once per evaluation pass.
private data class FolderRuleCriteria(
    val rule: ChatFolderRule,
    val memberHexes: Set<String>,
    val ciKeyword: String?,
)

/** Evaluates a legacy [ChatFolderRule] against one chat-list row and hydrated account-wide facts. */
@Suppress("LongParameterList")
private fun chatFolderRuleMatches(
    criteria: FolderRuleCriteria,
    item: ChatListItem,
    activeAccountIdHex: String?,
    isMuted: (groupIdHex: String) -> Boolean,
    displayTitle: (ChatListItem) -> String,
    accountFacts: SmartFolderAccountFacts,
): Boolean {
    // With no member or keyword criterion the rule matches every chat only
    // when a category constraint narrows it (or archived-only already picked
    // the source list) — an empty rule must not swallow the list.
    val rule = criteria.rule
    val base =
        if (criteria.memberHexes.isEmpty() && criteria.ciKeyword == null) {
            rule.includeAll || rule.hasCategoryConstraint()
        } else {
            chatHasAnyMember(item, criteria.memberHexes) ||
                chatMatchesKeyword(item, criteria.ciKeyword, displayTitle)
        }
    return base &&
        rule.archivedOnly == item.group.archived &&
        rule.matchesAttention(item, activeAccountIdHex, accountFacts) &&
        rule.matchesConversationKind(item) &&
        (rule.includeMuted || !isMuted(item.group.groupIdHex))
}

/** An empty rule remains manual-only; any category can select chats on its own. */
private fun ChatFolderRule.hasCategoryConstraint(): Boolean {
    val attention = unreadOnly || unreadMentionsOnly || pinnedOnly
    val conversationKind = groupsOnly || directChatsOnly
    return attention || conversationKind || archivedOnly
}

/** Read and pin constraints use the same native state the chat row renders. */
private fun ChatFolderRule.matchesAttention(
    item: ChatListItem,
    activeAccountIdHex: String?,
    accountFacts: SmartFolderAccountFacts,
): Boolean {
    val nativeUnreadMention =
        (item.unreadMention && item.projection?.hasUnread == true) ||
            (accountFacts.unreadMentionGroupIds?.contains(item.foldedId) == true)
    return (!unreadOnly || item.effectiveHasUnread(activeAccountIdHex)) &&
        (!unreadMentionsOnly || (nativeUnreadMention && item.effectiveHasUnread(activeAccountIdHex))) &&
        (!pinnedOnly || item.pinned())
}

/** Contradictory legacy/custom flags match no chats; the editor makes these choices exclusive. */
private fun ChatFolderRule.matchesConversationKind(item: ChatListItem): Boolean {
    val direct = item.isDm()
    return (!groupsOnly || !direct) && (!directChatsOnly || direct)
}

// Matches against the roster snapshot the chat-list row already carries. A
// DM's roster often holds only the active account (the counterpart is not an
// enumerable member), so the resolved counterpart is matched too; a row whose
// snapshot ChatsController hasn't loaded yet matches by its presentation-only
// counterpart until the roster cache lands and the list recomputes. That
// fallback affects only this local organizational rule; it never populates an
// authoritative roster or enables membership-sensitive group actions.
private fun chatHasAnyMember(
    item: ChatListItem,
    wantedMemberHexes: Set<String>,
): Boolean {
    val counterpart =
        (item.otherMemberAccount ?: item.presentationOtherMemberAccount)
            ?.lowercase(Locale.ROOT)
    if (counterpart != null && counterpart in wantedMemberHexes) return true
    // Intersect against the roster's pre-folded ids, iterating the smaller
    // side so a large roster is not walked for a one-pubkey rule.
    val roster = item.memberSnapshot?.foldedMemberIds.orEmpty()
    return if (wantedMemberHexes.size <= roster.size) {
        wantedMemberHexes.any { it in roster }
    } else {
        roster.any { it in wantedMemberHexes }
    }
}

// Same fold + substring containment the chat-list search applies to titles
// and descriptions, so a folder keyword matches exactly what search would.
private fun chatMatchesKeyword(
    item: ChatListItem,
    ciKeyword: String?,
    displayTitle: (ChatListItem) -> String,
): Boolean =
    ciKeyword != null &&
        (
            localeInvariantFold(displayTitle(item)).contains(ciKeyword) ||
                localeInvariantFold(item.group.description).contains(ciKeyword)
        )

/** Whether this folder's membership depends on participants, so its unread view needs member rosters. */
internal fun ChatFolderRule?.unreadNeedsMembers(): Boolean =
    if (this?.smartFilter != null) {
        SmartFolderCodec.decode(smartFilter)?.references(FolderField.PARTICIPANTS) == true
    } else {
        this?.includeMemberPubkeys?.isNotEmpty() == true
    }

/** Whether this folder's rule matches display titles, requiring profile presentation revisions for departed rows. */
internal fun ChatFolderRule?.referencesDisplayTitle(): Boolean =
    if (this == null) {
        false
    } else {
        !keyword.isNullOrBlank() ||
            (smartFilter != null && SmartFolderCodec.decode(smartFilter)?.references(FolderField.TITLE) == true)
    }

/** Missing rosters matter only for unread rows whose other folder constraints can still match. */
@Suppress("LongParameterList")
internal fun ChatFolderRule?.unreadMemberCandidateIds(
    items: List<ChatListItem>,
    manualChatIds: Set<String>,
    excludedChatIds: Set<String>,
    activeAccountIdHex: String?,
    accountFacts: SmartFolderAccountFacts = SmartFolderAccountFacts.UNKNOWN,
    displayTitle: (ChatListItem) -> String,
): Set<String> =
    memberCandidateIds(
        items.filter { it.effectiveHasUnread(activeAccountIdHex) },
        manualChatIds,
        excludedChatIds,
        activeAccountIdHex,
        accountFacts,
        displayTitle,
    )

/**
 * Chats of [unread] (any row set the folder is evaluated over) whose participant rule cannot be decided without
 * a roster: those the folder's other constraints can still match, minus chats it already decides.
 */
@Suppress("LongParameterList")
internal fun ChatFolderRule?.memberCandidateIds(
    unread: List<ChatListItem>,
    manualChatIds: Set<String>,
    excludedChatIds: Set<String>,
    activeAccountIdHex: String?,
    accountFacts: SmartFolderAccountFacts = SmartFolderAccountFacts.UNKNOWN,
    displayTitle: (ChatListItem) -> String,
): Set<String> {
    val advanced = this?.smartFilter?.let(SmartFolderCodec::decode)
    val rule = this?.takeIf { it.unreadNeedsMembers() } ?: return emptySet()
    val muted = unread.filter { it.engineMuted() }.mapTo(hashSetOf()) { it.group.groupIdHex }
    val known =
        chatFolderChatIds(
            unread,
            manualChatIds,
            rule,
            activeAccountIdHex,
            { it in muted },
            displayTitle,
            excludedChatIds,
            accountFacts,
        )
    val possible =
        if (advanced != null) {
            unread
                .filter { smartFolderMatches(advanced, it, accountFacts, displayTitle) != FolderTruth.FALSE }
                .mapTo(hashSetOf()) { it.foldedId }
        } else {
            chatFolderChatIds(
                unread,
                manualChatIds,
                rule.copy(
                    includeMemberPubkeys = emptySet(),
                    keyword = null,
                    includeAll = true,
                ),
                activeAccountIdHex,
                { it in muted },
                displayTitle,
                excludedChatIds,
                accountFacts,
            )
        }
    return possible - known - manualChatIds - excludedChatIds
}
