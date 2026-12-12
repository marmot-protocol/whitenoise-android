package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Shared deterministic records, controllers, and gates for conversation send and retry tests. */
internal object SendScenarioFixtures {
    const val ACCOUNT_REF = "alice"
    val ACCOUNT_ID = "a1".repeat(32)
    val GROUP_ID = "b2".repeat(32)
    val OTHER_GROUP_ID = "b4".repeat(32)
    val REPLY_MESSAGE_ID = "d1".repeat(32)
    val CONFIRMED_MESSAGE_ID = "c3".repeat(32)

    fun appState(
        additionalAccounts: List<AccountSummaryFfi> = emptyList(),
        initialMarmotRuntime: AppMarmotRuntime? = null,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext(),
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)) +
                    additionalAccounts,
            activeAccountRef = ACCOUNT_REF,
            initialMarmotRuntime = initialMarmotRuntime,
        )

    fun secondAccountSummary() = StateRecords.accountSummary(label = "bob", accountIdHex = "b".repeat(64))

    fun memberSnapshot(): GroupMemberSnapshot =
        GroupMemberSnapshot(
            listOf(AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT_REF, local = true)),
        )

    fun group(
        disappearingMessageSecs: ULong = 0uL,
        pendingConfirmation: Boolean = false,
        selfMembership: SelfMembershipFfi = SelfMembershipFfi.MEMBER,
    ): AppGroupRecordFfi =
        StateRecords.groupRecord(
            groupIdHex = GROUP_ID,
            profilePresent = true,
            name = "Retry group",
            admins = listOf(ACCOUNT_ID),
            relays = listOf("wss://relay.example"),
            nostrGroupIdHex = "04".repeat(32),
            disappearingMessageSecs = disappearingMessageSecs,
            pendingConfirmation = pendingConfirmation,
            selfMembership = selfMembership,
        )

    fun sentSummary(id: String = CONFIRMED_MESSAGE_ID) = StateRecords.sendSummary(messageIds = listOf(id))

    fun styledMarkdown(): MarkdownDocumentFfi =
        StateRecords.markdown(
            blocks = listOf(MarkdownBlockFfi.Paragraph(inlines = emptyList())),
            blankLinesBefore = ByteArray(1),
        )

    fun queuedNativeStatus(): LocalSendStatusFfi = LocalSendStatusFfi.Queued("11".repeat(32))

    fun publishedNativeEditStatus(editId: String) = LocalSendStatusFfi.Completed(sentSummary(editId))

    /** Builds a controller using the default production Markdown parser hop. */
    fun textController(
        appState: WhiteNoiseAppState = appState(),
        group: AppGroupRecordFfi = group(),
        publish: suspend (String?, String, String, String) -> SendSummaryFfi,
    ): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = group,
            initialMemberSnapshot = memberSnapshot(),
            textPublisher = publish,
        )

    /** Builds a controller with an injectable Markdown parser boundary (defaulting to immediate empty tokens). */
    fun parsedTextController(
        appState: WhiteNoiseAppState = appState(),
        markdownParser: suspend (String) -> MarkdownDocumentFfi = { StateRecords.markdown() },
        textPublisher: suspend (String?, String, String, String) -> SendSummaryFfi,
    ): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            textPublisher = textPublisher,
            markdownParser = markdownParser,
        )

    fun attachedChats(
        appState: WhiteNoiseAppState,
        row: ChatListRowFfi,
        visible: Boolean = false,
    ): ChatsController =
        ChatsController(
            appState = appState,
            initialAccountRef = ACCOUNT_REF,
            memberSnapshotLoader = { _, _ -> emptyList() },
        ).also { chats ->
            if (!visible) appState.attachChatsController(chats)
            chats.setChatListVisible(false)
            chats.applyChatListRow(row)
            if (visible) {
                chats.setChatListVisible(true)
                appState.attachChatsController(chats)
            }
        }

    fun replaceChats(
        appState: WhiteNoiseAppState,
        original: ChatsController,
    ): ChatsController =
        ChatsController(
            appState = appState,
            initialAccountRef = ACCOUNT_REF,
            memberSnapshotLoader = { _, _ -> emptyList() },
        ).also { replacement ->
            appState.replaceChatsController(original, replacement)
            original.onCleared()
        }
}

/** Keeps send-test drafts process-local while honoring the production persistence boundary. */
internal object NoOpDraftPersistence : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/** Deterministic entry and release barrier for one in-flight send, retry, upload, or status read. */
internal class SendGate {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    suspend fun pause() {
        entered.complete(Unit)
        release.await()
    }

    fun open() {
        release.complete(Unit)
    }
}

/** Deterministic Markdown parse barrier tracking entry, completion, and structured cancellation. */
internal class ParseGate {
    val started = CompletableDeferred<Unit>()
    val stopped = CompletableDeferred<Unit>()
    val release = CompletableDeferred<MarkdownDocumentFfi>()

    suspend fun awaitDocument(): MarkdownDocumentFfi {
        started.complete(Unit)
        return try {
            release.await()
        } finally {
            stopped.complete(Unit)
        }
    }

    fun complete(document: MarkdownDocumentFfi = StateRecords.markdown()) {
        release.complete(document)
    }
}

/** Releases blocked gates and drains owned IO continuations back to Main before resetting Main. */
internal class MainFixtureCleanup {
    private val controllers = mutableListOf<ConversationController>()
    private val beforeClear = mutableListOf<suspend () -> Unit>()

    fun <T : ConversationController> track(controller: T): T = controller.also { controllers += it }

    fun onCleanup(action: suspend () -> Unit) {
        beforeClear += action
    }

    fun releaseOnCleanup(gate: SendGate) = onCleanup { gate.open() }

    fun releaseOnCleanup(deferred: CompletableDeferred<Unit>) = onCleanup { deferred.complete(Unit) }

    suspend fun clearAll() {
        beforeClear.forEach { it() }
        if (controllers.isNotEmpty()) {
            clearAndAwaitConversationTestFixture(*controllers.toTypedArray())
        }
    }
}

/** Holds the fixture conversation's text-send order lock until [gate] opens. */
internal fun CoroutineScope.holdTextSendOrder(
    appState: WhiteNoiseAppState,
    gate: SendGate,
): Deferred<Unit> =
    async(start = CoroutineStart.UNDISPATCHED) {
        appState.withConversationTextSendOrder(SendScenarioFixtures.ACCOUNT_REF, SendScenarioFixtures.GROUP_ID) {
            gate.pause()
        }
    }

internal val ConversationController.soleTimelineRecord: AppMessageRecordFfi
    get() = timeline.single().record

internal fun ConversationController.soleDisplayedText(): String = displayedText(soleTimelineRecord)

internal val ChatsController.soleLastMessage: ChatListMessagePreviewFfi?
    get() = items.single().projection?.lastMessage

internal fun ChatsController.reopen() {
    setChatListVisible(false)
    setChatListVisible(true)
}

internal fun ChatsController.detachFrom(appState: WhiteNoiseAppState) {
    appState.attachChatsController(null)
    onCleared()
}

internal fun WhiteNoiseAppState.dictationSendRequest(
    payload: String,
    expectedDraftText: String = "",
    replyToMessageIdHex: String? = null,
    onPendingShown: () -> Unit = {},
    onTextSendSettled: (Boolean) -> Unit = {},
): ConversationDictationSendRequest =
    ConversationDictationSendRequest(
        accountRef = SendScenarioFixtures.ACCOUNT_REF,
        groupIdHex = SendScenarioFixtures.GROUP_ID,
        expectedDraftRevision =
            composerDraftGeneration(SendScenarioFixtures.ACCOUNT_REF, SendScenarioFixtures.GROUP_ID),
        expectedDraftText = expectedDraftText,
        payload = payload,
        replyToMessageIdHex = replyToMessageIdHex,
        onPendingShown = onPendingShown,
        onTextSendSettled = onTextSendSettled,
    )
