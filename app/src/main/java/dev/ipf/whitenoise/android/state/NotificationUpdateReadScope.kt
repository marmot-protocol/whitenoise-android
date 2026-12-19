package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationConversationUnavailableException
import dev.ipf.whitenoise.android.notifications.prepareNotificationEmojiLabels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private const val GROUP_LOG_PREFIX_LENGTH = 8

/**
 * Strictly per-update read sharing for one [processNotificationUpdate] pass.
 *
 * Lives only in the coroutine context of that single update and is never cached across updates,
 * so MDK remains the sole source of truth while duplicate FFI reads within one receipt pass
 * (`presentedChatListRow`, `groupMembers`, and the 30-row latest `timelineMessages` page) collapse
 * into one read each.
 */
internal class NotificationUpdateReadScope(
    private val accountRef: String,
    private val groupIdHex: String,
) : AbstractCoroutineContextElement(Key) {
    private val lock = Any()
    private var groupMembersDeferred: Deferred<List<AppGroupMemberRecordFfi>>? = null
    private var presentedRowDeferred: Deferred<PresentedChatRowFfi?>? = null

    @Volatile
    var directConversation: Boolean? = null
        private set

    @Volatile
    private var latestTimelinePage: List<TimelineMessageRecordFfi>? = null

    /** True only when this scope belongs to the exact same account and conversation. */
    fun matches(
        targetAccountRef: String,
        targetGroupIdHex: String,
    ): Boolean = accountRef == targetAccountRef && groupIdHex.equals(targetGroupIdHex, ignoreCase = true)

    /** Records the resolved direct-conversation classification for reuse within this update. */
    fun recordDirectConversation(isDirect: Boolean) {
        directConversation = isDirect
    }

    /** Runs [load] at most once for this update; concurrent callers share the in-flight read. */
    suspend fun memoizedGroupMembers(load: suspend () -> List<AppGroupMemberRecordFfi>) =
        singleFlight(
            get = { groupMembersDeferred },
            set = { groupMembersDeferred = it },
            load = load,
        )

    /** Runs [load] at most once for this update; concurrent callers share the in-flight read. */
    suspend fun memoizedPresentedRow(load: suspend () -> PresentedChatRowFfi?) =
        singleFlight(
            get = { presentedRowDeferred },
            set = { presentedRowDeferred = it },
            load = load,
        )

    /** Records the latest 30-row page fetched during first-post resolution for reuse by the candidate gate. */
    fun recordLatestTimelinePage(page: List<TimelineMessageRecordFfi>) {
        latestTimelinePage = page
    }

    /** Consumes the single-use latest 30-row page once during the same update's candidate gate check. */
    fun takeLatestTimelinePage(): List<TimelineMessageRecordFfi>? {
        val page = latestTimelinePage
        latestTimelinePage = null
        return page
    }

    /** Runs [load] once per update; concurrent callers await the same deferred result. */
    private suspend fun <T> singleFlight(
        get: () -> Deferred<T>?,
        set: (Deferred<T>?) -> Unit,
        load: suspend () -> T,
    ): T {
        val existing: Deferred<T>?
        val created: CompletableDeferred<T>?
        synchronized(lock) {
            existing = get()
            created =
                if (existing == null) {
                    CompletableDeferred<T>().also(set)
                } else {
                    null
                }
        }
        if (existing != null) return existing.await()
        val deferred = requireNotNull(created)
        var completed = false
        return try {
            load().also {
                completed = true
                deferred.complete(it)
            }
        } finally {
            if (!completed) {
                synchronized(lock) {
                    if (get() === deferred) set(null)
                }
                deferred.cancel()
            }
        }
    }

    companion object Key : CoroutineContext.Key<NotificationUpdateReadScope>
}

/** Runs [block] with per-update read sharing for [accountRef] and [groupIdHex]. */
internal suspend fun <T> withNotificationUpdateReadScope(
    accountRef: String,
    groupIdHex: String,
    block: suspend (NotificationUpdateReadScope) -> T,
): T {
    val scope = NotificationUpdateReadScope(accountRef, groupIdHex)
    return withContext(scope) { block(scope) }
}

/** Returns the active per-update read scope when it matches [accountRef] and [groupIdHex]. */
internal suspend fun currentNotificationUpdateReadScope(
    accountRef: String,
    groupIdHex: String,
): NotificationUpdateReadScope? {
    val scope = currentCoroutineContext()[NotificationUpdateReadScope]
    return scope?.takeIf { it.matches(accountRef, groupIdHex) }
}

/** Reads group members at most once within one notification update's coroutine context. */
internal suspend fun WhiteNoiseAppState.scopedMembers(update: NotificationUpdateFfi): List<AppGroupMemberRecordFfi> {
    val read: suspend () -> List<AppGroupMemberRecordFfi> = {
        runCatchingCancellable { marmotIo { groupMembers(update.accountRef, update.groupIdHex) } }
            .getOrNull()
            .orEmpty()
    }
    return currentNotificationUpdateReadScope(update.accountRef, update.groupIdHex)
        ?.memoizedGroupMembers(read) ?: read()
}

/** Pre-eligibility inputs loaded concurrently so one notification receipt pays one roundtrip instead of three. */
internal data class NotificationReceiptEligibilityInputs(
    val engineMuted: Boolean,
    val directConversation: Boolean,
)

/** Overlaps mute settings, direct-chat classification, agent probes, and member-mute readiness. */
internal suspend fun WhiteNoiseAppState.loadNotificationReceiptEligibilityInputs(
    update: NotificationUpdateFfi,
    readEngineMuted: suspend () -> Boolean,
    awaitMemberMutesReady: suspend () -> Unit,
): NotificationReceiptEligibilityInputs =
    coroutineScope {
        val muted = async(start = CoroutineStart.UNDISPATCHED) { readEngineMuted() }
        val direct =
            async(start = CoroutineStart.UNDISPATCHED) {
                update.isDm || (update.trigger == NotificationTriggerFfi.NEW_MESSAGE && isStoredDirectChat(update))
            }
        val mutesReady =
            async(start = CoroutineStart.UNDISPATCHED) {
                awaitMemberMutesReady()
                prepareChatPreferences(update.accountRef, update.groupIdHex)
            }
        val agentProbe =
            async(start = CoroutineStart.UNDISPATCHED) {
                rememberAgentSender(update)
                rememberAgentCompletion(update, directConversation = direct.await())
            }
        mutesReady.await()
        agentProbe.await()
        NotificationReceiptEligibilityInputs(
            engineMuted = muted.await(),
            directConversation = direct.await(),
        )
    }

/** Reads the exact receiver-owned presentation without waiting for a chat list to bind. */
internal suspend fun WhiteNoiseAppState.presentedNotificationChatRow(update: NotificationUpdateFfi) =
    when (val scope = currentNotificationUpdateReadScope(update.accountRef, update.groupIdHex)) {
        null -> readPresentedNotificationRow(update)
        // A memoized null (cold row or caught failure) is this update's answer; do not repeat the FFI read.
        else -> scope.memoizedPresentedRow { readPresentedNotificationRow(update) }
    }

/** Reads one presented row directly, treating a failed read as absent. */
private suspend fun WhiteNoiseAppState.readPresentedNotificationRow(update: NotificationUpdateFfi) =
    runCatchingCancellable { marmotIo { presentedChatListRow(update.accountRef, update.groupIdHex) } }.getOrNull()

/**
 * Reads the exact pre-read chat-list row for a notification tap, accepting an authenticated
 * ReInit lineage successor returned by MDK. Probes authoritative group details on a null row so
 * a missing group settles as unavailable while unprojected lag stays inconclusive.
 */
internal suspend fun WhiteNoiseAppState.readNotificationChatListProjection(
    accountRef: String,
    groupIdHex: String,
): ChatListRowFfi =
    rethrowExactUnknownGroupAsUnavailable(groupIdHex) {
        val row = marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(accountRef, groupIdHex) }
        if (row != null && row.groupIdHex.isNotBlank()) return@rethrowExactUnknownGroupAsUnavailable row
        val resolvedId = marmotIo { groupDetails(accountRef, groupIdHex) }.group.groupIdHex.takeIf { it.isNotBlank() }
        if (resolvedId != null && !resolvedId.equals(groupIdHex, ignoreCase = true)) {
            val successorRow = marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(accountRef, resolvedId) }
            if (successorRow != null && successorRow.groupIdHex.isNotBlank()) {
                return@rethrowExactUnknownGroupAsUnavailable successorRow
            }
        }
        throw NoSuchElementException("notification chat-list projection unavailable")
    }

/** Translates an exact-group [MarmotKitException.UnknownGroup] into [NotificationConversationUnavailableException]. */
private suspend fun <T> rethrowExactUnknownGroupAsUnavailable(
    groupIdHex: String,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (failure: MarmotKitException.UnknownGroup) {
        if (!failure.groupIdHex.equals(groupIdHex, ignoreCase = true)) throw failure
        throw NotificationConversationUnavailableException()
    }

/**
 * Captures the notification-open dismissal boundary synchronously and retires existing cards off-main
 * so route commit opens the conversation immediately without waiting on NotificationManager IPC or retries.
 */
internal fun WhiteNoiseAppState.dismissNotificationRouteCardsAsync(
    accountRef: String,
    groupIdHex: String,
) {
    val target = conversationOpenDismissalTarget(accountRef, groupIdHex) ?: return
    val request =
        localNotificationPresenter.captureConversationDismissal(target.accountRef, target.groupIdHex) ?: return
    notificationScope.launch(notificationCardCancellationDispatcher) {
        runCatchingCancellable {
            localNotificationPresenter.dismissConversationMessages(
                request = request,
                dispatcher = notificationCardCancellationDispatcher,
            )
        }.onFailure {
            val prefix = target.groupIdHex.take(GROUP_LOG_PREFIX_LENGTH)
            appStateDebug { "notification route dismiss failed group=$prefix" }
        }
    }
}

/** Resolves all independent local first-post fields concurrently under the caller's deadline. */
internal suspend fun NotificationFirstPostResolver.resolveNotificationFirstPostConcurrently(
    update: NotificationUpdateFfi,
    localOnly: Boolean,
): NotificationFirstPostContent =
    coroutineScope {
        val direct =
            async(start = CoroutineStart.UNDISPATCHED) {
                update.isDm ||
                    (update.trigger == NotificationTriggerFfi.NEW_MESSAGE && source.isDirectConversation(update))
            }
        val sender = async(start = CoroutineStart.UNDISPATCHED) { identity.senderName(update) }
        val system = async(start = CoroutineStart.UNDISPATCHED) { systemText.resolve(update, sender::await, localOnly) }
        val needsPreview = LocalNotificationFormatter.needsPreviewTextResolution(update)
        val previewAsync =
            if (needsPreview) {
                async(start = CoroutineStart.UNDISPATCHED) { identity.previewText(update.previewText, !localOnly) }
            } else {
                null
            }
        val reactedAsync =
            if (LocalNotificationFormatter.needsReactedToPreviewResolution(update)) {
                async(start = CoroutineStart.UNDISPATCHED) { identity.previewText(update.reactedToPreview, !localOnly) }
            } else {
                null
            }
        val recipientAsync = async(start = CoroutineStart.UNDISPATCHED) { recipientAccountSubtext(update, localOnly) }
        val isDirect = direct.await()
        val titleAsync =
            if (isDirect) {
                null
            } else {
                async(start = CoroutineStart.UNDISPATCHED) { conversationTitle.resolve(update, localOnly) }
            }
        val senderName = sender.await()
        val resolvedSystem = system.await()
        // A structured rename supplies its own title; cancel the unneeded roster lookup so it cannot hold the post.
        val title = resolvedSystem?.title?.also { titleAsync?.cancel() } ?: titleAsync?.await()
        val preview = resolvedSystem?.body ?: previewAsync?.await()
        val mediaKind =
            if (resolvedSystem == null && needsPreview && preview.isNullOrBlank()) {
                source.mediaKind(update)
            } else {
                ReplyMediaKind.None
            }
        val recipient = recipientAsync.await()
        context.prepareNotificationEmojiLabels(update, title, senderName, recipient)
        NotificationFirstPostContent(
            conversationTitle = title,
            senderName = senderName,
            previewText = preview,
            reactedToPreview = reactedAsync?.await(),
            mediaKind = mediaKind,
            recipientAccountSubtext = recipient,
            isDirectConversation = isDirect,
        )
    }
