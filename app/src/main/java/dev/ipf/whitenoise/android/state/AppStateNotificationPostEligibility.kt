package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.RedactedFirstPostRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Rechecks synchronous app and content fences at every platform write. A reaction's own event id cannot verify
 * its quoted target, so a known removal in that conversation also rejects a captured, still-quoted update.
 */
internal fun WhiteNoiseAppState.isNotificationGenerationPostAllowed(
    update: NotificationUpdateFfi,
    postEpoch: Long,
    accountCacheEpoch: Long,
    engineMuted: Boolean,
    requireUnlocked: Boolean,
    directConversation: Boolean = update.isDm,
    reserveRepeat: Boolean = false,
    fallbackPredecessors: NotificationUpgradePredecessors = NotificationUpgradePredecessors.None,
): Boolean {
    val lockAllowsPost = !requireUnlocked || !appLock.coversApp
    val runtimeAllowsPost =
        !networkNotificationRecoverySuppressed &&
            notificationPostEpoch.isCurrent(postEpoch) &&
            profileCacheLifetime.isCurrent(accountCacheEpoch)
    // A deleted or hidden message can never be written back by a queued post or late enrichment (#3323).
    val contentAvailable =
        !notificationContentInvalidations.isRemoved(update.accountRef, update.groupIdHex, update.messageIdHex)
    // Reactions name their own event, not the quoted target. Recheck removals at every platform write too.
    val quoteAvailable =
        !LocalNotificationFormatter.isReaction(update) ||
            update.reactedToPreview.isNullOrBlank() ||
            !notificationContentInvalidations.hasRemovalInConversation(update.accountRef, update.groupIdHex)
    return lockAllowsPost &&
        runtimeAllowsPost &&
        contentAvailable &&
        quoteAvailable &&
        shouldPostNotification(update, engineMuted, directConversation, reserveRepeat, fallbackPredecessors)
}

internal fun WhiteNoiseAppState.isNotificationEnrichmentAllowed(
    update: NotificationUpdateFfi,
    postEpoch: Long,
    accountCacheEpoch: Long,
    engineMuted: Boolean,
    directConversation: Boolean = update.isDm,
): Boolean =
    isNotificationGenerationPostAllowed(
        update = update,
        postEpoch = postEpoch,
        accountCacheEpoch = accountCacheEpoch,
        engineMuted = engineMuted,
        requireUnlocked = true,
        directConversation = directConversation,
    ) &&
        localNotificationPresenter.isNotificationUpdateCurrentForEnrichment(update)

/** Re-checks every captured fence for one first-post correction candidate. */
internal fun WhiteNoiseAppState.isNotificationEnrichmentAllowed(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
): Boolean =
    isNotificationUpgradeOwnerCurrent(firstPost) &&
        isQueuedReactionQuoteCurrent(update, firstPost) &&
        isNotificationEnrichmentAllowed(
            update = update,
            postEpoch = firstPost.epoch,
            accountCacheEpoch = firstPost.accountCacheEpoch,
            engineMuted = firstPost.engineMuted,
            directConversation = update.isDm || firstPost.profileDirectConversation,
        )

/** A completed move or a quiet fallback may outlive selection, but must keep the same signed-in owner. */
internal fun WhiteNoiseAppState.isNotificationUpgradeOwnerCurrent(
    firstPost: NotificationFirstPost,
    requireSelection: Boolean = true,
): Boolean {
    val move = firstPost.pendingUpgradeMoves.firstOrNull()?.move ?: return true
    return if (requireSelection && !firstPost.upgradeChoicesReady) move.owns(this) else move.ownsAccount(this)
}

/** Writes a first card without any decrypted content, when content or channel choices are unavailable. */
internal suspend fun WhiteNoiseAppState.showRedactedNotificationUpdate(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    silent: Boolean = false,
    allowFallbackAlert: Boolean = true,
    onNotificationWritten: () -> Unit,
): Boolean {
    val delivery = firstPost.fallbackDelivery
    // A verified channel does not restore a selection that ended while the receipt was waiting.
    val alert =
        allowFallbackAlert &&
            delivery?.channelId != null &&
            !delivery.predecessors.hasUnconfirmedRelationship &&
            isNotificationUpgradeOwnerCurrent(firstPost)
    return localNotificationPresenter.show(
        update = update.copy(reactedToPreview = null),
        tapMessageIdOverride = firstPost.content?.tapMessageIdHex,
        redactContent = true,
        redactedFirstPostRoute =
            if (silent) RedactedFirstPostRoute(delivery?.channelId, alert) else null,
        shortNpub = ::cachedShortNpubOrUnknown,
        onNotificationWritten = onNotificationWritten,
        isPostStillAllowed = {
            isNotificationUpgradeOwnerCurrent(firstPost, requireSelection = !silent || alert) &&
                isNotificationGenerationPostAllowed(
                    update = update.copy(reactedToPreview = null),
                    postEpoch = firstPost.epoch,
                    accountCacheEpoch = firstPost.accountCacheEpoch,
                    engineMuted = firstPost.engineMuted,
                    requireUnlocked = false,
                    directConversation = update.isDm || firstPost.profileDirectConversation,
                    reserveRepeat = true,
                    fallbackPredecessors = delivery?.predecessors ?: NotificationUpgradePredecessors.None,
                )
        },
    )
}

/**
 * Identity eviction cannot make an already-captured opaque reaction quote eligible again. Any removal in the
 * same account conservatively rejects its queued quotes; no quoted-target identity is available to narrow it.
 */
internal fun WhiteNoiseAppState.isQueuedReactionQuoteCurrent(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
): Boolean =
    !LocalNotificationFormatter.isReaction(update) ||
        update.reactedToPreview.isNullOrBlank() ||
        notificationContentInvalidations.removalVersion(update.accountRef) == firstPost.contentRemovalVersion

/**
 * What MDK's state allows for a message that waited since [firstPost] was captured. A message read on a linked
 * device can be pruned meanwhile. A sweep does not say which messages it pruned, and the gate lets a message without
 * a row alert, so after any removal in the account the message must still have its row. An unreadable row is
 * [NotificationCandidateState.Unknown].
 */
internal suspend fun WhiteNoiseAppState.notificationStateAfterWait(
    update: NotificationUpdateFfi,
    firstPost: NotificationFirstPost,
    onAmbiguousRow: () -> Boolean = { false },
): NotificationCandidateState {
    val state = notificationCandidateGate.measuredPostState(update)
    val unread =
        state == NotificationCandidateState.Unread ||
            state == NotificationCandidateState.UnreadHiddenListUnavailable
    val isMessage =
        update.trigger == NotificationTriggerFfi.NEW_MESSAGE && !LocalNotificationFormatter.isReaction(update)
    val removals = notificationContentInvalidations.removalVersion(update.accountRef)
    val messageIdHex = update.messageIdHex?.takeIf { isMessage && it.isNotBlank() }
    if (!unread || messageIdHex == null || removals == firstPost.contentRemovalVersion) return state
    return runCatchingCancellable {
        when (marmotIo { lookupTimelineRowById(update.accountRef, update.groupIdHex, messageIdHex) }) {
            is TimelineRowLookup.Found -> state
            TimelineRowLookup.Absent -> NotificationCandidateState.Removed
            TimelineRowLookup.Ambiguous ->
                if (onAmbiguousRow()) NotificationCandidateState.Removed else NotificationCandidateState.Unknown
        }
    }.getOrDefault(NotificationCandidateState.Unknown)
}

/**
 * Uses the receiver's stored chat classification even when its chat list is cold. The cached row is read on Main,
 * the only thread that mutates the controller's backing rows; callers such as the first-post resolver run on IO.
 */
internal suspend fun WhiteNoiseAppState.isStoredDirectChat(update: NotificationUpdateFfi): Boolean {
    val cachedKind =
        withContext(Dispatchers.Main.immediate) { notificationChatListItem(update)?.projection?.conversationKind }
    val kind =
        cachedKind?.takeUnless { it == ChatConversationKindFfi.UNKNOWN }
            ?: presentedNotificationChatRow(update)?.row?.conversationKind
    return kind == ChatConversationKindFfi.DIRECT
}
