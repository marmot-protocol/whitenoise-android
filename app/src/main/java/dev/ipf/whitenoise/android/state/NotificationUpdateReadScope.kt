package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.prepareNotificationEmojiLabels
import kotlinx.coroutines.CancellationException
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
    val directConversation: Boolean,
) : AbstractCoroutineContextElement(Key) {
    private val groupMembersLock = Any()
    private var groupMembersDeferred: Deferred<List<AppGroupMemberRecordFfi>>? = null

    @Volatile
    private var latestTimelinePage: List<TimelineMessageRecordFfi>? = null

    /** True only when this scope belongs to the exact same account and conversation. */
    fun matches(
        targetAccountRef: String,
        targetGroupIdHex: String,
    ): Boolean = accountRef == targetAccountRef && groupIdHex.equals(targetGroupIdHex, ignoreCase = true)

    /** Runs [load] at most once for this update; concurrent callers share the in-flight read. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun memoizedGroupMembers(
        load: suspend () -> List<AppGroupMemberRecordFfi>,
    ): List<AppGroupMemberRecordFfi> {
        val existing: Deferred<List<AppGroupMemberRecordFfi>>?
        val created: CompletableDeferred<List<AppGroupMemberRecordFfi>>?
        synchronized(groupMembersLock) {
            existing = groupMembersDeferred
            created =
                if (existing == null) {
                    CompletableDeferred<List<AppGroupMemberRecordFfi>>().also { groupMembersDeferred = it }
                } else {
                    null
                }
        }
        if (existing != null) return existing.await()
        val deferred = requireNotNull(created)
        return try {
            load().also(deferred::complete)
        } catch (cancelled: CancellationException) {
            synchronized(groupMembersLock) {
                if (groupMembersDeferred === deferred) groupMembersDeferred = null
            }
            deferred.cancel(cancelled)
            throw cancelled
        } catch (error: Throwable) {
            synchronized(groupMembersLock) {
                if (groupMembersDeferred === deferred) groupMembersDeferred = null
            }
            deferred.completeExceptionally(error)
            throw error
        }
    }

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

    companion object Key : CoroutineContext.Key<NotificationUpdateReadScope>
}

/** Runs [block] with per-update read sharing for [accountRef] and [groupIdHex]. */
internal suspend fun <T> withNotificationUpdateReadScope(
    accountRef: String,
    groupIdHex: String,
    directConversation: Boolean,
    block: suspend () -> T,
): T =
    withContext(NotificationUpdateReadScope(accountRef, groupIdHex, directConversation)) {
        block()
    }

/** Returns the active per-update read scope when it matches [accountRef] and [groupIdHex]. */
internal suspend fun currentNotificationUpdateReadScope(
    accountRef: String,
    groupIdHex: String,
): NotificationUpdateReadScope? =
    currentCoroutineContext()[NotificationUpdateReadScope]?.takeIf { it.matches(accountRef, groupIdHex) }

/** Pre-eligibility inputs loaded concurrently so one notification receipt pays one roundtrip instead of three. */
internal data class NotificationReceiptEligibilityInputs(
    val engineMuted: Boolean,
    val directConversation: Boolean,
)

/** Overlaps mute settings, direct-chat classification, and member-mute readiness for one incoming update. */
internal suspend fun WhiteNoiseAppState.loadNotificationReceiptEligibilityInputs(
    update: NotificationUpdateFfi,
    awaitMemberMutesReady: suspend () -> Unit,
): NotificationReceiptEligibilityInputs =
    coroutineScope {
        val muted = async(start = CoroutineStart.UNDISPATCHED) { engineNotificationMuted(update) }
        val direct =
            async(start = CoroutineStart.UNDISPATCHED) {
                update.isDm || (update.trigger == NotificationTriggerFfi.NEW_MESSAGE && isStoredDirectChat(update))
            }
        val mutesReady = async(start = CoroutineStart.UNDISPATCHED) { awaitMemberMutesReady() }
        mutesReady.await()
        NotificationReceiptEligibilityInputs(
            engineMuted = muted.await(),
            directConversation = direct.await(),
        )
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
        val title = resolvedSystem?.title ?: titleAsync?.await()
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
