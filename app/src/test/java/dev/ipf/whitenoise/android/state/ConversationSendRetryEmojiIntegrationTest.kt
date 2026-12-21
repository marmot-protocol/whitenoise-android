package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.core.EMPTY_MARKDOWN_DOCUMENT
import dev.ipf.whitenoise.android.core.Nip30Emoji
import dev.ipf.whitenoise.android.media.AttachmentTooLargeToPresentException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
    /** A queued artwork send still publishes once for its account after switching away and back (#5666). */
    @Test
    fun queuedEmojiSendFinishesForItsAccountAcrossAnAccountSwitch() =
        runMainFixtureTest { fixture ->
            val state = appState(additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()))
            var published = 0
            val controller =
                fixture.track(
                    emojiController(state) {
                        published += 1
                        successfulSendSummary()
                    },
                )
            val orderGate = SendGate()
            val holder = holdTextSendOrder(state, orderGate)
            fixture.onCleanup {
                orderGate.open()
                holder.await()
            }
            orderGate.entered.await()
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    state.sendConversationText(controller, "hi :party:")
                }
            runCurrent()
            val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
            assertTrue(state.setActiveAccount("bob", preloadPolicy = preload))
            assertTrue(state.setActiveAccount(ACCOUNT_REF, preloadPolicy = preload))
            orderGate.open()
            holder.await()
            send.await()
            assertEquals(1, published)
        }

    /** A queued artwork send that fails while its account is inactive stays retryable when the chat reopens. */
    @Test
    fun queuedEmojiSendCanBeRetriedInItsChatAfterAnAccountSwitch() =
        runMainFixtureTest { fixture ->
            val state = appState(additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()))
            val controller =
                fixture.track(
                    emojiController(state) { throw EmojiUploadFailure(IllegalStateException("artwork rejected")) },
                )
            val orderGate = SendGate()
            val holder = holdTextSendOrder(state, orderGate)
            fixture.onCleanup {
                orderGate.open()
                holder.await()
            }
            orderGate.entered.await()
            val send = async { state.sendConversationText(controller, "hi :party:") }
            runCurrent()
            val pending = controller.timeline.single()
            assertEquals(MessageStatus.Pending, pending.status)

            val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
            assertTrue(state.setActiveAccount("bob", preloadPolicy = preload))
            orderGate.open()
            holder.await()
            assertFalse(send.await())
            assertEquals("bob", state.activeAccountRef)

            assertTrue(state.setActiveAccount(ACCOUNT_REF, preloadPolicy = preload))
            var publications = 0
            val reopened =
                fixture.track(
                    emojiController(state) {
                        publications += 1
                        successfulSendSummary()
                    },
                )
            val failed = reopened.optimisticMessages[pending.id]
            assertEquals(MessageStatus.Failed, failed?.status)
            reopened.retryFailedSend(checkNotNull(failed))
            assertEquals(1, publications)
            assertEquals(MessageStatus.Sent, reopened.timeline.single().status)
        }

    /** A failed wipe must not send an artwork message whose pending row the wipe already discarded. */
    @Test
    fun queuedEmojiSendDoesNotPublishAfterItsAccountWipeFails() =
        runMainFixtureTest { fixture ->
            val state = appState()
            var sends = 0
            val controller =
                fixture.track(
                    emojiController(state) {
                        sends += 1
                        successfulSendSummary()
                    },
                )
            val orderGate = SendGate()
            val holder = holdTextSendOrder(state, orderGate)
            fixture.onCleanup {
                orderGate.open()
                holder.await()
            }
            orderGate.entered.await()
            val send = async { state.sendConversationText(controller, "hi :party:") }
            runCurrent()
            val pending = controller.timeline.single()
            assertEquals(MessageStatus.Pending, pending.status)

            state.accountSession.teardownSuppression.suppressing(ACCOUNT_REF) {
                state.clearInMemoryMediaCaches(endedAccount = ACCOUNT_REF)
            }
            assertEquals(ACCOUNT_REF, state.activeAccountRef)
            assertFalse(controller.optimisticMessages.containsKey(pending.id))

            orderGate.open()
            holder.await()
            val sent = send.await()
            assertEquals(0, sends)
            assertFalse(sent)
            assertFalse(controller.optimisticMessages.containsKey(pending.id))
        }

    /** Wiping the current account does not stop another signed-in account's artwork upload. */
    @Test
    fun emojiUploadFinishesWhenTheOtherAccountIsWiped() =
        runMainFixtureTest { fixture ->
            val state = appState(additionalAccounts = listOf(SendScenarioFixtures.secondAccountSummary()))
            val uploadGate = SendGate()
            val publishedFor = mutableListOf<String>()
            val controller =
                fixture.track(
                    customEmojiController(state) { account, _, _, ensureCurrent, publishLock ->
                        uploadGate.pause()
                        publishLock {
                            ensureCurrent()
                            publishedFor += account
                            successfulSendSummary()
                        }
                    },
                )
            fixture.onCleanup { uploadGate.open() }
            val send = async { state.sendConversationText(controller, "hi :party:") }
            uploadGate.entered.await()
            state.switchMediaSessionForTest("bob")
            state.accountSession.teardownSuppression.suppressing("bob") {
                state.clearInMemoryMediaCaches(endedAccount = "bob")
                state.advanceLocalDeleteTestRuntime()
                uploadGate.open()
                send.await()
            }

            assertEquals(listOf(ACCOUNT_REF), publishedFor)
        }

    /** A refused publication can be retried if teardown leaves the sending account signed in. */
    @Test
    fun emojiUploadCanBeRetriedAfterItsOwnAccountTeardownFails() =
        runMainFixtureTest { fixture ->
            val state = appState()
            val uploadGate = SendGate()
            var publications = 0
            val settlements = mutableListOf<Boolean>()
            val controller =
                fixture.track(
                    customEmojiController(state) { _, _, _, ensureCurrent, publishLock ->
                        uploadGate.pause()
                        publishLock {
                            ensureCurrent()
                            publications += 1
                            successfulSendSummary()
                        }
                    },
                )
            fixture.onCleanup { uploadGate.open() }
            val send =
                async { state.sendConversationText(controller, "hi :party:", onSendSettled = { settlements += it }) }
            uploadGate.entered.await()
            state.accountSession.teardownSuppression.suppressing(ACCOUNT_REF) {
                uploadGate.open()
                send.join()
                assertEquals(0, publications)
            }

            val failed = controller.timeline.single()
            assertEquals(MessageStatus.Failed, failed.status)
            assertTrue(failed.mayHaveEmojiArtwork)
            assertFalse(send.await())
            assertEquals(listOf(false), settlements)
            controller.retryFailedSend(failed)
            assertEquals(1, publications)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
        }

    /**
     * Cancelling while the emoji images upload must not wait for the upload, must publish nothing, and
     * must not hold the group commit lock, so reactions and edits stay usable meanwhile.
     */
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
                        published += 1
                        successfulSendSummary()
                    }
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            uploadGate.entered.await()
            val pending = controller.soleTimelineRecord
            // Other group mutations take the same lock and must not wait for the upload.
            withTimeout(5_000) { appState.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { } }
            // Cancel must also complete without waiting for the upload.
            withTimeout(5_000) { assertTrue(controller.deleteMessage(pending, presentFailure = false)) }
            assertTrue(controller.timeline.isEmpty())
            uploadGate.open()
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
            val publishGate = SendGate()
            val appState = appState()
            val controller =
                customEmojiController(appState) { _, _, _, ensureCurrent, publishLock ->
                    val summary =
                        publishLock {
                            ensureCurrent()
                            publishGate.pause()
                            successfulSendSummary()
                        }
                    yield()
                    summary
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            publishGate.entered.await()
            val pending = controller.soleTimelineRecord
            val cancel = async { controller.deleteMessage(pending, presentFailure = false) }
            runCurrent()
            publishGate.open()
            assertFalse("a published send must not be cancelled away", cancel.await())
            send.await()
            assertEquals(1, controller.timeline.size)
        }

    /** A publish that fails ambiguously may be on a relay, so it cannot be cancelled away either. */
    @Test
    fun cancelRightAfterAnUncertainEmojiPublishCannotRemoveTheRow() =
        runTest {
            val publishGate = SendGate()
            val appState = appState()
            val controller =
                customEmojiController(appState) { _, _, _, ensureCurrent, publishLock ->
                    try {
                        publishLock {
                            ensureCurrent()
                            publishGate.pause()
                            throw MarmotKitException.TransportClosed()
                        }
                    } finally {
                        yield()
                    }
                }
            val send =
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            publishGate.entered.await()
            val pending = controller.soleTimelineRecord
            val cancel = async { controller.deleteMessage(pending, presentFailure = false) }
            runCurrent()
            publishGate.open()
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
                customEmojiController(
                    appState = appState,
                    reader = { throw MarmotKitException.Publish("relay did not acknowledge event") },
                    sender = { _, _, _, _, _ ->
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
                customEmojiController(
                    appState = appState,
                    reader = {
                        lookups += 1
                        if (lookups == 1) throw MarmotKitException.TransportClosed()
                        listOf(partyArtwork())
                    },
                    sender = { _, _, _, _, _ ->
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
                customEmojiController(
                    appState = appState,
                    reader = { text ->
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
                    sender = { _, _, _, _, _ ->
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
                customEmojiController(
                    appState = appState,
                    reader = { text ->
                        resolveConversationEmojiArtwork(
                            Nip30Emoji.shortcodesIn(text),
                            mapOf(":party:" to partyArtwork()),
                            mapOf(":huge:" to receivedSource()),
                            deviceOffline = { true },
                        ) { _, _, limit -> throw AttachmentTooLargeToPresentException(limit, limit + 1) }
                    },
                    sender = { _, _, artwork, _, _ ->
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
    fun cancellingARetryingEmojiLookupUnblocksTheNextSend() =
        runTest {
            val lookupFailed = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val appState = appState()
            val controller =
                customEmojiController(
                    appState = appState,
                    reader = { text ->
                        if (':' !in text) return@customEmojiController emptyList()
                        lookupFailed.complete(Unit)
                        throw MarmotKitException.TransportClosed()
                    },
                    sender = { _, text, _, _, _ ->
                        published += text
                        successfulSendSummary()
                    },
                )
            val first = async { appState.sendConversationText(controller, "hi :party:") }
            lookupFailed.await()
            runCurrent()
            assertTrue(controller.deleteMessage(controller.soleTimelineRecord, presentFailure = false))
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
    fun cancellingASlowEmojiLookupUnblocksTheNextSend() =
        runTest {
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupStopped = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val appState = appState()
            val controller =
                customEmojiController(
                    appState = appState,
                    // The default parser hops to Dispatchers.IO, which runCurrent never waits for, and the send
                    // finishes only after its bubble is parsed, so a slow runner failed the completion check below.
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
                    sender = { _, text, _, _, _ ->
                        published += text
                        successfulSendSummary()
                    },
                )
            val first = async { appState.sendConversationText(controller, "hi :party:") }
            lookupStarted.await()
            runCurrent()
            assertTrue(controller.deleteMessage(controller.soleTimelineRecord, presentFailure = false))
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
                customEmojiController(appState) { _, _, _, ensureCurrent, publishLock ->
                    staleEpochTwice(ensureCurrent, publishLock, onPublish = { publishes += 1 })
                }
            appState.sendConversationText(controller, "hi :party:")
            assertEquals(2, publishes)
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
        }

    /** A stale-epoch rejection leaves the send pre-acceptance, so a cancel between the two attempts succeeds. */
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
                async(start = CoroutineStart.UNDISPATCHED) {
                    appState.sendConversationText(controller, "hi :party:")
                }
            attemptGate.entered.await()
            val pending = controller.soleTimelineRecord
            assertTrue(withTimeout(5_000) { controller.deleteMessage(pending, presentFailure = false) })
            assertTrue(controller.timeline.isEmpty())
            attemptGate.open()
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
