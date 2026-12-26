package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ExistingDirectConversationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationFailure
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.ui.chats.newchat.NewMessageDirectChatResolution
import dev.ipf.whitenoise.android.ui.chats.newchat.existingDirectChatFromProvenance
import dev.ipf.whitenoise.android.ui.chats.newchat.rankedDirectChatCandidates
import dev.ipf.whitenoise.android.ui.chats.newchat.resolveExistingDirectChatCandidates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Looks up the target account's direct chat before loading group details. Retained rows still cover
 * cases where Android's preference differs from the native index, or the index is unavailable.
 */
internal suspend fun ChatsController.resolveExistingDirectChat(
    targetReference: String,
    excludingGroupIdHex: String? = null,
    diagnosticAttempt: DmCreationAttempt? = null,
): NewMessageDirectChatResolution {
    val unavailable = NewMessageDirectChatResolution(item = null, createRequired = false)
    val account = accountRef ?: return unavailable
    val epoch = bindEpoch
    val runtime = appState.runtimeGeneration
    val stillBound = { appState.runtimeGeneration == runtime && accountRef == account && isActiveBindEpoch(epoch) }
    val peer = appState.resolveNostrEntityAccountIdHex(targetReference) ?: return unavailable
    if (!stillBound()) return unavailable
    val activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex
    val lookup = appState.readExistingDirectConversation(account, peer, diagnosticAttempt)
    if (!stillBound()) return unavailable
    val indexed = (lookup as? DirectLookup.Match)?.conversation
    val retainedIndexedItem = indexed?.let { chatItemForGroup(it.groupIdHex) }
    val outsideWindow = loadIndexedDirectChatItem(account, indexed, retainedIndexedItem, diagnosticAttempt)
    if (!stillBound()) return unavailable

    val resolution =
        resolveIndexedDirectChat(
            lookup = lookup,
            indexedItem = retainedIndexedItem ?: outsideWindow,
            excludingGroupIdHex = excludingGroupIdHex,
            retained = { chatRows.filterNot { it.pendingConfirmation }.map { projectChatRow(it) } },
            compatibility = { compareOrder -> directChatCompatibilityRows(peer, compareOrder) },
        ) { groupIdHex ->
            if (!stillBound()) return@resolveIndexedDirectChat unavailable
            resolveDirectChatGroup(
                account = account,
                epoch = epoch,
                activeAccountIdHex = activeAccountIdHex,
                groupIdHex = groupIdHex,
                targetReference = targetReference,
                diagnosticAttempt = diagnosticAttempt,
                chatItemForGroup = { id ->
                    chatItemForGroup(id) ?: outsideWindow?.takeIf { it.id.equals(id, ignoreCase = true) }
                },
            )
        }
    return if (stillBound()) resolution else unavailable
}

/** Supplies rows absent from the native kind index and, where needed, Android's local ordering exceptions. */
private fun ChatsController.directChatCompatibilityRows(
    peer: String,
    compareOrder: Boolean,
): List<ChatListItem> {
    val cachedPeerChats = if (compareOrder) existingDirectChatCandidates(peer) else emptyList()
    return cachedPeerChats +
        chatRows
            .asSequence()
            .filterNot { it.pendingConfirmation }
            .filter { row ->
                when (row.conversationKind) {
                    ChatConversationKindFfi.UNKNOWN -> GroupProjector.isUnnamed(row.groupName)
                    ChatConversationKindFfi.DIRECT -> compareOrder && row.activitySortAt == 0uL
                    ChatConversationKindFfi.GROUP -> false
                }
            }.map { projectChatRow(it) }
            .toList()
}

/** A completed absence and an unavailable native index have different creation rules. */
internal sealed class DirectLookup {
    data class Match(
        val conversation: ExistingDirectConversationFfi,
    ) : DirectLookup()

    data object Absent : DirectLookup()

    data object Unavailable : DirectLookup()
}

/**
 * A validated active indexed row wins among normal active DMs. Android can also recognize older
 * unclassified rows and ranks active rows ahead of archived rows regardless of timestamp.
 */
internal suspend fun resolveIndexedDirectChat(
    lookup: DirectLookup,
    indexedItem: ChatListItem?,
    excludingGroupIdHex: String? = null,
    retained: () -> List<ChatListItem>,
    compatibility: (compareOrder: Boolean) -> List<ChatListItem>,
    resolveCandidate: suspend (String) -> NewMessageDirectChatResolution,
): NewMessageDirectChatResolution {
    val checked = mutableMapOf<String, NewMessageDirectChatResolution>()
    val indexed = (lookup as? DirectLookup.Match)?.conversation

    suspend fun resolve(candidates: List<ChatListItem>): NewMessageDirectChatResolution {
        val ids = rankedDirectChatCandidates(candidates, excludingGroupIdHex).map(ChatListItem::id)
        return resolveExistingDirectChatCandidates(ids) { id ->
            checked.getOrPut(id.lowercase()) { resolveCandidate(id) }
        }
    }

    if (lookup == DirectLookup.Absent) return resolve(compatibility(false))
    val preferred =
        if (indexed != null && indexedItem.usesIndexedDirectChatOrder(indexed, excludingGroupIdHex)) {
            resolve(compatibility(true) + requireNotNull(indexedItem)).takeIf { it.item?.group?.archived == false }
        } else {
            null
        }
    return preferred ?: run {
        val fallback = resolve(retained() + listOfNotNull(indexedItem))
        // A later authoritative read can rule out the exact group named by the index.
        val unresolvedMatch =
            indexed != null &&
                checked[indexed.groupIdHex.lowercase()]?.createRequired != true &&
                (
                    indexedItem == null ||
                        (!indexed.pendingConfirmation && !indexed.groupIdHex.equals(excludingGroupIdHex, true))
                )
        val unavailable = lookup == DirectLookup.Unavailable || unresolvedMatch
        if (fallback.item == null && unavailable) fallback.copy(createRequired = false) else fallback
    }
}

/** Checks that the current row agrees with the active indexed match and its durable ordering. */
private fun ChatListItem?.usesIndexedDirectChatOrder(
    indexed: ExistingDirectConversationFfi,
    excludedId: String?,
): Boolean {
    if (this == null || !id.equals(indexed.groupIdHex, ignoreCase = true)) return false
    if (id.equals(excludedId, ignoreCase = true)) return false
    if (!indexed.reusable || indexed.archived || indexed.pendingConfirmation) return false
    if (indexed.activitySortAt == 0uL || group.archived || group.pendingConfirmation) return false
    return projection?.activitySortAt == indexed.activitySortAt
}

/** Longest the new-chat flow waits on the account-wide lookup before treating it as unavailable. */
internal const val DIRECT_LOOKUP_TIMEOUT_MS = 5_000L

/** A typed, successful native response distinguishes absence from temporary failure. */
private suspend fun WhiteNoiseAppState.readExistingDirectConversation(
    account: String,
    peer: String,
    diagnosticAttempt: DmCreationAttempt?,
): DirectLookup =
    readDirectChatLookup(diagnosticAttempt) {
        marmotIoIfAvailable {
            existingDirectConversation(account, peer)?.let { DirectLookup.Match(it) } ?: DirectLookup.Absent
        }
    }

/** Keeps a failed native read distinct from successful absence, including when its runtime retires. */
internal suspend fun readDirectChatLookup(
    diagnosticAttempt: DmCreationAttempt? = null,
    read: suspend () -> DirectLookup?,
): DirectLookup =
    try {
        withDirectChatLookupDeadline(diagnosticAttempt) { read() ?: DirectLookup.Unavailable }
            ?: DirectLookup.Unavailable
    } catch (cancel: CancellationException) {
        diagnosticAttempt?.failed(DmCreationPhase.EXISTING_LOOKUP, cancel)
        throw cancel
    } catch (failure: MarmotKitException) {
        diagnosticAttempt?.failed(DmCreationPhase.EXISTING_LOOKUP, failure)
        DirectLookup.Unavailable
    }

/** A non-null read wrapper distinguishes a completed native miss from an expired Android deadline. */
internal suspend fun <T : Any> withDirectChatLookupDeadline(
    diagnosticAttempt: DmCreationAttempt?,
    read: suspend () -> T,
): T? =
    withTimeoutOrNull(DIRECT_LOOKUP_TIMEOUT_MS) { read() }.also { result ->
        if (result == null) {
            diagnosticAttempt?.record(
                DmCreationPhase.EXISTING_LOOKUP,
                DmCreationOutcome.FAILURE,
                DmCreationFailure.LOOKUP_TIMEOUT,
            )
        }
    }

/**
 * Loads only the indexed chat's row, retaining the account-wide route for chats outside the windows.
 */
private suspend fun ChatsController.loadIndexedDirectChatItem(
    account: String,
    indexed: ExistingDirectConversationFfi?,
    retainedItem: ChatListItem?,
    diagnosticAttempt: DmCreationAttempt?,
): ChatListItem? {
    if (indexed == null || retainedItem != null) return null
    val groupIdHex = indexed.groupIdHex
    val read =
        withDirectChatLookupDeadline(diagnosticAttempt) {
            readKeyedDirectChatRow(account, groupIdHex, diagnosticAttempt)
        }
    return read
        ?.getOrNull()
        ?.singleOrNull()
        ?.row
        ?.takeIf { it.groupIdHex.equals(groupIdHex, ignoreCase = true) }
        ?.let { projectChatRow(it) }
}

/**
 * Reads one chat's row by its exact ID after admitted removals. An empty list is a completed miss;
 * a failure or a retired runtime proves nothing about the chat. The caller owns the deadline.
 */
private suspend fun ChatsController.readKeyedDirectChatRow(
    account: String,
    groupIdHex: String,
    diagnosticAttempt: DmCreationAttempt?,
): Result<List<PresentedChatRowFfi>?> =
    runCatchingCancellable {
        readAfterRemovals { listOfNotNull(appState.marmotIo { presentedChatListRow(account, groupIdHex) }) }
    }.onFailure { diagnosticAttempt?.failed(DmCreationPhase.EXISTING_LOOKUP, it) }

/**
 * Revalidates picker provenance against the chat's current row and an authoritative local [groupDetails] read
 * (#1701). A chat the retained window does not hold is read by its exact ID, so an index miss cannot create a second
 * direct chat beside it. Only a successful read that finds no such chat lets the caller look further. If a chat is
 * removed during either read or the shared deadline expires, the answer is unavailable and the caller can retry.
 */
internal suspend fun ChatsController.resolveProvenanceDirectChat(
    provenanceGroupIdHex: String?,
    targetReference: String,
    diagnosticAttempt: DmCreationAttempt? = null,
): NewMessageDirectChatResolution {
    val unavailable = NewMessageDirectChatResolution(item = null, createRequired = false)
    val account = accountRef ?: return unavailable
    val epoch = bindEpoch
    val named = provenanceGroupIdHex?.trim()?.takeIf { it.isNotEmpty() }
    val removals = ambiguousMembershipRemovalsRevision
    val deleted = locallyDeletedGroupCount
    val unchangedRemovals = {
        ambiguousMembershipRemovalsRevision == removals && locallyDeletedGroupCount == deleted
    }
    val resolution =
        withDirectChatLookupDeadline(diagnosticAttempt) {
            var outsideWindow: ChatListItem? = null
            if (named != null && chatItemForGroup(named) == null) {
                val read = readKeyedDirectChatRow(account, named, diagnosticAttempt).getOrNull()
                if (read == null || accountRef != account || !isActiveBindEpoch(epoch)) {
                    return@withDirectChatLookupDeadline unavailable
                }
                val row = read.singleOrNull()?.row?.takeIf { it.groupIdHex.equals(named, ignoreCase = true) }
                if (row == null) {
                    return@withDirectChatLookupDeadline NewMessageDirectChatResolution(
                        item = null,
                        createRequired = true,
                    )
                }
                outsideWindow = projectChatRow(row)
            }
            resolveDirectChatGroup(
                account = account,
                epoch = epoch,
                activeAccountIdHex = boundAccountIdHex() ?: appState.activeAccount?.accountIdHex,
                groupIdHex = named,
                targetReference = targetReference,
                chatItemForGroup = { id -> chatItemForGroup(id) ?: outsideWindow?.takeIf { it.id.equals(id, true) } },
                diagnosticAttempt = diagnosticAttempt,
            )
        }
    return if (resolution != null && unchangedRemovals()) resolution else unavailable
}

/** Revalidates one candidate against its current row and an authoritative local group-details read. */
internal suspend fun ChatsController.resolveDirectChatGroup(
    account: String,
    epoch: Long,
    activeAccountIdHex: String?,
    groupIdHex: String?,
    targetReference: String,
    chatItemForGroup: (String) -> ChatListItem?,
    diagnosticAttempt: DmCreationAttempt? = null,
): NewMessageDirectChatResolution {
    val normalizedTarget = targetReference.trim()
    return existingDirectChatFromProvenance(
        provenanceGroupIdHex = groupIdHex,
        targetReference = targetReference,
        activeAccountIdHex = activeAccountIdHex,
        equivalentTarget = { other -> appState.npub(other).equals(normalizedTarget, ignoreCase = true) },
        chatItemForGroup = chatItemForGroup,
        authoritativeGroupDetails = { currentGroupIdHex ->
            runCatchingCancellable { appState.marmotIo { groupDetails(account, currentGroupIdHex) } }
                .onFailure { diagnosticAttempt?.failed(DmCreationPhase.EXISTING_LOOKUP, it) }
                .getOrNull()
                ?.let(::applyAuthoritativeGroupDetails)
        },
        accountStillBound = { accountRef == account && isActiveBindEpoch(epoch) },
    )
}
