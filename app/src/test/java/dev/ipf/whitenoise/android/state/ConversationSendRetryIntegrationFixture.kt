package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListMessageDeliveryStateFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Shared controller fixture for the optimistic send and relay retry integration tests (#2016). */
@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class ConversationSendRetryIntegrationFixture {
    protected fun runMainFixtureTest(block: suspend TestScope.(MainFixtureCleanup) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val cleanup = MainFixtureCleanup()
            try {
                block(cleanup)
            } finally {
                cleanup.clearAll()
                Dispatchers.resetMain()
            }
        }

    protected fun publicationBeforeAdmissionReply(loseReply: Boolean) =
        runMainFixtureTest { cleanup ->
            val reply = CompletableDeferred<Unit>()
            cleanup.releaseOnCleanup(reply)
            var editToken: String? = null
            var admissions = 0
            val controller =
                cleanup.track(
                    nativeEditController { _, _, _, _, token ->
                        admissions += 1
                        editToken = token
                        reply.await()
                        if (loseReply) throw MarmotKitException.Runtime("admission acknowledgement lost")
                        pendingLocalSend(listOf("edit-id"))
                    },
                )
            val originalToken = controller.sendAndBeginEdit()
            val edit = async(start = CoroutineStart.UNDISPATCHED) { controller.send("revision") }
            applyNativeEditProjection(controller, originalToken)
            applyProjection(
                controller,
                projectedEditMessage(
                    messageIdHex = "edit-id",
                    plaintext = "revision",
                    clientToken = editToken,
                    sourceMessageIdHex = "edit-wire-id",
                ),
            )
            settleNativePresentation()
            assertEquals(
                "revision",
                controller.displayedText(controller.timeline.first { it.record.kind == 9uL }.record),
            )
            assertNotNull(controller.editingMessageId)
            reply.complete(Unit)
            edit.await()
            assertNull(controller.editingMessageId)
            // Another Send cannot mint the same edit again after positive publication proof.
            assertEquals(1, admissions)
        }

    protected fun assertNativeEcho(
        controller: ConversationController,
        tokens: MarkdownDocumentFfi,
    ) {
        val message = controller.timeline.single()
        assertEquals(CONFIRMED_MESSAGE_ID, message.record.messageIdHex)
        assertEquals(MessageStatus.Sent, message.status)
        assertEquals("native tokens must survive local hydration", tokens, message.record.contentTokens)
    }

    /** The `:party:` emoji image these tests send. */
    protected fun partyArtwork() = LocalEmojiArtwork(":party:", "party.png", "image/png", byteArrayOf(1))

    /** A controller on the fixture group whose text sends run [publish] instead of a native call. */
    protected fun textController(
        appState: WhiteNoiseAppState = appState(),
        group: AppGroupRecordFfi = group(),
        publish: suspend (String?, String, String, String) -> SendSummaryFfi,
    ) = SendScenarioFixtures.textController(appState = appState, group = group, publish = publish)

    /** A controller on the fixture group whose custom emoji reads and sends run [reader] and [sender]. */
    protected fun customEmojiController(
        appState: WhiteNoiseAppState,
        reader: suspend (String) -> List<LocalEmojiArtwork> = { listOf(partyArtwork()) },
        markdownParser: (suspend (String) -> MarkdownDocumentFfi)? = null,
        sender: CustomEmojiSender,
    ): ConversationController =
        if (markdownParser == null) {
            ConversationController(
                appState = appState,
                initialGroup = group(),
                initialMemberSnapshot = memberSnapshot(),
                customEmojiReader = reader,
                customEmojiSender = sender,
            )
        } else {
            ConversationController(
                appState = appState,
                initialGroup = group(),
                initialMemberSnapshot = memberSnapshot(),
                markdownParser = markdownParser,
                customEmojiReader = reader,
                customEmojiSender = sender,
            )
        }

    /** A controller whose text uses one custom emoji and whose emoji send runs [send] instead of a native call. */
    protected fun emojiController(
        appState: WhiteNoiseAppState,
        send: suspend () -> SendSummaryFfi,
    ) = customEmojiController(appState) { _, _, _, _, _ -> send() }

    /** A received emoji definition for the send-boundary lookups; its bytes come from each test's reader. */
    protected fun receivedSource() = ConversationEmojiSource("message", 0, MediaDownloadIntegrationFixture.reference(0))

    /**
     * Mimics the real emoji sender's two attempts: each runs [publishLock] around a publish that MDK
     * rejects as a stale epoch, [betweenAttempts] runs after the first rejection, and a second
     * rejection is reported as a changed chat.
     */
    protected suspend fun staleEpochTwice(
        ensureCurrent: suspend () -> Unit,
        publishLock: EmojiPublishLock,
        betweenAttempts: suspend () -> Unit = {},
        onPublish: () -> Unit = {},
    ): SendSummaryFfi {
        var last: MarmotKitException? = null
        repeat(2) { attempt ->
            if (attempt == 1) betweenAttempts()
            try {
                return publishLock {
                    ensureCurrent()
                    onPublish()
                    throw staleEpochRejection()
                }
            } catch (rejection: MarmotKitException.MediaReferenceStaleEpoch) {
                last = rejection
            }
        }
        throw EmojiChatChangedException(checkNotNull(last))
    }

    protected fun successfulSendSummary(id: String = CONFIRMED_MESSAGE_ID) = SendScenarioFixtures.sentSummary(id)

    protected fun acceptedPendingSummary(id: String = CONFIRMED_MESSAGE_ID) = pendingLocalSend(listOf(id))

    /** A controller whose publisher projects the send before returning an accepted-pending summary. */
    protected fun acceptedPendingConversationController(appState: WhiteNoiseAppState): ConversationController {
        lateinit var controller: ConversationController
        controller =
            textController(appState) { _, _, _, _ ->
                applyProjection(controller, projectedMessage(recordedAt = 20uL))
                acceptedPendingSummary()
            }
        return controller
    }

    protected fun sentChatListRow(): ChatListRowFfi {
        val row = chatListRow()
        return row.copy(
            lastMessage =
                requireNotNull(row.lastMessage).copy(
                    messageIdHex = CONFIRMED_MESSAGE_ID,
                    plaintext = "hello",
                    timelineAt = 20uL,
                    groupSystem = null,
                    deliveryState = ChatListMessageDeliveryStateFfi.DELIVERED,
                ),
            activitySortAt = 20uL,
            updatedAt = 20uL,
        )
    }

    protected fun incomingChatListRow(
        sentRow: ChatListRowFfi,
        messageId: String,
    ): ChatListRowFfi =
        sentRow.copy(
            lastMessage =
                requireNotNull(sentRow.lastMessage).copy(
                    messageIdHex = messageId,
                    sender = "e5".repeat(32),
                    plaintext = "same-second incoming",
                    groupSystem = null,
                    deliveryState = ChatListMessageDeliveryStateFfi.NOT_APPLICABLE,
                ),
            unreadCount = 1uL,
            hasUnread = true,
            firstUnreadMessageIdHex = messageId,
        )

    protected fun ChatsController.applyNewLastMessage(row: ChatListRowFfi) {
        applyChatListSubscriptionUpdate(
            accountRef = ACCOUNT_REF,
            update = ChatListSubscriptionUpdateFfi.Row(trigger = ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE, row = row),
        )
    }

    protected fun assertIncomingOwnsChatListProjection(
        controller: ChatsController,
        messageId: String,
    ) {
        val projection = controller.items.single().projection
        assertEquals(messageId, projection?.lastMessage?.messageIdHex)
        assertEquals("same-second incoming", projection?.lastMessage?.plaintext)
        assertEquals(1uL, projection?.unreadCount)
    }

    protected fun TestScope.settleNativePresentation() {
        // Optimistic ID handoff preserves one drawn frame before publishing subsequent mutations.
        repeat(4) {
            runCurrent()
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        }
        runCurrent()
    }

    protected suspend fun ConversationController.sendAndBeginEdit(text: String = "hello"): String {
        retryMembers()
        send(text)
        return soleTimelineMessageId.also(::beginMessageEdit)
    }

    protected fun applyNativeEditProjection(
        controller: ConversationController,
        token: String,
        text: String = "hello",
        editId: String? = null,
    ) = applyProjection(
        controller,
        projectedMessage(5uL).copy(
            clientToken = token,
            plaintext = text,
            edit = editId?.let { TimelineEditSummaryFfi(1uL, it, 6uL) },
        ),
    )

    protected fun projectedEditMessage(
        messageIdHex: String,
        plaintext: String,
        clientToken: String? = null,
        sender: String = ACCOUNT_ID,
        sourceMessageIdHex: String? = "d4".repeat(32),
    ) = projectedMessage(6uL, sourceMessageIdHex = sourceMessageIdHex).copy(
        messageIdHex = messageIdHex,
        clientToken = clientToken,
        kind = 1009uL,
        sender = sender,
        plaintext = plaintext,
        tags = listOf(MessageTagFfi(listOf("e", CONFIRMED_MESSAGE_ID))),
    )

    protected fun publishedNativeEditStatus(editId: String) = SendScenarioFixtures.publishedNativeEditStatus(editId)

    protected fun queuedNativeStatus() = SendScenarioFixtures.queuedNativeStatus()

    protected fun nativeEditController(
        originalReturn: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        publisher: PendingMessageEditPublisher,
    ) = nativeEditControllerWithStatus(
        originalReturn = originalReturn,
        publisher = publisher,
        statusReader = { _, _, _ -> queuedNativeStatus() },
    )

    protected fun nativeEditControllerWithStatus(
        originalReturn: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        publisher: PendingMessageEditPublisher,
        statusReader: suspend (String, String, String) -> LocalSendStatusFfi? = { _, _, _ -> queuedNativeStatus() },
        state: WhiteNoiseAppState = appState(),
        originalSummary: SendSummaryFfi = acceptedPendingSummary(),
    ) = ConversationController(
        appState = state,
        initialGroup = group(),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        textPublisher = { _, _, _, _ ->
            originalReturn.await()
            originalSummary
        },
        pendingMessageEditPublisher = publisher,
        pendingEditStatusReader = statusReader,
        messageEditPublisher = { _, _, _, _ -> error("pending revision must not use a wire edit") },
    )

    protected fun wireEditController(
        state: WhiteNoiseAppState = appState(),
        releaseOriginal: CompletableDeferred<Unit> = CompletableDeferred(Unit),
        onEdit: suspend (String, String, String, String) -> Unit,
    ) = ConversationController(
        appState = state,
        initialGroup = group(),
        initialMemberSnapshot = memberSnapshot(),
        groupRosterReader = { _, _ -> authoritativeRoster() },
        textPublisher = { _, _, _, _ ->
            releaseOriginal.await()
            successfulSendSummary()
        },
        messageEditPublisher = onEdit,
    )

    protected enum class AdmissionHistory(
        val initialFailure: MarmotKitException?,
        val expectedAttempts: List<String>,
    ) {
        FRESH(null, listOf("first", "second")),
        READMITTED(MarmotKitException.Publish("signer refused"), listOf("first", "first", "second")),
        COMMITTED_UNPUBLISHED(MarmotKitException.Publish("signer refused"), listOf("first", "second")),
    }

    /** Builds an app state with the test account active, plus any additional accounts and an optional runtime. */
    protected fun appState(
        additionalAccounts: List<AccountSummaryFfi> = emptyList(),
        initialMarmotRuntime: AppMarmotRuntime? = null,
    ) = SendScenarioFixtures.appState(
        additionalAccounts = additionalAccounts,
        initialMarmotRuntime = initialMarmotRuntime,
    )

    protected fun memberSnapshot() = SendScenarioFixtures.memberSnapshot()

    protected fun authoritativeRoster() =
        GroupRosterFfi(
            groupIdHex = GROUP_ID,
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = ACCOUNT_ID,
                        account = ACCOUNT_REF,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-$ACCOUNT_ID",
                        displayName = null,
                    ),
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 1u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    protected fun group(
        disappearingMessageSecs: ULong = 0uL,
        pendingConfirmation: Boolean = false,
    ) = SendScenarioFixtures.group(
        disappearingMessageSecs = disappearingMessageSecs,
        pendingConfirmation = pendingConfirmation,
    )

    /** Builds the retry group's chat list row as an active member with a last-message preview. */
    protected fun chatListRow() =
        StateRecords.chatListRow(
            groupIdHex = GROUP_ID,
            title = "Retry group",
            groupName = "Retry group",
            lastMessage =
                StateRecords.chatListPreview(
                    messageIdHex = "d4".repeat(32),
                    sender = ACCOUNT_ID,
                    plaintext = "before send",
                ),
            activitySortAt = 10uL,
            updatedAt = 10uL,
        )

    /** Builds the confirmed sent timeline record with the given recording time and retention fields. */
    protected fun projectedMessage(
        recordedAt: ULong,
        retentionSeconds: ULong? = null,
        retentionExpiresAt: ULong? = null,
        sourceMessageIdHex: String? = "d4".repeat(32),
    ) = StateRecords.timelineRecord(
        messageIdHex = CONFIRMED_MESSAGE_ID,
        sourceMessageIdHex = sourceMessageIdHex,
        groupIdHex = GROUP_ID,
        sender = ACCOUNT_ID,
        timelineAt = recordedAt,
        receivedAt = recordedAt,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        retentionSeconds = retentionSeconds,
        retentionExpiresAt = retentionExpiresAt,
    )

    /** Creates the density-independent manual-height record used by send lifecycle assertions. */
    protected fun manualExpansion(heightDp: Float) =
        RetainedComposerExpansion(
            mode = RetainedComposerExpansionMode.Manual,
            manualHeightDp = heightDp,
        )

    protected fun WhiteNoiseAppState.draftFor(groupIdHex: String): String? = draftFor(ACCOUNT_REF, groupIdHex)

    protected fun WhiteNoiseAppState.setDraft(
        groupIdHex: String,
        value: TextFieldValue,
    ) = setDraft(ACCOUNT_REF, groupIdHex, value)

    protected fun attachedChatsController(
        appState: WhiteNoiseAppState,
        row: ChatListRowFfi = chatListRow(),
    ): ChatsController = SendScenarioFixtures.attachedChats(appState = appState, row = row, visible = false)

    /** Delivers [message] to [controller] as a new live message. */
    protected fun applyProjection(
        controller: ConversationController,
        message: TimelineMessageRecordFfi,
    ) {
        controller.testApplyLiveTimelineChanges(
            listOf(TimelineMessageChangeFfi.Upsert(trigger = TimelineUpdateTriggerFfi.NEW_MESSAGE, message = message)),
        )
    }

    protected companion object {
        const val ACCOUNT_REF = SendScenarioFixtures.ACCOUNT_REF
        val ACCOUNT_ID = SendScenarioFixtures.ACCOUNT_ID
        val GROUP_ID = SendScenarioFixtures.GROUP_ID
        val OTHER_GROUP_ID = SendScenarioFixtures.OTHER_GROUP_ID
        val REPLY_MESSAGE_ID = SendScenarioFixtures.REPLY_MESSAGE_ID
        val CONFIRMED_MESSAGE_ID = SendScenarioFixtures.CONFIRMED_MESSAGE_ID
    }
}
