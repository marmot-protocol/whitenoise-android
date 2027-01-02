package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import java.util.Locale

// Forward and share targets beyond the retained chat-list window (#2618).
//
// MarmotKit 0.10.0 serves the chat list as a bounded window, so ChatsController.forwardTargets() only
// sees the rows that window retains. A picker that must offer every conversation reads the complete
// presented list from MDK once, on demand, and merges it under the retained rows: MDK stays the owner
// of the rows, the controller's window stays the fresh source for anything it retains, and the
// account-wide read is held only for the lifetime of the open picker.
//
// A profile's groups in common and its Add to Groups and Promote pickers read the same snapshot (#2983),
// held for as long as that profile surface is open.
//
// The mounted chat list keeps one current too, so its unread filter opens complete on the first frame (#3586).

/**
 * Every eligible forward target MDK presents for the bound account that the retained window does not
 * already hold, projected with this controller's caches; null when no account is bound, the read is
 * unavailable or failed, or the binding changed while the read was in flight.
 */
internal suspend fun ChatsController.loadAccountWideForwardTargets(): AccountWideForwardTargets? =
    (readAccountWideForwardTargets() as? AccountWideRead.Loaded)?.snapshot

/** Outcome of one account-wide presented-list read, keeping a failed read apart from one that cannot run. */
internal sealed interface AccountWideRead {
    /** The read succeeded for the binding it started under. */
    data class Loaded(
        val snapshot: AccountWideForwardTargets,
    ) : AccountWideRead

    /** The presented-list read itself failed, so a caller can offer a retry. */
    data object Failed : AccountWideRead

    /** No account is bound, no reader exists, or the binding changed during the read: nothing to retry. */
    data object Unavailable : AccountWideRead
}

/** Reads the presented list once, reporting a failed read separately from a read that could not run. */
internal suspend fun ChatsController.readAccountWideForwardTargets(): AccountWideRead {
    val account = accountRef
    val read = liveSubscriptions.presentedChatList
    if (account == null || read == null) return AccountWideRead.Unavailable
    val epoch = bindEpoch
    val membershipRevision = materializedGroupsRevision
    val archiveRevision = archiveActions.committedArchives.revision
    val membership = AccountWideMembershipMark(ambiguousMembershipRemovalsRevision, locallyDeletedGroupCount)
    val result =
        runCatchingCancellable {
            readAfterRemovals {
                if (!isActiveBindEpoch(epoch) || accountRef != account) null else read(account, true)
            }
        }
    return when {
        !isActiveBindEpoch(epoch) || accountRef != account -> AccountWideRead.Unavailable
        result.isFailure -> AccountWideRead.Failed
        result.getOrThrow() == null -> AccountWideRead.Unavailable
        else ->
            AccountWideRead.Loaded(
                AccountWideForwardTargets(
                    this,
                    epoch,
                    checkNotNull(result.getOrThrow()),
                    membershipRevision,
                    membership,
                    archiveRevision,
                ),
            )
    }
}

/** The active controller's account-wide read, unavailable when no controller is attached. */
internal suspend fun WhiteNoiseAppState.readAccountWideForwardTargets(): AccountWideRead =
    groupPresentationChatsController?.readAccountWideForwardTargets() ?: AccountWideRead.Unavailable

/** Native rows owned only by an open picker; derived rows always use the controller's current roster cache. */
internal class AccountWideForwardTargets(
    private val controller: ChatsController,
    private val epoch: Long,
    private val presented: List<PresentedChatRowFfi>,
    private val membershipRevision: Long,
    private val membership: AccountWideMembershipMark,
    private val archiveRevision: Long,
) {
    /** A successful read stops proving completeness when its controller is rebound or cleared. */
    val isCurrent: Boolean get() = controller.isActiveBindEpoch(epoch)

    /** A window membership change invalidates old extras, including locally deleted conversations. */
    val hasCurrentMembership: Boolean
        get() = isCurrent && controller.materializedGroupsRevision == membershipRevision

    /**
     * Whether this read still proves the complete chat list once merged with the retained window. Additions
     * since the read reach the window, which overrides the snapshot, rows evicted past the window's bounds
     * still exist, and local deletions are dropped by id, so only a removal of unknown cause — a native
     * removal, or a row the window's span should still hold — ends the proof.
     */
    val coversCurrentMembership: Boolean
        get() = isCurrent && controller.ambiguousMembershipRemovalsRevision == membership.ambiguousRemovals

    /** Lowercase IDs of every chat this read presented. */
    private val presentedIds: Set<String> by lazy {
        presented.mapTo(HashSet()) { it.row.groupIdHex.lowercase(Locale.ROOT) }
    }

    /**
     * Whether this read can keep preparing the unread filter with no fresh read (#3586): it covers current
     * membership and presented every chat the window retains, so the window can later evict any of them without
     * the snapshot losing it. A chat created since the read, or one restored after a failed local deletion,
     * needs a fresh read.
     */
    val preparesCurrentWindow: Boolean
        get() {
            if (!coversCurrentMembership) return false
            val deletedIds = controller.locallyDeletedGroupIdsSince(membership.localDeletions)
            return controller.retainedGroupIds().all { it in presentedIds && it !in deletedIds }
        }

    /**
     * Rejects expired bindings and prefers the current retained window over the account-wide snapshot. Direct chats
     * whose peer [dmPeerBlocked] rejects are left out. A surface that uses only some rows names them with [needed], and
     * the others are not projected.
     */
    fun items(
        blocks: BlockListMirror = controller.appState.runtimeMirrors.blocks,
        needed: (ChatListRowFfi) -> Boolean = { true },
        dmPeerBlocked: (ChatListItem) -> Boolean = { controller.isForwardTargetDmPeerBlocked(it, blocks) },
    ): List<ChatListItem> {
        if (!hasCurrentMembership) return emptyList()
        return eligibleBeyondWindow(presented.filter { needed(it.row) }, dmPeerBlocked)
    }

    /**
     * Recipient chats safe to keep offering while this read's replacement is pending: none after a removal
     * of unknown cause, and never one deleted from this device or archived here since the read.
     */
    fun survivingRecipientChats(): List<ChatListItem> {
        if (!coversCurrentMembership) return emptyList()
        val deletedIds = controller.locallyDeletedGroupIdsSince(membership.localDeletions)
        val accountId = controller.boundAccountIdHex()
        return presented
            .filter { canKeepRecipientChat(it.row.groupIdHex, deletedIds) }
            .map { controller.projectPresentedRow(it, accountId) }
            .filterNot { it.group.archived }
    }

    /** Rechecks an older picture's chat and person evidence when its request reaches the front of the queue. */
    fun stillSupportsRecipientPictures(
        chat: ChatListItem,
        person: String,
    ): Boolean {
        val id = chat.group.groupIdHex.lowercase(Locale.ROOT)
        val current =
            coversCurrentMembership &&
                id in presentedIds &&
                canKeepRecipientChat(id, controller.locallyDeletedGroupIdsSince(membership.localDeletions))
        if (!current) return false
        val groupIdHex = chat.group.groupIdHex
        return chat.knowsCurrentRecipientPictureOwner(
            person,
            controller.memberCacheByGroup[groupIdHex],
            mayUsePresentedPeer = groupIdHex !in controller.invalidatedPictureRosters,
        )
    }

    private fun canKeepRecipientChat(
        groupIdHex: String,
        deletedIds: Set<String>,
    ): Boolean {
        val id = groupIdHex.lowercase(Locale.ROOT)
        return !controller.retainsPicturePermissionRow(id) &&
            id !in deletedIds &&
            !controller.archiveActions.committedArchives.archivedSince(id, archiveRevision)
    }

    /** Projects the [rows] the retained window does not hold, keeping the eligible forward targets. */
    private fun eligibleBeyondWindow(
        rows: List<PresentedChatRowFfi>,
        dmPeerBlocked: (ChatListItem) -> Boolean,
    ): List<ChatListItem> {
        val accountId = controller.boundAccountIdHex()
        return rows
            .filterNot { controller.containsGroup(it.row.groupIdHex) }
            .map { controller.projectPresentedRow(it, accountId) }
            .filter { isEligibleForwardTarget(it, accountId, dmPeerBlocked(it)) }
    }

    /**
     * Off-window candidate forward targets whose roster is still uncached, including DMs temporarily withheld
     * while their counterparty is unknown so the picker can hydrate their rosters and decide eligibility (#5131).
     * [needed] narrows them to the chats whose roster a surface uses.
     */
    fun missingMemberGroupIds(needed: (ChatListItem) -> Boolean = { true }): Set<String> {
        if (!hasCurrentMembership) return emptySet()
        val accountId = controller.boundAccountIdHex()
        return presented
            .filterNot { controller.containsGroup(it.row.groupIdHex) }
            .map { controller.projectPresentedRow(it, accountId) }
            .filter { it.memberSnapshot == null && isEligibleForwardTarget(it, accountId, dmPeerBlocked = false) }
            .filter(needed)
            .mapTo(hashSetOf()) { it.group.groupIdHex }
    }

    /** Complete transient list projection; retained native rows override this one-shot read. */
    fun chatListItems(
        retained: List<ChatListItem>,
        draftedAtSeconds: (ChatListItem) -> ULong? = { null },
    ): List<ChatListItem> {
        if (!isCurrent) return emptyList()
        // Keep the live window useful while a replacement read is pending or has failed. After a removal
        // of unknown cause an old off-window row cannot distinguish eviction from deletion, so withhold
        // all extras then. Chats deleted locally since the read are known, and only they are dropped.
        val rows =
            if (coversCurrentMembership) {
                val retainedIds = retained.mapTo(hashSetOf()) { it.foldedId }
                val deletedIds = controller.locallyDeletedGroupIdsSince(membership.localDeletions)
                val accountId = controller.boundAccountIdHex()
                retained +
                    presented
                        .filterNot { row ->
                            val id = row.row.groupIdHex.lowercase(Locale.ROOT)
                            id in retainedIds || id in deletedIds
                        }.map { controller.projectPresentedRow(it, accountId) }
            } else {
                retained
            }
        return sortChatListItems(rows, draftedAtSeconds)
    }

    /**
     * Hydrates every requested row for the temporary full chat list, including retained rows whose
     * roster is still missing. A live fetch already in progress remains unresolved until it publishes;
     * callers must not treat that row as a complete participant-folder nonmatch.
     */
    suspend fun resolveChatListMembers(groupIds: Set<String>): Set<String> {
        if (!isCurrent) return emptySet()
        val requested = presented.filter { it.row.groupIdHex in groupIds }
        controller.resolveForwardTargetMembers(requested)
        return requested.mapNotNullTo(linkedSetOf()) { row ->
            row.row.groupIdHex.takeIf { isCurrent && !controller.hasMemberSnapshot(it) }
        }
    }

    /** Resolves only missing rosters requested from this exact account-owned presented snapshot. */
    suspend fun resolveMembers(groupIds: Set<String>) {
        resolveMembersBeyondWindow(groupIds)
    }

    /**
     * Resolves the requested rosters of chats the retained window does not hold, and returns those groups
     * that still have no roster afterwards, so a profile picker can offer a retry instead of loading forever.
     * Empty once the binding has expired: a late result is never reported against the next account.
     */
    suspend fun resolveMembersBeyondWindow(groupIds: Set<String>): Set<String> {
        if (!isCurrent) return emptySet()
        val requested =
            presented
                .filter { it.row.groupIdHex in groupIds }
                .filterNot { controller.containsGroup(it.row.groupIdHex) }
        controller.resolveForwardTargetMembers(requested, awaitInFlight = true)
        return requested.mapNotNullTo(linkedSetOf()) { row ->
            row.row.groupIdHex.takeIf { isCurrent && !controller.hasMemberSnapshot(it) }
        }
    }

    /**
     * Reads the requested rosters from local storage, for chats the retained window holds as well, and returns
     * the groups that still have none. Unlike the chat list's roster reads, it requests nobody's profile, and
     * it starts no chat-list retry, which would request profiles later. A direct chat with only this account
     * left is read twice, as the chat list does, because the first such roster can be incomplete; the second is
     * accepted, so the chat is not reported as unreadable.
     */
    suspend fun readMembersLocally(groupIds: Set<String>): Set<String> {
        if (!isCurrent) return emptySet()
        // A new direct chat can arrive in the window before the account-wide read includes it.
        val retained = groupIds.mapNotNull { controller.chatRowsByGroup[controller.chatRowKey(it)] }
        val older =
            presented.mapNotNull { entry ->
                entry.row.takeIf { it.groupIdHex in groupIds && !controller.containsGroup(it.groupIdHex) }
            }
        controller.readPickerMembersLocally(retained + older)
        return groupIds.filterTo(linkedSetOf()) { isCurrent && !controller.hasMemberSnapshot(it) }
    }
}

/** A native row can name its sender or inviter, or its direct peer before any roster was invalidated. */
private fun ChatListItem.knowsCurrentRecipientPictureOwner(
    person: String,
    roster: List<AppGroupMemberRecordFfi>?,
    mayUsePresentedPeer: Boolean,
): Boolean {
    val snapshot = memberSnapshot
    val knowsMember =
        if (roster == null) {
            mayUsePresentedPeer &&
                projection?.conversationKind == ChatConversationKindFfi.DIRECT &&
                selectedPresentation?.peerId.equals(person, ignoreCase = true)
        } else if (snapshot != null && snapshot.members === roster) {
            person in snapshot.foldedMemberIds
        } else {
            roster.any { it.memberIdHex.equals(person, ignoreCase = true) }
        }
    return knowsMember ||
        latest?.sender.equals(person, ignoreCase = true) ||
        group.welcomerAccountIdHex.equals(person, ignoreCase = true)
}

/**
 * The chats beyond the retained window that one open profile surface reads for its group lookups (#2983):
 * the account-wide [snapshot], the groups in it whose rosters could not be resolved, and whether the read
 * itself failed, in which case the lookups are incomplete and offer Retry.
 */
internal data class ProfileAccountWideGroups(
    val snapshot: AccountWideForwardTargets? = null,
    val failedGroupIds: Set<String> = emptySet(),
    val readFailed: Boolean = false,
) {
    /** Reprojects the snapshot with the controller's current caches; null until a read has succeeded. */
    fun items(): List<ChatListItem>? = snapshot?.items()
}

/**
 * Retained candidate forward targets whose roster is still uncached, evaluated before the block filter so
 * an open picker still requests missing rosters for temporarily withheld DMs while the chat list is hidden (#5131).
 */
internal fun ChatsController.missingRetainedForwardTargetMemberGroupIds(): Set<String> = missingRetainedRosters { true }

/** Ids of the retained targets without a cached roster, narrowed to the chats a surface can [use]. */
internal fun ChatsController.missingRetainedRosters(use: (ChatListItem) -> Boolean): Set<String> {
    val accountId = projectionAccountIdHex()
    return currentProjectedItems(accountId)
        .filter { it.memberSnapshot == null && isEligibleForwardTarget(it, accountId, dmPeerBlocked = false) }
        .filter(use)
        .mapTo(hashSetOf()) { it.group.groupIdHex }
}

/**
 * [retained] targets first, then every [accountWide] target the window does not retain, in the chat
 * list's recent-first order. Retained rows win because they are live; an account-wide row is a one-time
 * read. A null [accountWide] (not yet loaded, or unavailable) leaves the retained targets untouched.
 */
internal fun mergeForwardTargets(
    retained: List<ChatListItem>,
    accountWide: List<ChatListItem>?,
): List<ChatListItem> {
    if (accountWide.isNullOrEmpty()) return retained
    val retainedIds = retained.mapTo(hashSetOf()) { it.group.groupIdHex.lowercase(Locale.ROOT) }
    val extra = accountWide.filterNot { it.group.groupIdHex.lowercase(Locale.ROOT) in retainedIds }
    return if (extra.isEmpty()) retained else sortChatListItems(retained + extra)
}

/** The controller's membership marks a full-list read captured before it started (#3586). */
internal data class AccountWideMembershipMark(
    val ambiguousRemovals: Long,
    val localDeletions: Int,
)
