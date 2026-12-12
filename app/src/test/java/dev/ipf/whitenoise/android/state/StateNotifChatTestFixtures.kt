package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.MarkdownNostrEntityFfi
import dev.ipf.marmotkit.MarkdownNostrHrpFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import org.robolectric.Shadows.shadowOf
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Lambda-backed [ConversationCardTestHook] so tests name only the callbacks they observe. */
internal fun conversationCardHook(
    onAwaitingLock: (ConversationCardOp, String, Int) -> Unit = { _, _, _ -> },
    onLockAcquired: (ConversationCardOp, String, Int) -> Unit = { _, _, _ -> },
    onBarrier: (ConversationCardOp, ConversationCardBarrier, String, Int) -> Unit = { _, _, _, _ -> },
    onLockReleased: (ConversationCardOp, String, Int) -> Unit = { _, _, _ -> },
): ConversationCardTestHook {
    val awaitingFn = onAwaitingLock
    val acquiredFn = onLockAcquired
    val barrierFn = onBarrier
    val releasedFn = onLockReleased
    return object : ConversationCardTestHook {
        override fun onAwaitingLock(
            op: ConversationCardOp,
            notificationTag: String,
            notificationId: Int,
        ) = awaitingFn(op, notificationTag, notificationId)

        override fun onLockAcquired(
            op: ConversationCardOp,
            notificationTag: String,
            notificationId: Int,
        ) = acquiredFn(op, notificationTag, notificationId)

        override fun onBarrier(
            op: ConversationCardOp,
            barrier: ConversationCardBarrier,
            notificationTag: String,
            notificationId: Int,
        ) = barrierFn(op, barrier, notificationTag, notificationId)

        override fun onLockReleased(
            op: ConversationCardOp,
            notificationTag: String,
            notificationId: Int,
        ) = releasedFn(op, notificationTag, notificationId)
    }
}

/** Installs [hook] on [ConversationCardPostSynchronizer] for [block] and always clears it afterwards. */
internal suspend fun <T> withConversationCardHook(
    hook: ConversationCardTestHook,
    block: suspend () -> T,
): T {
    ConversationCardPostSynchronizer.testHook = hook
    return try {
        block()
    } finally {
        ConversationCardPostSynchronizer.testHook = null
    }
}

/** Hook that increments [writes] on each completed notify write, optionally restricted to [tagFilter]. */
internal fun writeCountingCardHook(
    writes: AtomicInteger,
    tagFilter: String? = null,
): ConversationCardTestHook =
    conversationCardHook(
        onBarrier = { op, barrier, tag, _ ->
            val tagMatches = tagFilter == null || tag == tagFilter
            if (op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE && tagMatches) {
                writes.incrementAndGet()
            }
        },
    )

/** Counts completed notify writes while [block] runs, optionally restricted to [tagFilter]. */
internal suspend fun withCardWriteCount(
    tagFilter: String? = null,
    block: suspend (AtomicInteger) -> Unit,
) {
    val writes = AtomicInteger(0)
    withConversationCardHook(writeCountingCardHook(writes, tagFilter)) { block(writes) }
}

internal fun Application.grantPostNotificationsPermission() {
    shadowOf(this).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
}

internal fun Application.notifManager(): NotificationManager = getSystemService(NotificationManager::class.java)

internal fun NotificationManager.activeCardFor(
    tag: String,
    id: Int,
): Notification? = activeNotifications.firstOrNull { it.tag == tag && it.id == id }?.notification

internal fun Notification.messagingStyle(): NotificationCompat.MessagingStyle =
    requireNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(this))

internal fun Notification.messagingTexts(): List<String> = messagingStyle().messages.map { it.text.toString() }

internal suspend fun awaitMainLooperLatch(
    latch: CountDownLatch,
    timeoutMillis: Long = FIXTURE_AWAIT_TIMEOUT_MS,
) = awaitMainLooper(timeoutMillis) { latch.count == 0L }

internal fun randomHexId64(): String =
    UUID
        .randomUUID()
        .toString()
        .replace("-", "")
        .padEnd(64, '0')

internal fun solidColorPng(
    color: Int,
    sizePx: Int = 16,
): ByteArray {
    val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(color)
    return ByteArrayOutputStream().use { out ->
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        out.toByteArray()
    }
}

/** Builds a minimal timeline row for unread-anchor, badge, and divergence tests. */
internal fun notifTimelineMsg(
    id: String,
    direction: String = "received",
    recordedAt: ULong = 1uL,
    status: MessageStatus = if (direction == "received") MessageStatus.Received else MessageStatus.Sent,
    kind: ULong = 9uL,
    sender: String = if (direction == "received") "bob" else "alice",
): TimelineMessage =
    TimelineMessage(
        id = "msg:$id",
        record =
            StateRecords.messageRecord(
                messageIdHex = id,
                direction = direction,
                sender = sender,
                plaintext = "text-$id",
                kind = kind,
                recordedAt = recordedAt,
                receivedAt = recordedAt,
            ),
        status = status,
    )

internal fun unreadReceived(
    id: String,
    recordedAt: ULong = 1uL,
): TimelineMessage = notifTimelineMsg(id, "received", recordedAt)

internal fun unreadSent(
    id: String,
    recordedAt: ULong = 1uL,
): TimelineMessage = notifTimelineMsg(id, "sent", recordedAt)

internal fun unreadSystem(
    id: String,
    recordedAt: ULong = 1uL,
): TimelineMessage = notifTimelineMsg(id, "received", recordedAt, kind = 1210uL)

internal fun unreadReceivedRange(
    from: Int,
    until: Int,
): List<TimelineMessage> = (from until until).map { unreadReceived("r$it") }

internal fun singleParagraphMarkdown(vararg inlines: MarkdownInlineFfi): MarkdownDocumentFfi =
    stateBMarkdown().copy(blocks = listOf(MarkdownBlockFfi.Paragraph(inlines.toList())))

internal fun plainTextMarkdown(text: String) = singleParagraphMarkdown(MarkdownInlineFfi.Text(text))

internal fun npubMentionInline(bech32: String): MarkdownInlineFfi =
    MarkdownInlineFfi.NostrMention(
        MarkdownNostrEntityFfi(MarkdownNostrHrpFfi.NPUB, bech32),
    )

internal fun timelineProjectionEvent(
    accountLabel: String,
    groupIdHex: String,
    accountIdHex: String = accountLabel,
    changes: List<TimelineMessageChangeFfi> = emptyList(),
    chatListRow: ChatListRowFfi? = null,
    chatListTrigger: ChatListUpdateTriggerFfi = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH,
): MarmotEventFfi =
    MarmotEventFfi.ProjectionUpdated(
        RuntimeProjectionUpdateFfi(
            accountIdHex = accountIdHex,
            accountLabel = accountLabel,
            update =
                TimelineProjectionUpdateFfi(
                    groupIdHex = groupIdHex,
                    messages = emptyList(),
                    changes = changes,
                    chatListRow = chatListRow,
                    chatListTrigger = chatListTrigger,
                ),
        ),
    )

internal fun projectedRecord(
    id: String,
    timelineAt: ULong,
    deleted: Boolean = false,
): TimelineMessageRecordFfi {
    val projected = requireNotNull(projectedTimelineMessage(timelineAppMessage(id, timelineAt)).projected)
    return projected.copy(deleted = deleted)
}

/** Builds a chat-list row for unread-fold and mark-read merge tests. */
internal fun unreadChatListRow(
    messageId: String = "msg",
    lastMessageAt: ULong,
    unreadCount: ULong,
    lastReadTimelineAt: ULong? = null,
    lastReadMessageIdHex: String? = null,
    deleted: Boolean = false,
    includeLastMessage: Boolean = true,
    firstUnreadMessageIdHex: String? = messageId.takeIf { unreadCount > 0uL },
    unreadMentionCount: ULong = 0uL,
    unreadMention: Boolean = unreadMentionCount > 0uL,
    manuallyMarkedUnread: Boolean = false,
): ChatListRowFfi =
    StateRecords.chatListRow(
        groupIdHex = "group",
        title = "Chat",
        lastMessage =
            if (includeLastMessage) {
                StateRecords.chatListPreview(
                    messageIdHex = messageId,
                    senderDisplayName = "Sender",
                    timelineAt = lastMessageAt,
                    deleted = deleted,
                )
            } else {
                null
            },
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL,
        manuallyMarkedUnread = manuallyMarkedUnread,
        unreadMentionCount = unreadMentionCount,
        unreadMention = unreadMention,
        firstUnreadMessageIdHex = firstUnreadMessageIdHex,
        lastReadMessageIdHex = lastReadMessageIdHex,
        lastReadTimelineAt = lastReadTimelineAt,
        updatedAt = lastMessageAt,
    )

/** Stub [NotificationContentSource] whose external reads default to neutral local-only answers. */
internal fun fakeNotificationContentSource(
    signedInAccountIds: Set<String> = emptySet(),
    recipientAccountId: String? = null,
    readDisplayName: suspend (String) -> String? = { "Sender" },
    parseMarkdown: suspend (String) -> MarkdownDocumentFfi = { stateBMarkdown() },
    groupMembers: suspend (NotificationUpdateFfi) -> List<AppGroupMemberRecordFfi> = { emptyList() },
): NotificationContentSource {
    val displayNameFn = readDisplayName
    val markdownFn = parseMarkdown
    val membersFn = groupMembers
    return object : NotificationContentSource {
        override fun contactNickname(
            accountRef: String?,
            accountIdHex: String,
        ): String? = null

        override suspend fun readDisplayName(accountIdHex: String) = displayNameFn(accountIdHex)

        override fun displayNameHint(accountIdHex: String): String? = null

        override fun cachedShortNpub(accountIdHex: String): String = "unknown"

        override fun hydratedDisplayName(accountIdHex: String): String? = null

        override fun requestProfile(accountIdHex: String): Unit = error("local first draw must not hydrate")

        override suspend fun accountIdHex(bech32: String): String? = null

        override suspend fun parseMarkdown(raw: String) = markdownFn(raw)

        override fun recipientAccountIdHex(ref: String): String? = recipientAccountId

        override suspend fun timelineRecord(update: NotificationUpdateFfi): TimelineMessageRecordFfi? = null

        override suspend fun groupMembers(update: NotificationUpdateFfi) = membersFn(update)

        override suspend fun mediaKind(update: NotificationUpdateFfi): ReplyMediaKind = ReplyMediaKind.None

        override fun signedInAccountIds(): Set<String> = signedInAccountIds
    }
}
