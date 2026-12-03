package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi

/** Shared ids, clock and mounted-controller fixtures for the disappearing-message read deferral tests. */
internal object DisappearingReadFixtures {
    const val ACCOUNT_REF = ConversationTimelineTestIds.ACCOUNT_REF
    val GROUP_ID = ConversationTimelineTestIds.GROUP_ID
    val FIRST = "11".repeat(32)
    val SECOND = "22".repeat(32)
    val THIRD = "33".repeat(32)
    val FOURTH = "44".repeat(32)
    const val RETENTION_SECONDS = 60uL
    const val NOW_MILLIS = 10_000_000L
    const val NOW_SECONDS = 10_000uL
    const val PAST_EXPIRES_AT = 500uL
    const val LIVE_EXPIRES_AT = 20_000uL
    const val READ_ANCHORED_DEADLINE_MILLIS = 10_060_000L

    /**
     * Mounts a visible controller over two send-time-expired received rows, with [onRead] answering
     * `markTimelineMessageRead` while the call is in flight, and runs [block] against it. A null [initialRow]
     * opens the chat before its chat-list row arrives.
     */
    suspend fun withMarkReadController(
        initialRow: ChatListRowFfi?,
        onRead: (ConversationController) -> ChatListRowFfi?,
        block: suspend (ConversationController) -> Unit,
    ) {
        var controller: ConversationController? = null
        val fixtureRow = initialRow ?: readCursorRow(lastReadId = null, lastReadAt = null)
        val fixture = readFixture(fixtureRow) { onRead(checkNotNull(controller)) }
        try {
            fixture.bootstrap()
            val mounted = buildController(fixture.appState, initialRow, attachVisible = true)
            controller = mounted
            mounted.applyTimelinePage(
                timelinePage(
                    disappearingRow(FIRST, timelineAt = 100uL, expiresAt = PAST_EXPIRES_AT),
                    disappearingRow(SECOND, timelineAt = 200uL, expiresAt = PAST_EXPIRES_AT),
                ),
                replaceWindow = true,
                updatePagination = true,
            )
            block(mounted)
        } finally {
            fixture.appState.clearActiveConversation()
            controller?.let(fixture.appState::detachConversationController)
            controller?.onCleared()
            fixture.close()
        }
    }

    /** Builds a received disappearing record with pinned retention duration and wall-clock expiry. */
    fun disappearingRow(
        messageId: String,
        timelineAt: ULong,
        expiresAt: ULong,
        plaintext: String = "body-$messageId",
    ): TimelineMessageRecordFfi =
        timelineRecord(messageId = messageId, timelineAt = timelineAt, plaintext = plaintext).copy(
            retentionSeconds = RETENTION_SECONDS,
            retentionExpiresAt = expiresAt,
        )

    /** Builds a native chat-list row seeded with the requested persisted read cursor. */
    fun readCursorRow(
        lastReadId: String?,
        lastReadAt: ULong?,
    ): ChatListRowFfi =
        notificationChatListRow().copy(
            lastReadMessageIdHex = lastReadId,
            lastReadTimelineAt = lastReadAt,
            unreadCount = 2uL,
            hasUnread = true,
            manuallyMarkedUnread = false,
            firstUnreadMessageIdHex = THIRD,
        )

    /** Creates a native-backed fixture answering Markdown parses and mark-read calls. */
    fun readFixture(
        row: ChatListRowFfi,
        onRead: (() -> ChatListRowFfi?)? = null,
    ): NotificationBootstrapTestFixture =
        NotificationBootstrapTestFixture(
            context = ApplicationProvider.getApplicationContext(),
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_REF,
                        accountIdHex = ConversationTimelineTestIds.ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            chatListRows = listOf(row),
            chatGroups = listOf(conversationTimelineTestGroup()),
            emitStartupNotification = false,
            onMarkTimelineMessageRead = onRead,
        )

    /** Constructs a controller pinned to the fixed test clock and optional foreground read visibility. */
    fun buildController(
        appState: WhiteNoiseAppState,
        readRow: ChatListRowFfi?,
        startOnConstruction: Boolean = false,
        attachVisible: Boolean = false,
    ): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = conversationTimelineTestGroup(),
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            initialChatListRow = readRow,
            accountRefOverride = ACCOUNT_REF,
            startOnConstruction = startOnConstruction,
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            clockMillis = { NOW_MILLIS },
        ).also { controller ->
            if (attachVisible) {
                appState.attachConversationController(controller)
                appState.setAppInForeground(true, dismissRetainedVisibleConversation = false)
                appState.setActiveConversationFromUi(ACCOUNT_REF, GROUP_ID)
            }
        }
}
