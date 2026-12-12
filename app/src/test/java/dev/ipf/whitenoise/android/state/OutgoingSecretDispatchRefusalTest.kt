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
import dev.ipf.whitenoise.android.notifications.NotificationReplyCompletionStore
import dev.ipf.whitenoise.android.notifications.NotificationReplySendOutcome
import dev.ipf.whitenoise.android.notifications.NotificationReplyWorker
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * Verifies non-composer outgoing text dispatch points (dictation send and notification inline reply)
 * refuse payloads containing detected private key material before reaching transport.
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
                    recoveryScope = "scope-1",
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
                    recoveryScope = "scope-1",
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

    private class InMemoryDraftPersistence : DraftPersistence {
        private val values = mutableMapOf<String, String>()

        override fun read(): Map<String, String> = values.toMap()

        override fun write(
            key: String,
            value: String?,
        ) {
            if (value == null) values.remove(key) else values[key] = value
        }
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
