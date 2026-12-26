package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListViewQueryFfi
import dev.ipf.marmotkit.ChatPinStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.BuildConfig
import java.util.Locale

/**
 * Drops captured IDs that no longer match [folder] in any view it covers; keeps caller order, never adds. A
 * departed group the folder showed from loaded rows stays selected while MarmotKit still files it under Left.
 */
internal suspend fun ChatsController.revalidateFolderChatListIds(
    folder: ChatFolderQuery,
    groupIds: List<String>,
    owner: ChatListActionOwner,
): List<String>? {
    val revalidate = liveSubscriptions.revalidateChatListQueryIds?.takeIf { chatListActionSessionIsCurrent(owner) }
    return when {
        groupIds.isEmpty() -> emptyList()
        revalidate == null -> null
        else -> {
            val kept = hashSetOf<String>()
            folder.views.forEach { view ->
                val matching = revalidate(owner.accountRef, folder.forView(view), groupIds)
                matching.mapTo(kept) { it.lowercase(Locale.ROOT) }
            }
            val outside = groupIds.filter { it.lowercase(Locale.ROOT) !in kept }
            // Deliberately unfiltered, like the plain path: a departed chat the folder showed was matched by the
            // loaded-rows evaluator, and MarmotKit's Left scope cannot re-evaluate rules such as Unread there, so
            // a selected departed chat stays selected for as long as it is still departed.
            if (outside.isNotEmpty()) {
                revalidate(owner.accountRef, ChatListViewQueryFfi(ChatListViewFfi.LEFT, emptyList()), outside)
                    .mapTo(kept) { it.lowercase(Locale.ROOT) }
            }
            groupIds.filter { it.lowercase(Locale.ROOT) in kept }.takeIf { chatListActionSessionIsCurrent(owner) }
        }
    }
}

internal suspend fun ChatsController.resolveChatListActionRow(
    groupIdHex: String,
    owner: ChatListActionOwner,
): PresentedChatRowFfi? {
    val lookup =
        liveSubscriptions.presentedRowByGroup?.takeIf {
            chatListActionIsCurrent(owner) && owner.activeAccountRef == owner.accountRef
        } ?: return null
    val revision = materializedGroupsRevision
    val rows =
        runCatchingCancellable {
            readAfterRemovals { listOfNotNull(lookup(owner.accountRef, groupIdHex)) }
        }.getOrNull()
    return rows?.singleOrNull()?.takeIf {
        chatListActionIsCurrent(owner) &&
            materializedGroupsRevision == revision &&
            it.row.groupIdHex.equals(groupIdHex, ignoreCase = true)
    }
}

/** Reprojects a committed command for the same session even if its original view has retired. */
internal fun ChatsController.refreshChatListActionProjection(
    owner: ChatListActionOwner,
    groupIdHex: String,
) {
    if (chatListActionSessionIsCurrent(owner)) reprojectAfterAction(groupIdHex)
}

/** Updates retained native rows without inserting an off-window command result into the bounded list. */
internal fun ChatsController.applyChatListActionRow(row: ChatListRowFfi?) {
    when {
        row == null -> reprojectAfterAction(groupIdHex = null)
        containsGroup(row.groupIdHex) -> applyChatListRow(row)
        else -> reprojectAfterAction(row.groupIdHex)
    }
}

/**
 * Serializes explicit Mark unread behind any in-flight visible mark-read for the same account and
 * group so MDK persists the manual unread reminder after the departing read commits (#5602).
 */
@Suppress("ReturnCount")
internal suspend fun ChatsController.commitMarkUnread(
    item: ChatListItem,
    owner: ChatListActionOwner?,
): Boolean {
    if (owner == null || !chatListActionIsCurrent(owner)) return false
    if (item.removedFromGroup(appState.activeAccount?.accountIdHex)) return false
    val account = owner.accountRef
    val gid = item.group.groupIdHex
    appState.attachedChatList.awaitInFlightVisibleReads(account)
    if (!chatListActionIsCurrent(owner)) return false
    return runAdmittedChatListAction(
        owner,
        "markUnread",
        command = { setChatManuallyUnread(account, gid, true) },
    ) { row -> applyChatListActionRow(row) }
}

/** Boxes a native result so a null row still counts as admitted. */
internal class AdmittedChatListAction<T>(
    val value: T,
)

/**
 * Runs one chat-list row command: [command] only while [owner] is still current, and [apply]
 * only while its session still owns the result. Failures stay quiet for the user and are
 * logged in debug builds, since these are idempotent affordances.
 */
internal suspend fun <T> ChatsController.runAdmittedChatListAction(
    owner: ChatListActionOwner,
    label: String,
    command: suspend MarmotInterface.() -> T,
    apply: suspend (T) -> Unit,
): Boolean =
    runCatchingCancellable {
        val admitted =
            appState.marmotIo {
                if (chatListActionIsCurrent(owner)) AdmittedChatListAction(command()) else null
            }
        if (admitted == null || !chatListActionSessionIsCurrent(owner)) {
            false
        } else {
            apply(admitted.value)
            true
        }
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMChatsController", "$label failed", it)
    }.getOrDefault(false)

/** Shows the user's finished pin or unpin of [groupIdHex], whether or not the chat has a loaded row. */
internal fun ChatsController.applyPinAction(
    state: ChatPinStateFfi,
    groupIdHex: String,
) {
    applyPinState(state)
    reprojectAfterAction(groupIdHex)
}

/**
 * Fold the engine's normalized pin order into the held rows so the list
 * reorders immediately; the PIN_ORDER_CHANGED trigger (or a snapshot)
 * re-delivers the same state authoritatively moments later.
 */
internal fun ChatsController.applyPinState(state: ChatPinStateFfi) {
    val positionByGroup =
        state.orderedGroupIds
            .withIndex()
            .associate { (index, id) -> id.lowercase() to index.toUInt() }
    var changed = false
    chatRowsByGroup.keys.toList().forEach { key ->
        val position = positionByGroup[key]
        val optimisticState = optimisticChatListPreviewByGroup[key]
        val row = optimisticState?.baselineRow ?: chatRowsByGroup[key] ?: return@forEach
        val updated =
            if (position != null) {
                row.copy(pinned = true, pinnedPosition = position)
            } else if (row.pinned) {
                row.copy(pinned = false, pinnedPosition = null)
            } else {
                row
            }
        if (updated == row) return@forEach
        changed = true
        if (optimisticState == null) {
            chatRowsByGroup[key] = updated
        } else {
            optimisticState.baselineRow = updated
            materializeOptimisticChatListPreview(key, optimisticState)
        }
    }
    if (changed) scheduleRecompute()
}

/**
 * Returns the latest native message id to pass to `markTimelineMessageRead`, skipping any temporary optimistic send
 * preview id while preferring a folded native waiting tail over an older rollback baseline.
 */
internal fun ChatsController.nativeLastMessageIdForRead(item: ChatListItem): String? {
    val rowKey = chatRowKey(item.group.groupIdHex)
    val state = optimisticChatListPreviewByGroup[rowKey]
    if (state == null) {
        return item.projection
            ?.lastMessage
            ?.messageIdHex
            ?.takeIf { it.isNotBlank() }
    }
    val pendingRows =
        state.entries.values
            .asSequence()
            .mapNotNull { it.pendingAuthoritativeRow }
    val candidates = sequenceOf(state.baselineRow) + pendingRows
    return candidates
        .filter { !it.lastMessage?.messageIdHex.isNullOrBlank() }
        .maxWithOrNull { first, second -> compareChatListActivity(previous = second, current = first) }
        ?.lastMessage
        ?.messageIdHex
}
