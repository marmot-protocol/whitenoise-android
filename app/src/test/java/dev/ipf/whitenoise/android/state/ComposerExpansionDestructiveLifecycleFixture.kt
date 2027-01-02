package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftAttachmentFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.EditorStringStore
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** Shared native proxy and seeded-controller fixture for the destructive composer lifecycle tests. */
internal abstract class ComposerExpansionDestructiveLifecycleFixture : LifecycleMainLoopFixture() {
    protected fun dictationRequest(
        appState: WhiteNoiseAppState,
        text: String = "",
    ) = ConversationDictationSendRequest(
        accountRef = ACCOUNT_REF,
        groupIdHex = GROUP_ID,
        expectedDraftRevision = appState.composerDraftGeneration(ACCOUNT_REF, GROUP_ID),
        expectedDraftText = text,
        payload = "$text spoken".trim(),
    )

    protected fun successfulSendSummary() = StateRecords.sendSummary(messageIds = listOf("dictation-commit"))

    /** Blocks both filesystem operations while leaving the independent retirement journal writable. */
    protected suspend fun assertRemovedTakeRetired(forgetProtocol: Boolean) {
        val take = saveVoiceDraft(GROUP_ID)
        val directory = checkNotNull(take.parentFile)
        val accountDirectory = checkNotNull(directory.parentFile)
        val original = fixture(attachConversationController = false)
        val appState = original.appState
        val key = VoiceNoteKey(ACCOUNT_REF, GROUP_ID)
        assertTrue(directory.setWritable(false))
        try {
            assertTrue(accountDirectory.setWritable(false))
            val cleanupComplete =
                appState.deleteChatGroupLocalWithRecovery(
                    LocalGroupRemovalRequest(ACCOUNT_REF, GROUP_ID, forgetProtocol),
                    isCurrent = { true },
                    readinessBudget = LocalGroupDeleteReadinessBudget(),
                    onNativeCommitted = {},
                )
            assertEquals(listOf(if (forgetProtocol) "forget" else "delete"), original.calls.order)
            assertTrue(take.isFile)
            val restarted = fixture(attachConversationController = false).appState
            val rejoined = restarted.marmotIo { chatListRow(ACCOUNT_REF, GROUP_ID) }
            assertEquals(SelfMembershipFfi.MEMBER, rejoined?.selfMembership)
            restarted.reconcilePendingLocalGroupDeleteCleanups()
            restarted.voiceNotes.bind(key) { true }
            // The fence is checked before recovery starts, so no recovery is pending that could publish later.
            assertFalse(restarted.voiceNotes.hasCaptureOrDraft(key))
            assertNull(restarted.voiceNotes.draft(key))
            assertTrue(take.isFile)
            assertTrue(restarted.voiceDraftEvictions.contains(key))
            assertTrue(cleanupComplete)
            assertFalse(restarted.localGroupDeleteCleanupJournal.hasPending())
        } finally {
            val accountRestored = accountDirectory.setWritable(true)
            val chatRestored = directory.setWritable(true)
            assertTrue(accountRestored && chatRestored)
        }
    }

    /** Idles the main looper until the first bind's off-main recovery publishes the chat's draft, and returns it. */
    protected suspend fun WhiteNoiseAppState.awaitRestoredVoiceDraft(key: VoiceNoteKey): File =
        withTimeout(5_000L) {
            var draft = voiceNotes.draft(key)
            while (draft == null) {
                delay(1L)
                shadowOf(Looper.getMainLooper()).idle()
                draft = voiceNotes.draft(key)
            }
            draft.file
        }

    /** Seeds a finished take using the actual private voice draft format. */
    protected fun saveVoiceDraft(
        groupIdHex: String,
        account: String = ACCOUNT_REF,
    ): File {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
        val key = VoiceNoteKey(account, groupIdHex)
        val capture =
            store.recordingDirectory(key).resolve("voice-fixture.m4a").apply { writeBytes(minimalCleanM4aBytes()) }
        return checkNotNull(store.commit(key, capture, 2_000L, stopReason = null)).file
    }

    protected enum class MissingProjection {
        NONE,
        JOINED,
        UNKNOWN_GROUP,
        WRONG_GROUP,
        ;

        val returnsUnknownGroup get() = this == UNKNOWN_GROUP || this == WRONG_GROUP
    }

    /** Creates one isolated app/runtime pair with controllable native leave and delete commits. */
    protected fun fixture(
        failLeave: Boolean = false,
        failDelete: Boolean = false,
        deleteTransportFailures: Int = 0,
        commitBeforeTransportFailure: Boolean = false,
        failDraftDelete: Boolean = false,
        failRosterRead: Boolean = false,
        sendResult: () -> SendSummaryFfi = ::successfulSendSummary,
        attachConversationController: Boolean = true,
        leaveConfirmed: Boolean = true,
        soleMember: Boolean = false,
        leaveResultHook: () -> Unit = {},
        groupRecord: AppGroupRecordFfi = group(),
        missingProjection: MissingProjection = MissingProjection.NONE,
        drafts: MessageDraftRepository = draftRepository(failDraftDelete),
    ): LifecycleFixture {
        val appState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext<Context>(),
                draftStore = DraftStore(LifecycleDraftPersistence),
                accountIdHexResolver = { ACCOUNT_ID },
                accounts = listOf(account()),
                activeAccountRef = ACCOUNT_REF,
                messageDraftRepository = drafts,
                appLockPersistenceDispatcher = Dispatchers.Unconfined,
            ).joinedByMainLoop()
        val calls = LifecycleCalls()
        val marmot =
            lifecycleMarmot(
                failLeave,
                failDelete,
                deleteTransportFailures,
                commitBeforeTransportFailure,
                calls,
                sendResult,
                leaveConfirmed,
                soleMember,
                leaveResultHook,
                groupRecord,
                failRosterRead,
                missingProjection,
            )
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(appState, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        val conversationController = ConversationController(appState = appState, initialGroup = groupRecord)
        if (attachConversationController) appState.attachConversationController(conversationController)
        return LifecycleFixture(appState, calls, conversationController, groupRecord)
    }

    /** Retains one manual expansion and returns the exact value expected after a failed commit. */
    protected fun retainExpansion(
        appState: WhiteNoiseAppState,
        groupIdHex: String = GROUP_ID,
        draftGeneration: Long = 1L,
    ): RetainedComposerExpansion =
        RetainedComposerExpansion(RetainedComposerExpansionMode.Manual, 240f).also { preference ->
            appState.composerExpansionStateRetention.update(
                accountRef = ACCOUNT_REF,
                groupIdHex = groupIdHex,
                preference = preference,
                draftGeneration = draftGeneration,
            )
        }

    /**
     * Implements only the native lifecycle calls exercised by these production controller paths,
     * one scripted branch per Marmot call the send path makes.
     */
    @Suppress("UNCHECKED_CAST", "CyclomaticComplexMethod")
    protected fun lifecycleMarmot(
        failLeave: Boolean,
        failDelete: Boolean,
        deleteTransportFailures: Int,
        commitBeforeTransportFailure: Boolean,
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
        leaveConfirmed: Boolean,
        soleMember: Boolean,
        leaveResultHook: () -> Unit,
        groupRecord: AppGroupRecordFfi,
        failRosterRead: Boolean,
        missingProjection: MissingProjection,
    ): MarmotInterface {
        var localGroupPresent = true
        var left = false
        val projection = LifecycleGroupProjection(groupRecord, soleMember, failRosterRead, missingProjection)
        return Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name.substringBefore('-')) {
                "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                "selectedMessageDraft" -> SelectedMessageDraftFfi(emptyDraftRevision, calls.readSelectedDraft())
                "localSendStatus" -> readLocalSendStatus(calls, arguments)
                "sendTextWithClientToken" -> tokenTextSend(arguments, calls, sendResult)
                "replyToMessageWithClientToken" -> tokenReplySend(arguments, calls, sendResult)
                "sendText" -> calls.legacySend.incrementAndGet().let { countedSendResult(calls, sendResult) }
                "groupMembers" -> if (soleMember) members().take(1) else members()
                "groupRoster" -> lifecycleGroupRoster(groupRecord, calls.leave.get() > 0)
                "groupDetails", "promoteAdminDetailed", "selfDemoteAdminDetailed", "groupManagementState" ->
                    lifecycleAdminCommand(method.name.substringBefore('-'), projection, calls, arguments)
                "listMedia" -> emptyList<Any>()
                "catchUpAccounts" -> Unit
                "chatListRow" -> lifecycleProjectionRow(projection, calls, localGroupPresent, left, arguments)
                "chatList" -> readLifecycleChatRows(calls, localGroupPresent, left)
                "leaveGroup" -> {
                    calls.order.add("leave")
                    calls.leave.incrementAndGet()
                    if (failLeave) {
                        failNativeCall(arguments, IllegalStateException("leave rejected"))
                    } else {
                        left = leaveConfirmed
                        leaveResultHook()
                        successfulSendSummary().copy(messageIds = listOf("leave-commit"))
                    }
                }
                "deleteGroupLocal" -> {
                    calls.order.add("delete")
                    val attempt = calls.delete.incrementAndGet()
                    calls.onDeleteAttempt()
                    if (failDelete) {
                        failNativeCall(arguments, IllegalStateException("delete rejected"))
                    } else if (attempt <= deleteTransportFailures) {
                        if (commitBeforeTransportFailure) localGroupPresent = false
                        failNativeCall(arguments, MarmotKitException.TransportClosed())
                    } else {
                        localGroupPresent = false
                        true
                    }
                }
                "forgetGroupLocal" -> {
                    calls.order.add("forget")
                    localGroupPresent = false
                    true
                }
                "toString" -> "ComposerExpansionLifecycleMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> scriptedMarkdown(method.name, calls)
            }
        } as MarmotInterface
    }

    protected fun lifecycleGroupRoster(
        group: AppGroupRecordFfi,
        leaveAccepted: Boolean,
    ) = conversationTimelineGroupRoster().copy(
        groupIdHex = group.groupIdHex,
        selfMembership = if (leaveAccepted) SelfMembershipFfi.LEFT else group.selfMembership,
    )

    protected fun readLifecycleChatRows(
        calls: LifecycleCalls,
        present: Boolean,
        left: Boolean,
    ): List<ChatListRowFfi> {
        calls.chatList.incrementAndGet()
        return lifecycleChatRows(present, left)
    }

    protected class LifecycleGroupProjection(
        var group: AppGroupRecordFfi,
        val soleMember: Boolean,
        val failRosterRead: Boolean,
        val missing: MissingProjection,
    )

    protected fun lifecycleAdminCommand(
        method: String,
        projection: LifecycleGroupProjection,
        calls: LifecycleCalls,
        arguments: Array<out Any?>?,
    ): Any =
        when (method) {
            "groupManagementState" -> lifecycleGroupMutation(projection.group, projection.soleMember).managementState
            "groupDetails" -> {
                if (projection.missing.returnsUnknownGroup) {
                    val target = if (projection.missing == MissingProjection.UNKNOWN_GROUP) GROUP_ID else OTHER_GROUP
                    failNativeCall(arguments, MarmotKitException.UnknownGroup(target))
                } else if (projection.failRosterRead) {
                    failNativeCall(arguments, IllegalStateException("roster unavailable"))
                } else {
                    lifecycleGroupDetails(projection.group, projection.soleMember)
                }
            }
            "promoteAdminDetailed" -> {
                calls.order.add("promote")
                projection.group = projection.group.copy(admins = projection.group.admins + (arguments!![2] as String))
                lifecycleGroupMutation(projection.group, projection.soleMember)
            }
            else -> {
                calls.order.add("demote")
                projection.group =
                    projection.group.copy(admins = projection.group.admins.filterNot { it == ACCOUNT_ID })
                lifecycleGroupMutation(projection.group, projection.soleMember)
            }
        }

    protected fun lifecycleProjectionRow(
        projection: LifecycleGroupProjection,
        calls: LifecycleCalls,
        present: Boolean,
        left: Boolean,
        arguments: Array<out Any?>?,
    ): ChatListRowFfi? {
        calls.chatListRow.incrementAndGet()
        calls.onChatListRow()
        return if (projection.missing != MissingProjection.NONE && !left) {
            null
        } else {
            lifecycleChatRows(present, left)
                .firstOrNull { it.groupIdHex == arguments?.get(1) }
                ?.copy(
                    selfMembership = if (left) SelfMembershipFfi.LEFT else projection.group.selfMembership,
                    leaveRequestPending = projection.group.leaveRequestPending,
                    leaveRequestedAtMs = projection.group.leaveRequestedAtMs,
                    leaveBlocked = projection.group.leaveBlocked,
                )
        }
    }

    /** Reads a prompt without any mentions once a test scripts it, and refuses every other native call. */
    private fun scriptedMarkdown(
        method: String,
        calls: LifecycleCalls,
    ): Any {
        val onParse =
            calls.onParseMarkdown?.takeIf { method.startsWith("parseMarkdown") }
                ?: throw UnsupportedOperationException("Unexpected Marmot call: $method")
        onParse()
        return EMPTY_MARKDOWN_DOCUMENT
    }

    protected fun acceptedTextSend(
        arguments: Array<out Any?>?,
        summary: SendSummaryFfi,
    ): LocalSendAcceptanceFfi =
        LocalSendAcceptanceFfi(
            clientToken = arguments!![3] as String,
            messageIdHex = summary.messageIds.single(),
        )

    /** Records a localSendStatus probe and returns the fixture's configured status for the client token. */
    private fun readLocalSendStatus(
        calls: LifecycleCalls,
        arguments: Array<out Any?>?,
    ): LocalSendStatusFfi? {
        calls.localSendStatusReads.incrementAndGet()
        return calls.localSendStatus(arguments?.getOrNull(2) as? String)
    }

    /** Scripts token reply admissions, capturing the exact reply event id passed to MDK. */
    protected fun tokenReplySend(
        arguments: Array<out Any?>?,
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
    ): Any {
        calls.replyTargets += arguments!![2] as String
        calls.sendTokens += arguments[4] as String
        calls.onTokenSendAttempt()
        return if (calls.tokenSend.incrementAndGet() <= calls.tokenSendTransportFailures) {
            failNativeCall(arguments, MarmotKitException.TransportClosed())
        } else {
            LocalSendAcceptanceFfi(
                clientToken = arguments[4] as String,
                messageIdHex = countedSendResult(calls, sendResult).messageIds.single(),
            )
        }
    }

    /** Scripts token admissions: the configured leading attempts close the transport, later ones are accepted. */
    protected fun tokenTextSend(
        arguments: Array<out Any?>?,
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
    ): Any {
        calls.sendTokens += arguments!![3] as String
        calls.onTokenSendAttempt()
        return if (calls.tokenSend.incrementAndGet() <= calls.tokenSendTransportFailures) {
            failNativeCall(arguments, MarmotKitException.TransportClosed())
        } else {
            acceptedTextSend(arguments, countedSendResult(calls, sendResult))
        }
    }

    protected fun countedSendResult(
        calls: LifecycleCalls,
        sendResult: () -> SendSummaryFfi,
    ): SendSummaryFfi {
        calls.send.incrementAndGet()
        return sendResult()
    }

    /** Completes one reflected suspend call with the requested native failure. */
    @Suppress("UNCHECKED_CAST")
    protected fun failNativeCall(
        arguments: Array<out Any?>?,
        failure: Throwable,
    ): Any {
        (arguments!!.last() as Continuation<Any?>).resumeWithException(failure)
        return COROUTINE_SUSPENDED
    }

    protected fun lifecycleChatRows(
        present: Boolean,
        left: Boolean,
    ): List<ChatListRowFfi> =
        if (present) {
            listOf(groupRow().copy(selfMembership = if (left) SelfMembershipFfi.LEFT else SelfMembershipFfi.MEMBER))
        } else {
            emptyList()
        }

    /** Creates a signed-in local account matching the self member returned by the native fixture. */
    protected fun account() = StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)

    protected fun lifecycleGroupMutation(
        group: AppGroupRecordFfi,
        soleMember: Boolean,
    ) = GroupMutationResultFfi(
        summary = successfulSendSummary(),
        details = lifecycleGroupDetails(group, soleMember),
        managementState =
            GroupManagementStateFfi(
                myAccountIdHex = ACCOUNT_ID,
                isSelfAdmin = ACCOUNT_ID in group.admins,
                isLastAdmin = group.admins == listOf(ACCOUNT_ID),
                canInvite = ACCOUNT_ID in group.admins,
                canLeave = ACCOUNT_ID !in group.admins,
                requiresSelfDemoteBeforeLeave = ACCOUNT_ID in group.admins,
                leaveRequestPending = false,
                leaveRequestedAtMs = null,
                leaveBlocked = false,
                canCancelLeave = false,
                lifecycleState = GroupLifecycleStateFfi.STABLE,
                disbandingEnabled = false,
                disbanding = false,
                canEnableDisbanding = false,
                canDisband = false,
                disbandingBlockers = emptyList(),
                disbandRequest = null,
                memberActions = emptyList(),
            ),
    )

    /** Authoritative native details agree on roles, local identity and MLS member count. */
    protected fun lifecycleGroupDetails(
        groupRecord: AppGroupRecordFfi,
        soleMember: Boolean,
    ): GroupDetailsFfi {
        val roster = if (soleMember) members().take(1) else members()
        return GroupDetailsFfi(
            group = groupRecord,
            members =
                roster.map { member ->
                    GroupMemberDetailsFfi(
                        memberIdHex = member.memberIdHex,
                        account = member.account,
                        local = member.local,
                        isAdmin = member.memberIdHex in groupRecord.admins,
                        isSelf = member.memberIdHex == ACCOUNT_ID,
                        npub = "npub-${member.memberIdHex}",
                        displayName = null,
                    )
                },
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = GROUP_ID,
                    protocolProfile = AppProtocolProfileFfi.LEGACY,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 0uL,
                    memberCount = roster.size.toUInt(),
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
        )
    }

    /** Supplies a non-sole-member roster so leave uses the real remote commit path. */
    protected fun members() =
        listOf(
            AppGroupMemberRecordFfi(memberIdHex = ACCOUNT_ID, account = ACCOUNT_REF, local = true),
            AppGroupMemberRecordFfi(memberIdHex = PEER_ID, account = null, local = false),
        )

    /** Both native read surfaces see the same writes. An unwritten draft must never pass the reservation. */
    protected fun mountedFixture(
        sendResult: () -> SendSummaryFfi = ::successfulSendSummary,
        gateway: InMemoryMessageDraftGateway = InMemoryMessageDraftGateway(matchGroupId = true),
    ): LifecycleFixture {
        val drafts = MessageDraftRepository(gateway, EditorSessionStore(LifecycleEditorStrings), Dispatchers.Unconfined)
        val fixture = fixture(drafts = drafts, sendResult = sendResult)
        fixture.calls.onSelectedDraftRead = {
            fixture.calls.selectedDraft =
                gateway.read(ACCOUNT_REF, GROUP_ID)?.let { save ->
                    SelectedMessageDraftContentFfi(
                        GROUP_ID,
                        save.content,
                        save.replyToMessageIdHex,
                        save.mediaAttachments.map {
                            SelectedMessageDraftAttachmentFfi(
                                it.id,
                                it.fileName,
                                it.mediaType,
                                it.plaintext.size.toULong(),
                                it.dim,
                                it.thumbhash,
                                it.durationSeconds,
                                it.waveformSamples,
                            )
                        },
                        save.createdAtMs,
                        save.updatedAtMs,
                    )
                }
        }
        return fixture
    }

    /** Wraps an injected repository whose successful draft delete cannot invoke Marmot. */
    protected fun draftRepository(failDelete: Boolean = false) =
        MessageDraftRepository(
            gateway =
                if (failDelete) {
                    object : MessageDraftGateway by EmptyDraftGateway {
                        override fun read(
                            accountRef: String,
                            groupIdHex: String,
                        ): MessageDraftFfi =
                            EmptyDraftGateway.save(
                                accountRef,
                                groupIdHex,
                                "persisted draft",
                                null,
                                emptyList(),
                            )

                        override fun delete(
                            accountRef: String,
                            groupIdHex: String,
                        ): Unit = throw IllegalStateException("draft deletion rejected")
                    }
                } else {
                    EmptyDraftGateway
                },
            editorSessions = EditorSessionStore(LifecycleEditorStrings),
            ioDispatcher = Dispatchers.Unconfined,
        )

    /** Holds the production state and seeds one real chat-list controller route. */
    protected class LifecycleFixture(
        val appState: WhiteNoiseAppState,
        val calls: LifecycleCalls,
        val conversationController: ConversationController,
        val groupRecord: AppGroupRecordFfi,
    ) {
        /** Seeds the actual chat-list projection required by its leave and delete actions. */
        fun seededChatsController(): ChatsController =
            ChatsController(
                appState = appState,
                initialAccountRef = ACCOUNT_REF,
                memberSnapshotLoader = { _, _ -> emptyList() },
            ).also { controller ->
                controller.setChatListVisible(false)
                controller.applyChatListRow(groupRow())
                controller.applyLocalGroupUpdate(groupRecord)
                controller.setChatListVisible(true)
            }

        fun expansion(group: String) = appState.composerExpansionStateRetention.preferenceFor(ACCOUNT_REF, group)
    }

    /** Counts authoritative native mutations so false results cannot pass via an earlier guard. */
    protected class LifecycleCalls {
        var selectedDraft: SelectedMessageDraftContentFfi? = null
        var onSelectedDraftRead: () -> Unit = {}
        var onChatListRow: () -> Unit = {}
        var onDeleteAttempt: () -> Unit = {}
        var onTokenSendAttempt: () -> Unit = {}
        var onParseMarkdown: (() -> Unit)? = null
        var localSendStatus: (String?) -> LocalSendStatusFfi? = { null }
        val order = mutableListOf<String>()
        val send = AtomicInteger()
        val tokenSend = AtomicInteger()
        val legacySend = AtomicInteger()
        var tokenSendTransportFailures = 0
        val sendTokens = mutableListOf<String>()
        val replyTargets = mutableListOf<String>()
        val localSendStatusReads = AtomicInteger()
        val leave = AtomicInteger()
        val delete = AtomicInteger()
        val chatList = AtomicInteger()
        val chatListRow = AtomicInteger()

        /** Names the saved draft after a test has done what must happen just before that read. */
        fun readSelectedDraft(): SelectedMessageDraftContentFfi? {
            onSelectedDraftRead()
            return selectedDraft
        }
    }

    protected companion object {
        const val ACCOUNT_REF = "account-a"
        val ACCOUNT_ID = "a1".repeat(32)
        val PEER_ID = "b2".repeat(32)
        const val GROUP_ID = "group-a"
        const val OTHER_GROUP = "group-b"
        const val REPLY_MESSAGE_ID = "reply-message"
        val CONFIRMED_REPLY_MESSAGE_ID = "c3".repeat(32)
        val OTHER_CONFIRMED_REPLY_MESSAGE_ID = "d4".repeat(32)

        /** Builds the one stable group used by both leave and delete controller routes. */
        fun group() =
            StateRecords.groupRecord(
                groupIdHex = GROUP_ID,
                endpoint = "endpoint",
                name = "Group",
                admins = listOf(PEER_ID),
                nostrGroupIdHex = "nostr-group",
            )

        /** Mirrors the stable row consumed by the production chat-list mutation methods. */
        fun groupRow() =
            StateRecords.chatListRow(
                groupIdHex = GROUP_ID,
                title = "Group",
                groupName = "Group",
                conversationCreatedAt = 1uL,
                activitySortAt = 1uL,
                conversationKind = ChatConversationKindFfi.GROUP,
            )

        /** Supplies the encrypted-media component required by current group records. */
        fun encryptedMedia() = StateRecords.encryptedMedia()
    }

    /** Empty draft gateway keeps lifecycle tests focused on group commit ordering. */
    protected object EmptyDraftGateway : MessageDraftGateway {
        /** Reports no MDK draft before group removal. */
        override fun read(
            accountRef: String,
            groupIdHex: String,
        ): MessageDraftFfi? = null

        /** Echoes a requested draft for interface completeness; lifecycle tests never call this path. */
        override fun save(
            accountRef: String,
            groupIdHex: String,
            content: String,
            replyToMessageIdHex: String?,
            mediaAttachments: List<MessageDraftAttachmentFfi>,
        ) = MessageDraftFfi(
            groupIdHex = groupIdHex,
            content = content,
            replyToMessageIdHex = replyToMessageIdHex,
            mediaAttachments = mediaAttachments,
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )

        /** Accepts the production pre-removal draft cleanup. */
        override fun delete(
            accountRef: String,
            groupIdHex: String,
        ) = Unit

        /** Reports no draft summaries outside the removed conversation. */
        override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
    }

    /** Empty in-memory persistence avoids test coupling to encrypted editor storage. */
    protected object LifecycleEditorStrings : EditorStringStore {
        /** Starts without any retained editor sessions. */
        override fun readAll(): Map<String, String> = emptyMap()

        /** Accepts the empty replacement set used during lifecycle cleanup. */
        override fun replaceAll(values: Map<String, String>): Boolean = true

        /** Clears the already-empty fixture store. */
        override fun clear() = Unit
    }

    /** Empty legacy persistence keeps this lifecycle suite independent of disk state. */
    protected object LifecycleDraftPersistence : DraftPersistence {
        /** Starts without legacy lifecycle drafts. */
        override fun read(): Map<String, String> = emptyMap()

        /** Ignores legacy writes while the in-memory draft store remains observable. */
        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    /** MDK 0.10.0 sends read the selected draft first; these cases have none, so the direct send path is taken. */
    protected val emptyDraftRevision: MessageDraftRevisionFfi by lazy {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, MessageDraftRevisionFfi::class.java)
            as MessageDraftRevisionFfi
    }
}
