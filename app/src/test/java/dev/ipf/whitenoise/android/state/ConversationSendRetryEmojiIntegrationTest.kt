package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.net.UnknownHostException

/** Custom emoji lookup, upload and publication failures, retries and cancellation during a send (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationSendRetryEmojiIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun queuedEmojiSendStaysBoundToItsOriginalAccountSession() =
        runMainFixtureTest { fixture ->
            val state = appState(additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()))
            var published = 0
            val controller = fixture.track(emojiController(state) { successfulSendSummary().also { published += 1 } })
            val orderGate = SendGate()
            val holder = holdTextSendOrder(state, orderGate)
            fixture.onCleanup {
                orderGate.open()
                holder.await()
            }
            orderGate.entered.await()
            val send = async(start = CoroutineStart.UNDISPATCHED) { state.sendConversationText(controller, PARTY_TEXT) }
            runCurrent()
            val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
            assertTrue(state.setActiveAccount("bob", preloadPolicy = preload))
            assertTrue(state.setActiveAccount(ACCOUNT_REF, preloadPolicy = preload))
            orderGate.open()
            holder.await()
            assertTrue(runCatching { send.await() }.exceptionOrNull() is java.util.concurrent.CancellationException)
            assertEquals(0, published)
        }

    @Test
    fun cancellingDuringACustomEmojiUploadPublishesNothingAndDoesNotBlockMutations() =
        runTest {
            val uploadGate = SendGate()
            var published = 0
            val appState = appState()
            val controller =
                customEmojiController(appState) { _, _, _, ensureCurrent, publishLock ->
                    uploadGate.pause()
                    publishLock {
                        ensureCurrent()
                        successfulSendSummary().also { published += 1 }
                    }
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) { appState.sendConversationText(controller, PARTY_TEXT) }
            uploadGate.entered.await()
            val pending = controller.soleTimelineRecord
            withTimeout(5_000) { appState.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { } }
            withTimeout(5_000) { assertTrue(controller.cancelPendingMessage(pending)) }
            assertTrue(controller.timeline.isEmpty())
            uploadGate.open()
            send.await()
            assertEquals(0, published)
            assertTrue(controller.timeline.isEmpty())
        }

    @Test
    fun cancelRightAfterAnEmojiPublishDoesNotHideAPublishedSend() =
        runTest {
            val controller =
                assertCancelBlockedAfterPublishLock("a published send must not be cancelled away") {
                    successfulSendSummary()
                }
            assertEquals(1, controller.timeline.size)
        }

    @Test
    fun cancelRightAfterAnUncertainEmojiPublishCannotRemoveTheRow() =
        runTest {
            val controller =
                assertCancelBlockedAfterPublishLock("an uncertain publish must not be cancelled away") {
                    throw MarmotKitException.TransportClosed()
                }
            assertEquals(MessageStatus.Pending, controller.soleTimelineStatus)
        }

    @Test
    fun customEmojiUploadFailureEndsFailedNotPending() =
        runTest {
            assertEmojiSendFailure(
                EmojiUploadFailure(IllegalStateException("blob server rejected the image")),
                MessageStatus.Failed,
                1,
            )
        }

    @Test
    fun customEmojiLookupFailureEndsFailedNotPending() =
        runTest {
            var sends = 0
            val controller =
                sendWithEmojiController(
                    text = "meet at 10:30:45",
                    reader = { throw MarmotKitException.Publish("relay did not acknowledge event") },
                ) { _, _, _, _, _ -> successfulSendSummary().also { sends += 1 } }
            assertEquals(0, sends)
            assertEquals(MessageStatus.Failed, controller.soleTimelineStatus)
        }

    @Test
    fun customEmojiLookupConnectivityFailureIsRetried() =
        runTest {
            assertLookupRetriedThenSent { lookups, _ ->
                if (lookups == 1) throw MarmotKitException.TransportClosed() else listOf(partyArtwork())
            }
        }

    @Test
    fun offlineReceivedEmojiLookupIsRetriedThenSends() =
        runTest {
            assertLookupRetriedThenSent { lookups, text ->
                val offline = lookups == 1
                resolveConversationEmojiArtwork(
                    Nip30Emoji.shortcodesIn(text),
                    emptyMap(),
                    mapOf(":party:" to receivedSource()),
                    deviceOffline = { offline },
                ) { _, _, _ ->
                    if (offline) throw UnknownHostException("Unable to resolve host")
                    partyArtwork()
                }
            }
        }

    @Test
    fun offlineOversizedReceivedEmojiSendsTheRestAsLiteral() =
        runTest {
            val sent = mutableListOf<List<String>>()
            val controller =
                sendWithEmojiController(
                    text = "hi :party: :huge:",
                    reader = { text ->
                        resolveConversationEmojiArtwork(
                            Nip30Emoji.shortcodesIn(text),
                            mapOf(":party:" to partyArtwork()),
                            mapOf(":huge:" to receivedSource()),
                            deviceOffline = { true },
                        ) { _, _, limit -> throw AttachmentTooLargeToPresentException(limit, limit + 1) }
                    },
                ) { _, _, artwork, _, _ ->
                    sent += artwork.map { it.shortcode }
                    successfulSendSummary()
                }
            assertEquals(listOf(listOf(":party:")), sent)
            assertNotEquals(MessageStatus.Failed, controller.soleTimelineStatus)
        }

    @Test
    fun cancellingARetryingEmojiLookupUnblocksTheNextSend() =
        runTest {
            val lookupFailed = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val appState = appState()
            val controller =
                customEmojiController(appState, reader = { text ->
                    if (':' !in text) return@customEmojiController emptyList()
                    lookupFailed.complete(Unit)
                    throw MarmotKitException.TransportClosed()
                }) { _, text, _, _, _ -> successfulSendSummary().also { published += text } }
            val first = async { appState.sendConversationText(controller, PARTY_TEXT) }
            lookupFailed.await()
            runCurrent()
            assertTrue(controller.cancelPendingMessage())
            val cancellationAtMs = testScheduler.currentTime
            val second = async { controller.send("next") }
            first.await()
            second.await()
            assertTrue(
                "cancelled lookup retry held text order through backoff",
                testScheduler.currentTime - cancellationAtMs < SEND_RETRY_BACKOFF_MS,
            )
            assertEquals(emptyList<String>(), published)
            assertTrue(controller.timeline.none { it.record.plaintext == PARTY_TEXT })
        }

    @Test
    fun cancellingASlowEmojiLookupUnblocksTheNextSend() =
        runTest {
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupStopped = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val appState = appState()
            val controller =
                customEmojiController(
                    appState,
                    markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
                    reader = { text ->
                        if (':' !in text) return@customEmojiController listOf(partyArtwork())
                        lookupStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            lookupStopped.complete(Unit)
                        }
                    },
                ) { _, text, _, _, _ -> successfulSendSummary().also { published += text } }
            val first = async { appState.sendConversationText(controller, PARTY_TEXT) }
            lookupStarted.await()
            runCurrent()
            assertTrue(controller.cancelPendingMessage())
            runCurrent()
            ShadowLooper.idleMainLooper()
            assertTrue("the cancelled send still holds the text order", first.isCompleted)
            val second = async { controller.send("next") }
            runCurrent()
            ShadowLooper.idleMainLooper()
            second.await()
            assertTrue(lookupStopped.isCompleted)
            assertEquals(listOf("next"), published)
            assertTrue(controller.timeline.none { it.record.plaintext == PARTY_TEXT })
        }

    @Test
    fun customEmojiPublishLossStaysPending() =
        runTest {
            assertEmojiSendFailure(MarmotKitException.TransportClosed(), MessageStatus.Pending, expectedSends = 1)
        }

    @Test
    fun customEmojiChatChangedEndsFailed() =
        runTest {
            assertEmojiSendFailure(
                EmojiChatChangedException(MarmotKitException.InvalidMediaReference("stale")),
                MessageStatus.Failed,
            )
        }

    @Test
    fun twiceStaleEmojiPublishEndsFailedNotPending() =
        runTest {
            var publishes = 0
            val controller =
                sendWithEmojiController { _, _, _, ensureCurrent, publishLock ->
                    staleEpochTwice(ensureCurrent, publishLock, onPublish = { publishes += 1 })
                }
            assertEquals(2, publishes)
            assertEquals(MessageStatus.Failed, controller.soleTimelineStatus)
        }

    @Test
    fun cancelBetweenStaleEmojiAttemptsSucceedsAndPublishesNothingMore() =
        runTest {
            val attemptGate = SendGate()
            var publishes = 0
            val appState = appState()
            val controller =
                customEmojiController(appState) { _, _, _, ensureCurrent, publishLock ->
                    staleEpochTwice(
                        ensureCurrent,
                        publishLock,
                        betweenAttempts = { attemptGate.pause() },
                        onPublish = { publishes += 1 },
                    )
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) { appState.sendConversationText(controller, PARTY_TEXT) }
            attemptGate.entered.await()
            val pending = controller.soleTimelineRecord
            assertTrue(withTimeout(5_000) { controller.cancelPendingMessage(pending) })
            assertTrue(controller.timeline.isEmpty())
            attemptGate.open()
            send.await()
            assertEquals(1, publishes)
            assertTrue(controller.timeline.isEmpty())
        }

    @Test
    fun customEmojiUploadConnectivityFailureIsRetried() =
        runTest {
            var sends = 0
            sendWithEmojiController { _, _, _, _, _ ->
                if (++sends == 1) throw EmojiUploadFailure(MarmotKitException.TransportClosed())
                successfulSendSummary()
            }
            assertEquals(2, sends)
        }

    private suspend fun sendWithEmojiController(
        text: String = PARTY_TEXT,
        reader: suspend (String) -> List<LocalEmojiArtwork> = { listOf(partyArtwork()) },
        sender: CustomEmojiSender,
    ): ConversationController {
        val appState = appState()
        val controller = customEmojiController(appState, reader = reader, sender = sender)
        appState.sendConversationText(controller, text)
        return controller
    }

    private suspend fun TestScope.assertCancelBlockedAfterPublishLock(
        cancelMessage: String,
        onPublish: () -> SendSummaryFfi,
    ): ConversationController {
        val publishGate = SendGate()
        val appState = appState()
        val controller =
            customEmojiController(appState) { _, _, _, ensureCurrent, publishLock ->
                try {
                    publishLock {
                        ensureCurrent()
                        publishGate.pause()
                        onPublish()
                    }
                } finally {
                    yield()
                }
            }
        val send = async(start = CoroutineStart.UNDISPATCHED) { appState.sendConversationText(controller, PARTY_TEXT) }
        publishGate.entered.await()
        val pending = controller.soleTimelineRecord
        val cancel = async { controller.cancelPendingMessage(pending) }
        runCurrent()
        publishGate.open()
        assertFalse(cancelMessage, cancel.await())
        send.await()
        return controller
    }

    private suspend fun assertEmojiSendFailure(
        failure: Throwable,
        expectedStatus: MessageStatus,
        expectedSends: Int? = null,
    ) {
        var sends = 0
        val controller =
            sendWithEmojiController { _, _, _, _, _ ->
                sends += 1
                throw failure
            }
        expectedSends?.let { assertEquals(it, sends) }
        assertEquals(expectedStatus, controller.soleTimelineStatus)
    }

    private suspend fun assertLookupRetriedThenSent(read: suspend (Int, String) -> List<LocalEmojiArtwork>) {
        var lookups = 0
        var sends = 0
        sendWithEmojiController(reader = { text -> read(++lookups, text) }) { _, _, _, _, _ ->
            successfulSendSummary().also { sends += 1 }
        }
        assertEquals(2, lookups)
        assertEquals(1, sends)
    }

    private companion object {
        const val PARTY_TEXT = "hi :party:"
    }
}
