package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelectedMessageDraftFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentQuestion
import dev.ipf.whitenoise.android.core.agent.AgentQuestionAnswer
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.notifications.NotificationReplyCompletionStore
import dev.ipf.whitenoise.android.notifications.NotificationReplySendOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReplyWorker
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * Verifies non-composer outgoing text dispatch points (dictation send, notification inline reply, agent answers and
 * settings) refuse payloads containing detected private key material before reaching transport.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class OutgoingSecretDispatchRefusalTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Verifies detached dictation refuses an nsec payload before transport and releases its claim. */
    @Test
    fun detachedDictationRefusesSecretPayloadBeforeTransport() =
        runTest {
            val fixture = FakeMarmotFixture()
            val appState = testAppState(fixture)
            var rejected = 0

            val sent =
                appState.sendDictationTranscriptIfOriginUnchanged(
                    ConversationDictationSendRequest(
                        accountRef = ACCOUNT,
                        groupIdHex = GROUP,
                        expectedDraftRevision = 0L,
                        expectedDraftText = "",
                        payload = "My key is $SAMPLE_NSEC",
                        onDispatchRejectedBeforeTransport = { rejected++ },
                    ),
                )

            assertFalse(sent)
            assertEquals(1, rejected)
            assertEquals(emptyList<String>(), fixture.sentTexts)
        }

    /** Verifies mounted-controller dictation refuses an ncryptsec payload before reaching textPublisher. */
    @Test
    fun mountedDictationRefusesEncryptedSecretPayloadBeforeTransport() =
        runTest {
            val fixture = FakeMarmotFixture()
            val appState = testAppState(fixture)
            val published = mutableListOf<String>()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup =
                        StateRecords.groupRecord(
                            groupIdHex = GROUP,
                            profilePresent = true,
                            name = "Dictation group",
                            admins = listOf(VIEWER),
                            relays = listOf("wss://relay.example"),
                            nostrGroupIdHex = "04".repeat(32),
                            selfMembership = SelfMembershipFfi.MEMBER,
                        ),
                    markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
                    textPublisher = { _, _, _, text ->
                        published += text
                        StateRecords.sendSummary(messageIds = listOf(CONFIRMED_ID))
                    },
                )
            appState.attachConversationController(controller)
            var rejected = 0
            try {
                val sent =
                    appState.sendDictationTranscriptIfOriginUnchanged(
                        ConversationDictationSendRequest(
                            accountRef = ACCOUNT,
                            groupIdHex = GROUP,
                            expectedDraftRevision = 0L,
                            expectedDraftText = "",
                            payload = "Backup $SAMPLE_NCRYPTSEC",
                            onDispatchRejectedBeforeTransport = { rejected++ },
                        ),
                    )

                assertFalse(sent)
                assertEquals(1, rejected)
                assertEquals(emptyList<String>(), published)
                assertEquals(emptyList<String>(), fixture.sentTexts)
            } finally {
                appState.detachConversationController(controller)
                controller.onCleared()
            }
        }

    /** Verifies notification inline replies containing nsec or ncryptsec fail terminally before transport. */
    @Test
    fun notificationReplyRefusesSecretPayloadsBeforeTransportAndNeverRetries() =
        runTest {
            val fixture = FakeMarmotFixture()
            val appState = testAppState(fixture)
            val completionStore =
                NotificationReplyCompletionStore(
                    context.getSharedPreferences("secret_reply_refusal_test", Context.MODE_PRIVATE),
                )

            val nsecOutcome =
                appState.sendNotificationReply(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    afterMessageIdHex = CONFIRMED_ID,
                    text = "Here is $SAMPLE_NSEC",
                    completionStore = completionStore,
                    completionKey = "reply-nsec",
                    refusalAfterRecovery = { null },
                )
            val ncryptsecOutcome =
                appState.sendNotificationReply(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    afterMessageIdHex = CONFIRMED_ID,
                    text = SAMPLE_NCRYPTSEC,
                    completionStore = completionStore,
                    completionKey = "reply-ncryptsec",
                    refusalAfterRecovery = { null },
                )

            assertEquals(NotificationReplySendOutcome.ContainsSecret, nsecOutcome)
            assertEquals(NotificationReplySendOutcome.ContainsSecret, ncryptsecOutcome)
            assertEquals(emptyList<String>(), fixture.sentTexts)
            assertFalse(
                NotificationReplyWorker.shouldRetryAfterSendOutcome(
                    NotificationReplySendOutcome.ContainsSecret,
                    operationFailureAttempt = 0,
                ),
            )
            assertEquals(
                ListenableWorker.Result.failure(),
                NotificationReplyWorker.resultAfterSendOutcome(
                    NotificationReplySendOutcome.ContainsSecret,
                    operationFailureAttempt = 0,
                ),
            )
        }

    /** Verifies safe dictation text still dispatches normally without triggering the secret guard. */
    @Test
    fun safeDetachedDictationDispatchesNormally() =
        runTest {
            val fixture = FakeMarmotFixture()
            val appState = testAppState(fixture)

            val sent =
                appState.sendDictationTranscriptIfOriginUnchanged(
                    ConversationDictationSendRequest(
                        accountRef = ACCOUNT,
                        groupIdHex = GROUP,
                        expectedDraftRevision = 0L,
                        expectedDraftText = "",
                        payload = "normal spoken note",
                    ),
                )

            assertTrue(sent)
            assertEquals(listOf("normal spoken note"), fixture.sentTexts)
        }

    /** The ordinary fields are checked even in a mixed card. Explicit secret fields retain roster-gated admission. */
    @Test
    fun agentRefusesOrdinarySecretsBeforeTransportAndPreservesIntentionalSecretAnswers() =
        runTest {
            val fixture = AgentAnswerDispatchFixture(testScheduler)
            val controller = fixture.controller
            val ordinary = AgentQuestion("public", null, "What should I use?", emptyList(), false, true, false)
            val secret = ordinary.copy(id = "protected", secret = true)
            val item =
                AgentItem(
                    rowId = CONFIRMED_ID,
                    agentPubkeyHex = fixture.agentId,
                    version = 1L,
                    state = AgentItemState.Waiting,
                    title = "Question",
                    text = "Question",
                    itemId = "test-question",
                    session = null,
                    turn = null,
                    body = AgentItemBody.Question(false, listOf(ordinary, secret), null),
                )
            val regularText = AgentQuestionAnswer(ordinary.id, emptyList(), "A public detail")
            val accidental = regularText.copy(text = "My key $SAMPLE_NSEC")
            val deliberate = AgentQuestionAnswer(secret.id, emptyList(), SAMPLE_NCRYPTSEC)
            val intentional =
                AgentRequest.Questions(
                    answers = listOf(regularText, deliberate),
                    words = "Answered privately",
                    secret = true,
                    secretQuestionIds = setOf(secret.id),
                )
            val ordinaryItem = item.copy(body = AgentItemBody.Question(false, listOf(ordinary), null))
            try {
                controller.retryMembers()
                assertTrue("the fixture must permit sends", controller.canSendAgentControl)
                val ordinaryAnswer = AgentRequest.Questions(listOf(accidental), "Answer")
                assertNull(controller.sendAgentRequest(ordinaryItem, ordinaryAnswer, "ordinary"))
                val flaggedPublicWording = AgentRequest.Questions(listOf(regularText), SAMPLE_NSEC)
                assertNull(controller.sendAgentRequest(ordinaryItem, flaggedPublicWording, "public-wording"))
                val mixedAnswer = intentional.copy(answers = listOf(accidental, deliberate))
                assertNull(controller.sendAgentRequest(item, mixedAnswer, "mixed"))
                val setting = AgentRequest.Set("directory", SAMPLE_NSEC, "Directory · $SAMPLE_NSEC")
                assertNull(controller.sendAgentRequest(ordinaryItem, setting, "setting"))
                assertEquals(emptyList<String>(), fixture.routed)
                val correctedAnswer = AgentRequest.Questions(listOf(regularText), "Public detail")
                val corrected = controller.sendAgentRequest(ordinaryItem, correctedAnswer, "corrected")
                assertEquals("accepted-corrected", corrected?.eventId)
                val deliberateAdmission = controller.sendAgentRequest(item, intentional, "deliberate")
                assertEquals("accepted-deliberate", deliberateAdmission?.eventId)
                fixture.removeAgentFromNativeRoster()
                assertNull(controller.sendAgentRequest(item, intentional, "stale-cached-roster"))
                fixture.removeAgentFromCachedRoster()
                controller.retryMembers()
                assertNull(controller.sendAgentRequest(item, intentional, "no-longer-eligible"))
                assertEquals(listOf("corrected", "deliberate"), fixture.routed)
            } finally {
                controller.onCleared()
            }
        }

    /** Public text stays sendable, and only the questions the answer was built from decide which fields are secret. */
    @Test
    fun agentRequestsRefuseOnlyPrivateKeysOutsideSecretQuestions() {
        val publicTexts =
            listOf(
                "Ship it on Friday",
                "npub1" + "q".repeat(58),
                "https://example.com/builds/" + "a1".repeat(32),
                "c3".repeat(64),
            )
        for (text in publicTexts) {
            val answer = AgentQuestionAnswer("q", emptyList(), text)
            assertFalse(text, AgentRequest.Questions(listOf(answer), text).containsAccidentalSecret())
            assertFalse(text, AgentRequest.Set("directory", text, "Directory · $text").containsAccidentalSecret())
        }
        val key = AgentRequest.Questions(listOf(AgentQuestionAnswer("q", emptyList(), SAMPLE_NSEC)), "Answered")
        assertTrue(key.containsAccidentalSecret())
        val otherSecret = key.copy(secret = true, secretQuestionIds = setOf("other"))
        assertTrue("a secret question elsewhere does not cover this one", otherSecret.containsAccidentalSecret())
        assertFalse(key.copy(secret = true, secretQuestionIds = setOf("q")).containsAccidentalSecret())
    }

    private class AgentAnswerDispatchFixture(
        testScheduler: TestCoroutineScheduler,
    ) {
        val agentId = "a2".repeat(32)
        val routed = mutableListOf<String>()
        private val initialRoster = ConversationMediaSendFixtures.authoritativeRoster()
        private val self = initialRoster.members.single()
        private val peer =
            self.copy(memberIdHex = agentId, account = null, local = false, isAdmin = false, isSelf = false)
        private var roster = initialRoster.copy(members = listOf(self, peer), memberCount = 2u)
        private val members = ConversationMediaSendFixtures.memberSnapshot().members + StateRecords.groupMember(agentId)
        private var nativeMembers = members
        private val boundary =
            nativeBoundary { name, _ ->
                when (name) {
                    "groupMembers" -> nativeMembers
                    "messages" -> emptyList<Any>()
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("Unexpected Marmot call: $name")
                }
            }
        private val native =
            object : MarmotInterface by boundary {
                override suspend fun sendCustomEventWithClientToken(
                    accountRef: String,
                    groupIdHex: String,
                    kind: ULong,
                    tags: List<List<String>>,
                    content: String,
                    clientToken: String,
                ): LocalSendAcceptanceFfi {
                    routed += clientToken
                    return LocalSendAcceptanceFfi(clientToken, "accepted-$clientToken")
                }
            }

        val controller =
            ConversationController(
                appState = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), native),
                initialGroup = ConversationMediaSendFixtures.group(),
                initialMemberSnapshot = GroupMemberSnapshot(members),
                groupRosterReader = { _, _ -> roster },
                markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
            )

        fun removeAgentFromNativeRoster() {
            nativeMembers = listOf(members.first())
        }

        fun removeAgentFromCachedRoster() {
            roster = roster.copy(members = listOf(self), memberCount = 1u)
        }
    }

    /** Builds a minimal WhiteNoiseAppState backed by [fixture]. */
    private fun testAppState(fixture: FakeMarmotFixture): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { VIEWER },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT, accountIdHex = VIEWER)),
            activeAccountRef = ACCOUNT,
            initialMarmotRuntime = AppMarmotRuntime("test", fixture.proxy()),
        )

    private class FakeMarmotFixture {
        val sentTexts = mutableListOf<String>()
        private val draftRevision = draftRevisionStub()

        /** Returns a dynamic MarmotInterface proxy recording any outgoing text calls. */
        fun proxy(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (val name = method.name.substringBefore('-')) {
                    "toString" -> "outgoing-secret-dispatch-fixture"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    "localSendStatus" -> null
                    "chatListRow" ->
                        StateRecords.chatListRow(
                            groupIdHex = GROUP,
                            groupName = "Secret guard group",
                            conversationKind = ChatConversationKindFfi.GROUP,
                        )
                    "groupMembers" -> emptyList<Any>()
                    "selectedMessageDraft" -> SelectedMessageDraftFfi(draftRevision, null)
                    "sendText" -> {
                        sentTexts += args!![2] as String
                        StateRecords.sendSummary(messageIds = listOf(CONFIRMED_ID))
                    }
                    "sendTextWithClientToken" -> {
                        sentTexts += args!![2] as String
                        LocalSendAcceptanceFfi(clientToken = args[3] as String, messageIdHex = CONFIRMED_ID)
                    }
                    "deleteMessageDraft", "clearMessageDraft" -> Unit
                    else -> error("Unexpected Marmot call: $name")
                }
            } as MarmotInterface
    }

    private companion object {
        const val ACCOUNT = "alice"
        val VIEWER = "01".repeat(32)
        val GROUP = "b2".repeat(32)
        val CONFIRMED_ID = "c3".repeat(32)
        val SAMPLE_NSEC = "nsec1" + "q".repeat(58)
        val SAMPLE_NCRYPTSEC = "ncryptsec1" + "q".repeat(152)

        /** Allocates an opaque MessageDraftRevisionFfi token without native JNI initialization. */
        fun draftRevisionStub(): MessageDraftRevisionFfi {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass
                .getMethod("allocateInstance", Class::class.java)
                .invoke(unsafe, MessageDraftRevisionFfi::class.java) as MessageDraftRevisionFfi
        }
    }
}
