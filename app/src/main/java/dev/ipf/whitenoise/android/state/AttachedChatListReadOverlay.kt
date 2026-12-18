package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.notifications.ConversationDismissalRequest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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

/** Retires [intent] once its native mark-read commit settles or fails. */
internal fun AttachedChatList.finishVisibleReadIntent(intent: OptimisticReadIntent) {
    if (optimisticReads.finish(intent)) {
        forAccount(intent.accountRef)?.takeIf { it.containsGroup(intent.groupIdHex) }?.recompute()
    }
}

/** Waits for any in-flight visible mark-read commits on [accountRef]/[groupIdHex] before setting manual unread. */
internal suspend fun AttachedChatList.awaitInFlightVisibleReads(
    accountRef: String,
    groupIdHex: String,
) {
    var pending = optimisticReads.inFlightJobs(accountRef, groupIdHex)
    while (pending.isNotEmpty()) {
        pending.forEach { it.join() }
        pending = optimisticReads.inFlightJobs(accountRef, groupIdHex)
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
