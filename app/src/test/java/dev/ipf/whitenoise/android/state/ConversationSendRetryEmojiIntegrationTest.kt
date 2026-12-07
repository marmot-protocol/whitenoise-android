package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
internal class ConversationSendRetryEmojiIntegrationTest : ConversationSendRetryIntegrationFixture() {
    /** A queued artwork send cannot adopt a later session after switching away and back. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun queuedEmojiSendStaysBoundToItsOriginalAccountSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state =
                appState(
                    additionalAccounts =
                        listOf(AccountSummaryFfi("bob", "b".repeat(64), true, false, false, true, false)),
                )
            var published = 0
            val controller =
                emojiController(state) {
                    published += 1
                    successfulSendSummary()
                }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder =
                async(start = CoroutineStart.UNDISPATCHED) {
                    state.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            try {
                entered.await()
                val send =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        state.sendConversationText(controller, "hi :party:")
                    }
                runCurrent()
                val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
                assertTrue(state.setActiveAccount("bob", preloadPolicy = preload))
                assertTrue(state.setActiveAccount(ACCOUNT_REF, preloadPolicy = preload))
                release.complete(Unit)
                holder.await()
                val failure = runCatching { send.await() }.exceptionOrNull()
                assertTrue(failure is java.util.concurrent.CancellationException)
                assertEquals(0, published)
            } finally {
                release.complete(Unit)
                holder.await()
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    /**
     * Cancelling while the emoji images upload must not wait for the upload, must publish nothing, and
     * must not hold the group commit lock, so reactions and edits stay usable meanwhile.
     */
    @Test
    fun cancellingDuringACustomEmojiUploadPublishesNothingAndDoesNotBlockMutations() =
        runTest {
            val uploadStarted = CompletableDeferred<Unit>()
            val releaseUpload = CompletableDeferred<Unit>()
            var published = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { listOf(partyArtwork()) },
                    customEmojiSender = { _, _, _, ensureCurrent, publishLock ->
                        uploadStarted.complete(Unit)
                        releaseUpload.await()
                        publishLock {
                            ensureCurrent()
                            published += 1
                            successfulSendSummary()
                        }
                    },
                )

            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            uploadStarted.await()
            val pending = controller.timeline.single().record

            // Other group mutations take the same lock and must not wait for the upload.
            withTimeout(5_000) { appState.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { } }
            // Cancel must also complete without waiting for the upload.
            withTimeout(5_000) { assertTrue(controller.deleteMessage(pending, presentFailure = false)) }
            assertTrue(controller.timeline.isEmpty())

            releaseUpload.complete(Unit)
            send.await()

            assertEquals(0, published)
            assertTrue(controller.timeline.isEmpty())
        }

    /**
     * A cancel that lands right after the emoji publish must not report success for a send MDK now
     * owns. The publish and its acceptance bookkeeping share the commit lock, so the waiting cancel
     * sees the finished send, and the yield after the lock models the hop back from the native call.
     */
    @Test
    fun cancelRightAfterAnEmojiPublishDoesNotHideAPublishedSend() =
        runTest {
            val publishing = CompletableDeferred<Unit>()
            val finishPublish = CompletableDeferred<Unit>()
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { listOf(partyArtwork()) },
                    customEmojiSender = { _, _, _, ensureCurrent, publishLock ->
                        val summary =
                            publishLock {
                                ensureCurrent()
                                publishing.complete(Unit)
                                finishPublish.await()
                                successfulSendSummary()
                            }
                        yield()
                        summary
                    },
                )

            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            publishing.await()
            val pending = controller.timeline.single().record
            val cancel = async { controller.deleteMessage(pending, presentFailure = false) }
            runCurrent()
            finishPublish.complete(Unit)

            assertFalse("a published send must not be cancelled away", cancel.await())
            send.await()
            assertEquals(1, controller.timeline.size)
        }

    /** A publish that fails ambiguously may be on a relay, so it cannot be cancelled away either. */
    @Test
    fun cancelRightAfterAnUncertainEmojiPublishCannotRemoveTheRow() =
        runTest {
            val publishing = CompletableDeferred<Unit>()
            val finishPublish = CompletableDeferred<Unit>()
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { listOf(partyArtwork()) },
                    customEmojiSender = { _, _, _, ensureCurrent, publishLock ->
                        try {
                            publishLock {
                                ensureCurrent()
                                publishing.complete(Unit)
                                finishPublish.await()
                                throw MarmotKitException.TransportClosed()
                            }
                        } finally {
                            yield()
                        }
                    },
                )

            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            publishing.await()
            val pending = controller.timeline.single().record
            val cancel = async { controller.deleteMessage(pending, presentFailure = false) }
            runCurrent()
            finishPublish.complete(Unit)

            assertFalse("an uncertain publish must not be cancelled away", cancel.await())
            send.await()
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    /** An upload-stage failure published nothing, so the bubble ends Failed and never stays Pending. */
    @Test
    fun customEmojiUploadFailureEndsFailedNotPending() =
        runTest {
            var sends = 0
            val appState = appState()
            val controller =
                emojiController(appState) {
                    sends += 1
                    throw EmojiUploadFailure(IllegalStateException("blob server rejected the image"))
                }

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(1, sends)
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /**
     * A failed artwork lookup published nothing, so the bubble ends Failed and nothing is sent, even when
     * its error text reads like an uncertain relay delivery.
     */
    @Test
    fun customEmojiLookupFailureEndsFailedNotPending() =
        runTest {
            var sends = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { throw MarmotKitException.Publish("relay did not acknowledge event") },
                    customEmojiSender = { _, _, _, _, _ ->
                        sends += 1
                        successfulSendSummary()
                    },
                )

            appState.sendConversationText(controller, "meet at 10:30:45")

            assertEquals(0, sends)
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /** A transport loss during the artwork lookup is retried before publication and then sends once. */
    @Test
    fun customEmojiLookupConnectivityFailureIsRetried() =
        runTest {
            var lookups = 0
            var sends = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = {
                        lookups += 1
                        if (lookups == 1) throw MarmotKitException.TransportClosed()
                        listOf(partyArtwork())
                    },
                    customEmojiSender = { _, _, _, _, _ ->
                        sends += 1
                        successfulSendSummary()
                    },
                )

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(2, lookups)
            assertEquals(1, sends)
        }

    /** An offline read of a received emoji, whatever its error says, is retried and the message then sends once. */
    @Test
    fun offlineReceivedEmojiLookupIsRetriedThenSends() =
        runTest {
            var lookups = 0
            var sends = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { text ->
                        lookups += 1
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
                    },
                    customEmojiSender = { _, _, _, _, _ ->
                        sends += 1
                        successfulSendSummary()
                    },
                )

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(2, lookups)
            assertEquals(1, sends)
        }

    /** An oversized received original offline leaves its code literal, and the rest of the message still sends. */
    @Test
    fun offlineOversizedReceivedEmojiSendsTheRestAsLiteral() =
        runTest {
            val sent = mutableListOf<List<String>>()
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { text ->
                        resolveConversationEmojiArtwork(
                            Nip30Emoji.shortcodesIn(text),
                            mapOf(":party:" to partyArtwork()),
                            mapOf(":huge:" to receivedSource()),
                            deviceOffline = { true },
                        ) { _, _, limit -> throw AttachmentTooLargeToPresentException(limit, limit + 1) }
                    },
                    customEmojiSender = { _, _, artwork, _, _ ->
                        sent += artwork.map { it.shortcode }
                        successfulSendSummary()
                    },
                )

            appState.sendConversationText(controller, "hi :party: :huge:")

            assertEquals(listOf(listOf(":party:")), sent)
            assertNotEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /** Cancelling a send whose artwork lookup keeps failing ends it and lets the next send publish without backoff. */
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun cancellingARetryingEmojiLookupUnblocksTheNextSend() =
        runTest {
            val lookupFailed = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { text ->
                        if (':' !in text) return@ConversationController emptyList()
                        lookupFailed.complete(Unit)
                        throw MarmotKitException.TransportClosed()
                    },
                    customEmojiSender = { _, text, _, _, _ ->
                        published += text
                        successfulSendSummary()
                    },
                )
            val first = async { appState.sendConversationText(controller, "hi :party:") }
            lookupFailed.await()
            runCurrent()
            assertTrue(controller.deleteMessage(controller.timeline.single().record, presentFailure = false))
            val cancellationAtMs = testScheduler.currentTime
            val second = async { controller.send("next") }
            first.await()
            second.await()
            assertTrue(
                "cancelled lookup retry held text order through backoff",
                testScheduler.currentTime - cancellationAtMs < SEND_RETRY_BACKOFF_MS,
            )
            assertEquals(emptyList<String>(), published)
            assertTrue(controller.timeline.none { it.record.plaintext == "hi :party:" })
        }

    /** Cancelling a send whose artwork lookup is still running stops the lookup and lets the next send publish. */
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun cancellingASlowEmojiLookupUnblocksTheNextSend() =
        runTest {
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupStopped = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    // The default parser hops to Dispatchers.IO, which runCurrent never waits for, and the send
                    // finishes only after its bubble is parsed, so a slow runner failed the completion check below.
                    markdownParser = { EMPTY_MARKDOWN_DOCUMENT },
                    customEmojiReader = { text ->
                        if (':' !in text) return@ConversationController listOf(partyArtwork())
                        lookupStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            lookupStopped.complete(Unit)
                        }
                    },
                    customEmojiSender = { _, text, _, _, _ ->
                        published += text
                        successfulSendSummary()
                    },
                )
            val first = async { appState.sendConversationText(controller, "hi :party:") }
            lookupStarted.await()
            runCurrent()
            assertTrue(controller.deleteMessage(controller.timeline.single().record, presentFailure = false))
            runCurrent()
            ShadowLooper.idleMainLooper()
            assertTrue("the cancelled send still holds the text order", first.isCompleted)
            val second = async { controller.send("next") }
            runCurrent()
            ShadowLooper.idleMainLooper()
            second.await()
            assertTrue(lookupStopped.isCompleted)
            assertEquals(listOf("next"), published)
            assertTrue(controller.timeline.none { it.record.plaintext == "hi :party:" })
        }

    /** A publish-stage connection loss may have reached a relay, so the bubble stays Pending and is not resent. */
    @Test
    fun customEmojiPublishLossStaysPending() =
        runTest {
            var sends = 0
            val appState = appState()
            val controller =
                emojiController(appState) {
                    sends += 1
                    throw MarmotKitException.TransportClosed()
                }

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(1, sends)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    /** A changed chat is a definite failure the user can retry, not an uncertain delivery. */
    @Test
    fun customEmojiChatChangedEndsFailed() =
        runTest {
            val appState = appState()
            val controller =
                emojiController(appState) {
                    throw EmojiChatChangedException(MarmotKitException.InvalidMediaReference("stale"))
                }

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /** Two stale-epoch rejections published nothing, so the row ends Failed rather than Pending forever. */
    @Test
    fun twiceStaleEmojiPublishEndsFailedNotPending() =
        runTest {
            var publishes = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { listOf(partyArtwork()) },
                    customEmojiSender = { _, _, _, ensureCurrent, publishLock ->
                        staleEpochTwice(ensureCurrent, publishLock, onPublish = { publishes += 1 })
                    },
                )

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(2, publishes)
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /** A stale-epoch rejection leaves the send pre-acceptance, so a cancel between the two attempts succeeds. */
    @Test
    fun cancelBetweenStaleEmojiAttemptsSucceedsAndPublishesNothingMore() =
        runTest {
            val betweenAttempts = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var publishes = 0
            val appState = appState()
            val controller =
                ConversationController(
                    appState = appState,
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    customEmojiReader = { listOf(partyArtwork()) },
                    customEmojiSender = { _, _, _, ensureCurrent, publishLock ->
                        staleEpochTwice(
                            ensureCurrent,
                            publishLock,
                            betweenAttempts = {
                                betweenAttempts.complete(Unit)
                                resume.await()
                            },
                            onPublish = { publishes += 1 },
                        )
                    },
                )

            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            betweenAttempts.await()
            val pending = controller.timeline.single().record

            assertTrue(withTimeout(5_000) { controller.deleteMessage(pending, presentFailure = false) })
            assertTrue(controller.timeline.isEmpty())

            resume.complete(Unit)
            send.await()

            assertEquals(1, publishes)
            assertTrue(controller.timeline.isEmpty())
        }

    /** A connectivity failure during upload is retried by the recovery loop and then sends once. */
    @Test
    fun customEmojiUploadConnectivityFailureIsRetried() =
        runTest {
            var sends = 0
            val appState = appState()
            val controller =
                emojiController(appState) {
                    sends += 1
                    if (sends == 1) throw EmojiUploadFailure(MarmotKitException.TransportClosed())
                    successfulSendSummary()
                }

            appState.sendConversationText(controller, "hi :party:")

            assertEquals(2, sends)
        }
}
