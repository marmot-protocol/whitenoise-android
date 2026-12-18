package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.MAX_OUTGOING_MESSAGE_CHARACTERS
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.acceptedPendingSummary
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.pendingVideo
import dev.ipf.whitenoise.android.ui.conversation.ConversationMediaSender
import dev.ipf.whitenoise.android.ui.conversation.DocumentReadOutcome
import dev.ipf.whitenoise.android.ui.conversation.seedPreparedAttachments
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class AgentMessageTargetSendTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clearPreferences() {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun directChatsNeverApplyPersistedAgentTarget() {
        assertFalse(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = true,
                membersLoaded = true,
                members = listOf(member(AGENT_A)),
            ),
        )
    }

    @Test
    fun unloadedOrEmptyRosterPreservesTargetUntilCommittedRosterArrives() {
        assertTrue(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = false,
                membersLoaded = false,
                members = listOf(member(AGENT_B)),
            ),
        )
        assertTrue(isGroupMemberTarget(AGENT_A, isDirect = false, membersLoaded = true, members = emptyList()))
    }

    @Test
    fun loadedRosterRequiresTargetToStillBeGroupMember() {
        assertTrue(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = false,
                membersLoaded = true,
                members = listOf(member(AGENT_A.uppercase()), member(AGENT_B)),
            ),
        )
        assertFalse(
            isGroupMemberTarget(
                targetHex = AGENT_A,
                isDirect = false,
                membersLoaded = true,
                members = listOf(member(AGENT_B)),
            ),
        )
    }

    @Test
    fun detachedDictationFailsClosedOnMissingRowOrEmptyRoster() {
        assertFalse(
            isDetachedGroupMemberTarget(
                targetHex = AGENT_A,
                rowPresent = false,
                isDirect = false,
                members = listOf(member(AGENT_A)),
            ),
        )
        assertFalse(
            isDetachedGroupMemberTarget(
                targetHex = AGENT_A,
                rowPresent = true,
                isDirect = false,
                members = emptyList(),
            ),
        )
        assertTrue(
            isDetachedGroupMemberTarget(
                targetHex = AGENT_A,
                rowPresent = true,
                isDirect = false,
                members = listOf(member(AGENT_A), member(AGENT_B)),
            ),
        )
    }

    @Test
    fun sendConversationTextAddressesOnceAndSkipsEditsOverLimitAndDepartedAgents() =
        runTest {
            val sent = mutableListOf<String>()
            val edited = mutableListOf<String>()
            val appState = testAppState(FakeMarmotFixture(members = listOf(member(VIEWER), member(AGENT_A))))
            appState.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)
            val controller =
                groupController(
                    appState = appState,
                    members = listOf(viewerMember(), member(AGENT_A)),
                    sent = sent,
                    edited = edited,
                ).apply { membersVerified = true }
            appState.attachConversationController(controller)
            try {
                assertTrue(appState.sendConversationText(controller, "check the build"))
                assertTrue(appState.sendConversationText(controller, "@$AGENT_NPUB already mentioned"))
                val nearLimit = "a".repeat(MAX_OUTGOING_MESSAGE_CHARACTERS - 5)
                assertFalse(appState.sendConversationText(controller, nearLimit))
                val dictation =
                    dictationRequest(
                        payload = "dictated while mounted",
                        expectedDraftRevision = appState.composerDraftGeneration(ACCOUNT, GROUP),
                    )
                assertTrue(appState.sendDictationTranscriptIfOriginUnchanged(dictation))
                controller.editingMessageId = "11".repeat(32)
                assertFalse(appState.sendConversationText(controller, "edited body"))
                controller.editingMessageId = null
                controller.members = listOf(viewerMember())
                assertTrue(appState.sendConversationText(controller, "after departure"))

                assertEquals(
                    listOf(
                        "@$AGENT_NPUB check the build",
                        "@$AGENT_NPUB already mentioned",
                        "@$AGENT_NPUB dictated while mounted",
                        "after departure",
                    ),
                    sent,
                )
                assertEquals(listOf("edited body"), edited)
            } finally {
                appState.detachConversationController(controller)
                controller.onCleared()
            }
        }

    /** A cached npub addresses an attachment caption within the tap; a departed agent is not mentioned. */
    @Test
    fun attachmentCaptionsAreAddressedToTheTargetedAgentWithinTheTap() {
        val appState = testAppState(FakeMarmotFixture(members = listOf(member(VIEWER), member(AGENT_A))))
        appState.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)
        val controller =
            groupController(appState, listOf(viewerMember(), member(AGENT_A)), mutableListOf(), mutableListOf())
                .apply { membersVerified = true }
        appState.attachConversationController(controller)
        try {
            appState.profiles.npubs.put(AGENT_A, AGENT_NPUB)
            val captions = mutableListOf<String>()
            val results = mutableListOf<Boolean>()
            for (caption in listOf("look at this", "", "@$AGENT_NPUB already named")) {
                appState.sendAgentAddressedCaption(
                    controller,
                    ComposerAgentPrompt(caption),
                    { results += it },
                    captions::add,
                )
            }
            controller.members = listOf(viewerMember())
            appState.sendAgentAddressedCaption(
                controller,
                ComposerAgentPrompt("after departure"),
                { results += it },
                captions::add,
            )

            // A cached npub sends synchronously, so the caption leaves with the tap that sent it.
            assertEquals(
                listOf("@$AGENT_NPUB look at this", "", "@$AGENT_NPUB already named", "after departure"),
                captions,
            )
            assertTrue(results.isEmpty())
        } finally {
            appState.detachConversationController(controller)
            controller.onCleared()
        }
    }

    /**
     * Keyboard Send and dictation Send both reach `confirmAndSend`, so it must address the caption after PDF consent,
     * when an agent who left during the dialog is no longer a member, and send only the addressed caption.
     */
    @Test
    fun stagedAttachmentSendAddressesTheCaptionAfterConsent() {
        val body =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/ConversationStagedAttachments.kt")
                .functionBody("confirmAndSend")
        val consent = body.indexOf("confirmThen(")
        val addressing = body.indexOf("sendAgentAddressedCaption(")
        assertTrue("confirmAndSend must ask for PDF consent", consent >= 0)
        assertTrue("the caption must be addressed after PDF consent", addressing > consent)
        assertTrue(
            "only the addressed caption may be sent",
            "sendWithCaption(addressed," in body.substring(addressing),
        )
        assertFalse("the typed caption must never be sent unaddressed", "sendWithCaption(caption" in body)
    }

    /** Pending every-message changes hold typed and dictated plain text before either send path accepts it. */
    @Test
    fun pendingEveryMessageModelPreservesTypedAndDictatedDraftBeforeSessionObservation() =
        runTest {
            val sent = mutableListOf<String>()
            val members = listOf(viewerMember(), member(AGENT_A))
            val fixture = FakeMarmotFixture(members)
            val appState = testAppState(fixture)
            val controller = groupController(appState, members, sent, mutableListOf()).apply { membersVerified = true }
            val progress = controller.retainedAgentRequestProgress()
            val change =
                AgentModelChange(
                    AgentRequestTarget(CONFIRMED_ID, AGENT_A, isSession = true),
                    session = "session",
                    value = "new-model",
                    token = "test-request",
                )
            val draft = "typed draft"
            appState.setDraft(ACCOUNT, GROUP, TextFieldValue(draft), textChanged = true)
            appState.attachConversationController(controller)
            var optimistic = false
            var rejected = 0
            val dictation =
                dictationRequest("spoken prompt", appState.composerDraftGeneration(ACCOUNT, GROUP)) {
                    rejected += 1
                }.copy(expectedDraftText = draft)
            try {
                progress.beginModelChange(change, answersUnaddressed = true)
                val accepted =
                    appState.sendConversationText(
                        controller,
                        draft,
                        onPresentationAccepted = { optimistic = true },
                    )
                assertFalse(accepted)

                progress.beginModelChange(change, answersUnaddressed = true)
                assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(dictation))
            } finally {
                appState.detachConversationController(controller)
                controller.onCleared()
            }

            val detachedProgress = appState.retainedConversationStates.agentRequestProgress(ACCOUNT, GROUP)
            detachedProgress.beginModelChange(change, answersUnaddressed = true)
            assertFalse(appState.sendDictationTranscriptIfOriginUnchanged(dictation))
            assertEquals(2, rejected)
            assertFalse(optimistic)
            assertTrue(sent.isEmpty())
            assertTrue(fixture.sentTexts.isEmpty())
            assertEquals(draft, appState.draftFor(ACCOUNT, GROUP))
        }

    @Test
    fun sendDetachedDictationAddressesGroupRefusesOverLimitAndSkipsDepartedAgent() =
        runTest {
            val fixture = FakeMarmotFixture(members = listOf(member(VIEWER), member(AGENT_A)))
            val appState = testAppState(fixture)
            appState.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)

            assertTrue(appState.sendDetachedDictationText(dictationRequest("spoken prompt")))

            var rejected = 0
            val nearLimit = "a".repeat(MAX_OUTGOING_MESSAGE_CHARACTERS - 5)
            val overLimitAccepted =
                appState.sendDetachedDictationText(
                    dictationRequest(nearLimit, onRejected = { rejected += 1 }),
                )
            assertFalse(overLimitAccepted)
            assertEquals(1, rejected)

            fixture.members = listOf(member(VIEWER))
            assertTrue(appState.sendDetachedDictationText(dictationRequest("after departure")))

            assertEquals(
                listOf("@$AGENT_NPUB spoken prompt", "after departure"),
                fixture.sentTexts,
            )
        }

    /** A model picked during an attachment upload holds publication and leaves the same media available to Retry. */
    @Test
    fun stagedCaptionChecksTheModelAgainAfterUpload() =
        runTest {
            val members = listOf(viewerMember(), member(AGENT_A))
            val fixture = FakeMarmotFixture(members)
            val appState = testAppState(fixture)
            val uploadStarted = CompletableDeferred<Unit>()
            val finishUpload = CompletableDeferred<Unit>()
            val captions = mutableListOf<String?>()
            var uploads = 0
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = agentGroupRecord(),
                    initialMemberSnapshot = GroupMemberSnapshot(members),
                    markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
                    mediaUploader = { _, _, request ->
                        uploads += 1
                        uploadStarted.complete(Unit)
                        finishUpload.await()
                        acceptedUploadResult(request.attachments.size)
                    },
                    mediaPublisher = { _, _, _, caption ->
                        captions += caption
                        acceptedPendingSummary()
                    },
                ).apply { membersVerified = true }
            val sender = ConversationMediaSender(appState, controller, context, onRevealSent = {})
            val prepared =
                ConversationMediaSender.PreparedStagedAttachments(
                    images = listOf(pendingVideo()),
                    documents = DocumentReadOutcome(emptyList(), emptySet(), albumOverflowed = false, totalBytes = 0L),
                    imageOverflowed = false,
                    visualFailureToast = 0,
                )
            try {
                val seeded = sender.seedPreparedAttachments(prepared, "caption", 0L, null, 0L).single()
                val upload = async(start = CoroutineStart.UNDISPATCHED) { controller.uploadQueued(seeded) }
                uploadStarted.await()
                val progress = controller.retainedAgentRequestProgress()
                val selection = AgentModelChange(AgentRequestTarget("row", AGENT_A, true), "session", "B", "token")
                progress.beginModelChange(selection, answersUnaddressed = true)
                finishUpload.complete(Unit)
                upload.await()

                assertTrue(captions.isEmpty())
                assertEquals(1, fixture.modelSessionReads.get())
                val held = controller.timeline.single()
                assertEquals(MessageStatus.Failed, held.status)
                assertEquals("caption", held.record.plaintext)

                progress.finishModelPrompt(requireNotNull(progress.modelChange(AGENT_A)))
                controller.retryFailedSend(held)
                assertEquals(listOf("caption"), captions)
                assertEquals(1, uploads)
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun sendDetachedDictationPreservesDraftTypedDuringAgentLookup() =
        runTest {
            val lookups =
                listOf(
                    CountDownLatch(1) to CountDownLatch(1),
                    CountDownLatch(1) to CountDownLatch(1),
                )
            val lookupIndex = AtomicInteger(0)
            val fixture =
                FakeMarmotFixture(
                    members = listOf(member(VIEWER), member(AGENT_A)),
                    onMembersLookup = {
                        val (started, release) = lookups[lookupIndex.getAndIncrement()]
                        started.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                    },
                )
            val appState = testAppState(fixture)
            appState.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)
            appState.setDraft(ACCOUNT, GROUP, TextFieldValue(""), textChanged = true)

            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendDetachedDictationText(dictationRequest("spoken prompt"))
                }
            assertTrue("detached lookup must enter marmotIo", lookups[0].first.await(5, TimeUnit.SECONDS))
            appState.setDraft(ACCOUNT, GROUP, TextFieldValue("typed while looking up"), textChanged = true)
            lookups[0].second.countDown()

            assertTrue(send.await())
            assertEquals(listOf("@$AGENT_NPUB spoken prompt"), fixture.sentTexts)
            assertEquals("typed while looking up", appState.draftFor(ACCOUNT, GROUP))

            val blockedMidLookup =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendDetachedDictationText(dictationRequest("blocked during lookup"))
                }
            assertTrue("second lookup must enter marmotIo", lookups[1].first.await(5, TimeUnit.SECONDS))
            appState.runtimeMirrors.blocks.install(
                BlockListSnapshotFfi(
                    revision = 2uL,
                    users = listOf(BlockedUserFfi(AGENT_A, isPrivate = false, createdAtMs = 1L)),
                ),
                accountRef = ACCOUNT,
            )
            lookups[1].second.countDown()

            assertTrue(blockedMidLookup.await())
            assertEquals(listOf("@$AGENT_NPUB spoken prompt", "blocked during lookup"), fixture.sentTexts)
        }

    @Test
    fun blockingSelectedAgentSendsComposerAndDictationTextAsTyped() =
        runTest {
            val sent = mutableListOf<String>()
            val fixture = FakeMarmotFixture(members = listOf(member(VIEWER), member(AGENT_A)))
            val appState = testAppState(fixture)
            appState.agentMessageTargetPreferences.updateTarget(ACCOUNT, GROUP, AGENT_A)
            val controller =
                groupController(
                    appState = appState,
                    members = listOf(viewerMember(), member(AGENT_A)),
                    sent = sent,
                    edited = mutableListOf(),
                ).apply { membersVerified = true }
            appState.attachConversationController(controller)
            try {
                assertTrue(appState.sendConversationText(controller, "before block"))
                assertTrue(appState.sendDetachedDictationText(dictationRequest("dictated before block")))

                appState.runtimeMirrors.blocks.install(
                    BlockListSnapshotFfi(
                        revision = 2uL,
                        users = listOf(BlockedUserFfi(AGENT_A, isPrivate = false, createdAtMs = 1L)),
                    ),
                    accountRef = ACCOUNT,
                )
                assertTrue(appState.sendConversationText(controller, "after block"))
                assertTrue(appState.sendDetachedDictationText(dictationRequest("dictated after block")))

                appState.runtimeMirrors.blocks.stop()
                assertTrue(appState.sendConversationText(controller, "while unbound"))
                assertTrue(appState.sendDetachedDictationText(dictationRequest("dictated while unbound")))

                assertEquals(listOf("@$AGENT_NPUB before block", "after block", "while unbound"), sent)
                assertEquals(
                    listOf(
                        "@$AGENT_NPUB dictated before block",
                        "dictated after block",
                        "dictated while unbound",
                    ),
                    fixture.sentTexts,
                )
            } finally {
                appState.detachConversationController(controller)
                controller.onCleared()
            }
        }

    private fun testAppState(fixture: FakeMarmotFixture): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { VIEWER },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = VIEWER)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", fixture.proxy()),
        ).also { state ->
            state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(revision = 1uL, users = emptyList()), ACCOUNT)
        }

    private fun groupController(
        appState: WhiteNoiseAppState,
        members: List<AppGroupMemberRecordFfi>,
        sent: MutableList<String>,
        edited: MutableList<String>,
    ): ConversationController =
        ConversationController(
            appState = appState,
            initialGroup = agentGroupRecord(),
            initialMemberSnapshot = GroupMemberSnapshot(members),
            markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
            textPublisher = { _, _, _, text ->
                sent += text
                StateRecords.sendSummary(messageIds = listOf(CONFIRMED_ID))
            },
            messageEditPublisher = { _, _, _, text -> edited += text },
        )

    /** Creates the same group record for both text and media send fixtures. */
    private fun agentGroupRecord() =
        StateRecords.groupRecord(
            groupIdHex = GROUP,
            profilePresent = true,
            name = "Agent group",
            admins = listOf(VIEWER),
            relays = listOf("wss://relay.example"),
            nostrGroupIdHex = "04".repeat(32),
            selfMembership = SelfMembershipFfi.MEMBER,
        )

    private fun dictationRequest(
        payload: String,
        expectedDraftRevision: Long = 0L,
        onRejected: () -> Unit = {},
    ) = ConversationDictationSendRequest(
        accountRef = ACCOUNT,
        groupIdHex = GROUP,
        expectedDraftRevision = expectedDraftRevision,
        expectedDraftText = "",
        payload = payload,
        onDispatchRejectedBeforeTransport = onRejected,
    )

    private class FakeMarmotFixture(
        var members: List<AppGroupMemberRecordFfi>,
        private val onMembersLookup: () -> Unit = {},
    ) {
        val sentTexts = mutableListOf<String>()
        val modelSessionReads = AtomicInteger()
        private val draftRevision = draftRevisionStub()

        fun proxy(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (val name = method.name.substringBefore('-')) {
                    "toString" -> "agent-target-send-fixture"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "localSendStatus" -> null
                    "timelineMessages" -> timelineMessages(args!![1] as TimelineMessageQueryFfi)
                    "npub" -> AGENT_NPUB
                    "chatListRow" ->
                        StateRecords.chatListRow(
                            groupIdHex = GROUP,
                            groupName = "Agent group",
                            conversationKind = ChatConversationKindFfi.GROUP,
                        )
                    "groupMembers" -> {
                        onMembersLookup()
                        members
                    }
                    "selectedMessageDraft" -> SelectedMessageDraftFfi(draftRevision, null)
                    "sendTextWithClientToken" -> {
                        sentTexts += args!![2] as String
                        LocalSendAcceptanceFfi(clientToken = args[3] as String, messageIdHex = CONFIRMED_ID)
                    }
                    "deleteMessageDraft", "clearMessageDraft" -> Unit
                    else -> error("Unexpected Marmot call: $name")
                }
            } as MarmotInterface

        private fun timelineMessages(query: TimelineMessageQueryFfi): TimelinePageFfi {
            if (query.sender == AGENT_A) modelSessionReads.incrementAndGet()
            return TimelinePageFfi(emptyList(), hasMoreBefore = false, hasMoreAfter = false)
        }
    }

    private fun member(hex: String) = AppGroupMemberRecordFfi(hex, null, false)

    private fun viewerMember() = AppGroupMemberRecordFfi(VIEWER, ACCOUNT, true)

    private companion object {
        const val ACCOUNT = "alice"
        val VIEWER = "01".repeat(32)
        val GROUP = "b2".repeat(32)
        val AGENT_A = "aa".repeat(32)
        val AGENT_B = "bb".repeat(32)
        val CONFIRMED_ID = "c3".repeat(32)
        const val AGENT_NPUB = "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        fun draftRevisionStub(): MessageDraftRevisionFfi {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, MessageDraftRevisionFfi::class.java) as MessageDraftRevisionFfi
        }
    }
}
