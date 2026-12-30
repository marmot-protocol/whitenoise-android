package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.notifications.ConversationDismissalRequest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Begins a presentation-only read overlay for an in-flight visible mark-read commit. */
internal fun AttachedChatList.beginVisibleReadIntent(
    accountRef: String,
    runtimeGeneration: Int,
    groupIdHex: String,
    readMessageIdHex: String,
    clearsManualUnread: Boolean,
): OptimisticReadIntent {
    val intent =
        optimisticReads.begin(
            accountRef = accountRef,
            runtimeGeneration = runtimeGeneration,
            groupIdHex = groupIdHex,
            readMessageIdHex = readMessageIdHex,
            clearsManualUnread = clearsManualUnread,
        )
    var published = false
    try {
        forAccount(accountRef)?.takeIf { it.containsGroup(groupIdHex) }?.recompute()
        published = true
    } finally {
        if (!published) optimisticReads.finish(intent)
    }
    return intent
}

/**
 * Retires [intent] once its native mark-read commit settles or fails. If the originating account's
 * chat-list controller was already detached by an account switch before a failure, schedules an
 * authoritative unread refresh for that account so its switcher badge cannot stay optimistically zero.
 */
internal fun AttachedChatList.finishVisibleReadIntent(
    intent: OptimisticReadIntent,
    appState: WhiteNoiseAppState,
    settled: Boolean,
) {
    if (!optimisticReads.finish(intent)) return
    val bound = forAccount(intent.accountRef)
    when {
        bound != null -> if (bound.containsGroup(intent.groupIdHex)) bound.recompute()
        !settled &&
            appState.runtimeGeneration == intent.runtimeGeneration &&
            !appState.networkNotificationRecoverySuppressed ->
            appState.unreadRefreshScheduler.schedule(intent.accountRef)
    }
}

/** Waits for any in-flight visible mark-read commits on [accountRef] before setting manual unread. */
internal suspend fun AttachedChatList.awaitInFlightVisibleReads(accountRef: String) {
    var pending = optimisticReads.inFlightJobs(accountRef)
    while (pending.isNotEmpty()) {
        pending.forEach { it.join() }
        pending = optimisticReads.inFlightJobs(accountRef)
    }
}

/** Suppresses in-flight manual-clear overlays when an accepted row enters or reaffirms manual unread. */
internal fun AttachedChatList.noteIncomingManualUnread(
    accountRef: String?,
    previous: ChatListRowFfi?,
    accepted: ChatListRowFfi,
    trigger: ChatListUpdateTriggerFfi? = null,
    recomputeNow: Boolean = false,
) {
    val owner = accountRef ?: return
    val explicitManualTrigger =
        trigger == ChatListUpdateTriggerFfi.MANUAL_UNREAD_CHANGED && accepted.manuallyMarkedUnread
    val transitionedToManual = previous?.manuallyMarkedUnread == false && accepted.manuallyMarkedUnread
    if (!explicitManualTrigger && !transitionedToManual) return
    if (optimisticReads.suppressManualUnreadClear(owner, accepted.groupIdHex) && recomputeNow) {
        forAccount(owner)?.takeIf { it.containsGroup(accepted.groupIdHex) }?.recompute()
    }
}

/** Applies any active optimistic read overlay matching [accountRef] and [runtimeGeneration]. */
internal fun AttachedChatList.projectOptimisticReadRow(
    accountRef: String,
    runtimeGeneration: Int,
    row: ChatListRowFfi,
): ChatListRowFfi = optimisticReads.projectRow(accountRef, runtimeGeneration, row)

/**
 * Reconciles cached MDK row actions after a direct mark-read fold clears unread state, so Mark
 * unread stays available until the next presented-row window refreshes [ChatsController.selectedActionsByGroup].
 */
internal fun ChatsController.reconcileCachedReadRowActions(
    key: String,
    previous: ChatListRowFfi?,
    accepted: ChatListRowFfi,
) {
    val currentActions = selectedActionsByGroup[key] ?: return
    val updated =
        if (previous == null) {
            currentActions
        } else {
            projectOptimisticReadActions(
                beforeReadOverlay = previous,
                afterReadOverlay = accepted,
                actions = currentActions,
                removed = accepted.groupIdHex in removedGroupIds,
            )
        }
    if (updated != null && updated !== currentActions) {
        selectedActionsByGroup = selectedActionsByGroup + (key to updated)
    }
}

/**
 * Applies a synchronous mark-read row into [ChatsController], refreshing via MarmotKit's keyed
 * lookup when cross-epoch row ordering against the live window is ambiguous (#5602).
 */
internal fun ChatsController.applyMarkReadChatListRow(row: ChatListRowFfi) {
    applyMarkReadChatListRowWithSettlement(row)
}

/** Returns the keyed lookup that must settle before a visible-read overlay can retire, if any. */
internal fun ChatsController.applyMarkReadChatListRowWithSettlement(row: ChatListRowFfi): Job? {
    if (accountRef == null) return null
    val key = chatRowKey(row.groupIdHex)
    val current = optimisticChatListPreviewByGroup[key]?.baselineRow ?: chatRowsByGroup[key]
    if (current == null) {
        foldChatRow(row)
        return null
    }
    return when (val merge = reconcileMarkReadChatListRow(current, row)) {
        MarkReadChatListRowMerge.Rejected -> null
        is MarkReadChatListRowMerge.Resolved -> {
            foldChatRow(merge.row)
            null
        }
        is MarkReadChatListRowMerge.RefreshRequired ->
            refreshAmbiguousMarkReadRow(key, current, row.groupIdHex, merge.fallback)
                .takeIf { merge.holdVisibleReadUntilFresh }
    }
}

/** Resolves an ambiguous mark-read fold through the existing keyed MarmotKit row lookup. */
private fun ChatsController.refreshAmbiguousMarkReadRow(
    key: String,
    observed: ChatListRowFfi,
    groupIdHex: String,
    fallback: ChatListRowFfi,
): Job? {
    val owner = captureChatListActionOwner()
    if (owner == null || liveSubscriptions.presentedRowByGroup == null) {
        foldChatRow(fallback)
        return null
    }
    val observedPresentation = selectedPresentationsByGroup[key]
    val observedPreview = selectedPreviewsByGroup[key]
    val observedActions = selectedActionsByGroup[key]
    return recomputeScope.launch {
        val authoritative = resolveChatListActionRow(groupIdHex, owner)
        if (!chatListActionIsCurrent(owner) || !containsGroup(groupIdHex)) return@launch
        val latest = optimisticChatListPreviewByGroup[key]?.baselineRow ?: chatRowsByGroup[key]
        val rowUnchanged =
            latest === observed &&
                selectedPresentationsByGroup[key] === observedPresentation &&
                selectedPreviewsByGroup[key] === observedPreview &&
                selectedActionsByGroup[key] === observedActions
        if (!rowUnchanged) return@launch
        if (authoritative != null) {
            selectedPresentationsByGroup =
                selectedPresentationsByGroup +
                (key to localGroupNames.reconciledPresentation(authoritative.row, authoritative.presentation))
            selectedPreviewsByGroup = selectedPreviewsByGroup + (key to authoritative.preview)
            selectedActionsByGroup = selectedActionsByGroup + (key to authoritative.actions)
            foldChatRow(authoritative.row)
            return@launch
        }
        foldChatRow(fallback)
    }
}

/**
 * Selects the dispatcher for detached visible-read commits: retains Main/test event loops while
 * bouncing accidental IO/Default callers back onto `mutationsScope`'s `Dispatchers.Main.immediate`.
 */
internal fun visibleReadCommitContext(callerContext: CoroutineContext): CoroutineContext {
    val interceptor = callerContext[ContinuationInterceptor]
    return if (interceptor is CoroutineDispatcher &&
        (interceptor === Dispatchers.IO || interceptor === Dispatchers.Default)
    ) {
        EmptyCoroutineContext
    } else {
        interceptor ?: EmptyCoroutineContext
    }
}

/** Dismisses notifications up to [request]'s pre-Back boundary while [runtimeGeneration] stays live. */
internal suspend fun WhiteNoiseAppState.dismissCapturedVisibleReadNotifications(
    request: ConversationDismissalRequest?,
    runtimeGeneration: Int,
) {
    val dismissal = request ?: return
    if (this.runtimeGeneration != runtimeGeneration) return
    runCatchingCancellable {
        localNotificationPresenter.dismissConversationMessages(
            request = dismissal,
            dispatcher = notificationCardCancellationDispatcher,
        ) { this.runtimeGeneration == runtimeGeneration }
    }.onFailure {
        if (BuildConfig.DEBUG) Log.w("DMConversation", "dismiss read notifications failed", it)
    }
}
