package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockListSubscriptionInterface
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.ui.conversation.media.automaticAttachmentDownloadsPaused
import dev.ipf.whitenoise.android.ui.conversation.media.shouldLoadRemoteGiphyMedia
import dev.ipf.whitenoise.android.ui.conversation.media.shouldMaterializeAttachmentAutomatically
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartVideoAttachmentDownload
import dev.ipf.whitenoise.android.ui.conversation.media.shouldStartVoiceAttachmentDownload
import dev.ipf.whitenoise.android.ui.conversation.messages.reactionArtworkAutoDownloadAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies automatic attachment scheduling, durable automatic downloads, and opened unaccepted-invite
 * conversation surfaces fail closed for pending invites, unresolved group records, blocked senders, and
 * unreadable block lists: confirmed pending invites and blocked senders finish without retries, transient
 * source-read failures retry without abandoning the transfer, and accepted conversations and explicit manual
 * downloads continue working normally.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutomaticAttachmentSourceGuardTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Installs a deterministic main dispatcher and a fixture with one signed-in account on Wi-Fi. */
    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = MediaDownloadIntegrationFixture(accounts = listOf(account()), seedEmptyBlockList = false)
        setWifiNetwork()
    }

    /** Closes fixture state and restores the main dispatcher. */
    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.closeAndDrain(dispatcher)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Pending invites fail closed before attachment history lookup and start zero automatic demands. */
    @Test
    fun pendingInviteDefersDurableAutomaticWorkBeforeLookup() =
        runTest(dispatcher) {
            fixture.onGroupDetails = { _, groupIdHex -> groupDetails(groupIdHex, pending = true) }
            expectDeferred(type = null, hold = AutomaticAttachmentHold.PendingInvite)
            assertEquals(0, fixture.historyPageReads.get())
            assertEquals(0, fixture.automaticDemands.get())
        }

    /** Unresolved group details fail closed before history lookup and surface as a retryable transient failure. */
    @Test
    fun unresolvedGroupDetailsFailsClosedBeforeLookupAndRetries() =
        runTest(dispatcher) {
            fixture.onGroupDetails = { _, _ -> error("group details unavailable") }
            expectTransientSourceFailure(AutomaticAttachmentHold.GroupUnavailable)
            assertEquals(0, fixture.historyPageReads.get())
            assertEquals(0, fixture.automaticDemands.get())
        }

    /** Blocked senders fail closed permanently before native permission wait or download demand. */
    @Test
    fun blockedSenderDefersDurableAutomaticWork() =
        runTest(dispatcher) {
            fixture.onIsUserBlocked = { _, _ -> true }
            expectDeferred(type = MediaAutoDownloadType.Image, hold = AutomaticAttachmentHold.BlockedSender)
            assertEquals(0, fixture.automaticDemands.get())
        }

    /** Unreadable block state fails closed and retries instead of permanently abandoning or downloading. */
    @Test
    fun unreadableBlockListFailsClosedAndRetriesForDurableAutomaticWork() =
        runTest(dispatcher) {
            fixture.onIsUserBlocked = { _, _ -> error("block list unavailable") }
            expectTransientSourceFailure(AutomaticAttachmentHold.BlockStateUnavailable)
            assertEquals(0, fixture.automaticDemands.get())
        }

    /**
     * A mirror that previously loaded an empty snapshot and later turned unavailable must not authorize
     * receipt scheduling or durable download admission when the authoritative MDK lookup is also unavailable.
     */
    @Test
    fun unavailableMirrorWithRetainedEmptySnapshotHoldsReceiptAndDurableWork() =
        runTest(dispatcher) {
            val mirror = fixture.state.runtimeMirrors.blocks
            mirror.bind(ACCOUNT) {
                object : BlockListSubscriptionInterface {
                    override fun snapshot() = BlockListSnapshotFfi(revision = 1uL, users = emptyList())

                    override suspend fun next(): BlockListSnapshotFfi? = null
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
            while (mirror.revision != 1uL) {
                assertTrue("timed out waiting for block-list revision 1", System.nanoTime() < deadline)
                advanceUntilIdle()
                Thread.sleep(5L)
            }
            mirror.markUnavailable()
            fixture.onIsUserBlocked = { _, _ -> error("block list unavailable") }

            val request = qualifiedRequest(0)
            fixture.state.scheduleReceivedMessageAttachments(
                accountRef = request.accountRef,
                groupIdHex = request.groupIdHex,
                messageIdHex = request.messageIdHex,
                receivedAtMillis = 1_000L,
                senderAccountIdHex = SENDER_ID,
            )
            assertEquals(0, fixture.historyPageReads.get())
            assertEquals(0, fixture.automaticDemands.get())

            expectTransientSourceFailure(AutomaticAttachmentHold.BlockStateUnavailable)
            assertEquals(0, fixture.automaticDemands.get())
            mirror.stop()
        }

    /**
     * Durable work retries when `groupDetails` fails transiently on the first run and completes on retry once
     * the group record resolves as accepted; confirmed pending invites finish without retrying.
     */
    @Test
    fun durableWorkerRetriesTransientGroupDetailsFailureAndSucceedsOnRecovery() =
        runTest(dispatcher) {
            val appContext = ApplicationProvider.getApplicationContext<Context>()
            attachmentIntentStore(appContext).resetTransientRetry(qualifiedRequest(0))
            val groupReads = AtomicInteger(0)
            fixture.onGroupDetails = { _, groupIdHex ->
                if (groupReads.incrementAndGet() == 1) {
                    error("transient storage busy")
                } else {
                    groupDetails(groupIdHex, pending = false)
                }
            }
            fixture.state.refreshNativeAttachmentPermissions()
            advanceUntilIdle()
            val request = qualifiedRequest(0)
            val firstResult =
                worker(appContext, runAttemptCount = 0, request = request) { _, target, priority ->
                    fixture.state.downloadAttachmentForDurableWork(target, priority)
                }.doWork()
            assertEquals(ListenableWorker.Result.retry(), firstResult)
            assertEquals(0, fixture.automaticDemands.get())

            val retryJob =
                async {
                    worker(appContext, runAttemptCount = 1, request = request) { _, target, priority ->
                        fixture.state.downloadAttachmentForDurableWork(target, priority)
                    }.doWork()
                }
            fixture.entered.receive().succeed(PAYLOAD)
            assertEquals(ListenableWorker.Result.success(), retryJob.await())
            assertEquals(1, fixture.automaticDemands.get())
        }

    /** Accepted conversations with unblocked senders continue to run durable automatic downloads normally. */
    @Test
    fun acceptedGroupWithUnblockedSenderDownloadsAutomatically() =
        runTest(dispatcher) {
            fixture.state.refreshNativeAttachmentPermissions()
            advanceUntilIdle()
            val download = async { durable(AttachmentDownloadPriority.Automatic) }
            fixture.entered.receive().succeed(PAYLOAD)
            assertTrue(download.await())
            assertEquals(1, fixture.automaticDemands.get())
        }

    /** Explicit user-initiated downloads inside an accepted conversation continue to work normally. */
    @Test
    fun manualUserInitiatedDownloadSucceedsInAcceptedConversation() =
        runTest(dispatcher) {
            val download = async { durable(AttachmentDownloadPriority.Interactive) }
            fixture.entered.receive().succeed(PAYLOAD)
            assertTrue(download.await())
            assertEquals(0, fixture.automaticDemands.get())
            assertEquals(1, fixture.explicitDemands.get())
        }

    /**
     * An opened pending invite refuses uncached `Automatic`-priority network fetches at the shared
     * [ConversationAttachmentPresentation] boundary while still serving already-cached local bytes and
     * allowing explicit `Interactive` downloads.
     */
    @Test
    fun openedPendingInviteRefusesAutomaticPresentationDownloadButAllowsManualAndCached() =
        runTest(dispatcher) {
            val request = qualifiedRequest(0)
            val presentation =
                ConversationAttachmentPresentation(
                    appState = fixture.state,
                    accountRef = request.accountRef,
                    groupIdHex = request.groupIdHex,
                    sourceMessageId = { request.sourceMessageIdHex },
                    allowAutomaticNetwork = { false },
                )
            try {
                try {
                    presentation.downloadAttachment(
                        request.messageIdHex,
                        request.attachmentIndex,
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                    )
                    fail("expected automatic download to be refused while invite is pending")
                } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
                    assertEquals(AutomaticAttachmentHold.PendingInvite, deferred.hold)
                }
                assertEquals(0, fixture.automaticDemands.get())
                assertEquals(0, fixture.explicitDemands.get())

                val manual =
                    async {
                        presentation.downloadAttachment(
                            request.messageIdHex,
                            request.attachmentIndex,
                            reference(0),
                            AttachmentDownloadPriority.Interactive,
                        )
                    }
                fixture.entered.receive().succeed(PAYLOAD)
                assertArrayEquals(PAYLOAD, manual.await())
                assertEquals(1, fixture.explicitDemands.get())

                val cached =
                    presentation.downloadAttachment(
                        request.messageIdHex,
                        request.attachmentIndex,
                        reference(0),
                        AttachmentDownloadPriority.Automatic,
                    )
                assertArrayEquals(PAYLOAD, cached)
                assertEquals(0, fixture.automaticDemands.get())
            } finally {
                presentation.dispose()
            }
        }

    /** Once an invite is accepted, uncached `Automatic`-priority presentation downloads proceed normally. */
    @Test
    fun acceptedConversationAllowsUncachedAutomaticPresentationDownload() =
        runTest(dispatcher) {
            val request = qualifiedRequest(1)
            val presentation =
                ConversationAttachmentPresentation(
                    appState = fixture.state,
                    accountRef = request.accountRef,
                    groupIdHex = request.groupIdHex,
                    sourceMessageId = { request.sourceMessageIdHex },
                    allowAutomaticNetwork = { true },
                )
            try {
                val auto =
                    async {
                        presentation.downloadAttachment(
                            request.messageIdHex,
                            request.attachmentIndex,
                            reference(1),
                            AttachmentDownloadPriority.Automatic,
                        )
                    }
                fixture.entered.receive().succeed(PAYLOAD)
                assertArrayEquals(PAYLOAD, auto.await())
                assertEquals(1, fixture.automaticDemands.get())
            } finally {
                presentation.dispose()
            }
        }

    /**
     * Opening a pending invite blocks automatic media, video, voice, custom-emoji, reaction-artwork, and GIPHY
     * materialization policies and refuses [ConversationController.downloadAttachmentSource] at Automatic priority;
     * accepting the invite restores live auto-download policy immediately.
     */
    @Test
    fun openedPendingInviteControllerBlocksAutomaticMediaPoliciesAndSourceDownloads() =
        runTest(dispatcher) {
            val request = qualifiedRequest(0)
            val pendingGroup = groupDetails(request.groupIdHex, pending = true).group
            val controller =
                ConversationController(
                    appState = fixture.state,
                    initialGroup = pendingGroup,
                )
            try {
                assertTrue(controller.automaticMediaBlockedByPendingInvite)
                assertPendingInviteMediaPoliciesBlocked(controller.automaticAttachmentDownloadsPaused())
                try {
                    controller
                        .downloadAttachmentSource(
                            request.messageIdHex,
                            request.attachmentIndex,
                            reference(0),
                            AttachmentDownloadPriority.Automatic,
                        ).use { }
                    fail("expected downloadAttachmentSource to refuse Automatic network fetch on pending invite")
                } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
                    assertEquals(AutomaticAttachmentHold.PendingInvite, deferred.hold)
                }
                assertEquals(0, fixture.automaticDemands.get())

                val peerSender = "22".repeat(32)
                controller.group = pendingGroup.copy(pendingConfirmation = false)
                assertFalse(controller.automaticMediaBlockedByPendingInvite)
                assertTrue(controller.automaticAttachmentDownloadsPaused(senderPubkeyHex = peerSender))

                fixture.state.runtimeMirrors.blocks.install(
                    BlockListSnapshotFfi(0uL, emptyList()),
                    accountRef = ACCOUNT,
                )
                assertFalse(controller.automaticAttachmentDownloadsPaused(senderPubkeyHex = peerSender))
            } finally {
                controller.onCleared()
            }
        }

    /**
     * Every opened-conversation automatic media, custom-emoji, reaction-artwork, GIPHY, and sticker surface
     * enforces the pending-invite gate.
     */
    @Test
    fun openedConversationMediaSurfacesGatePendingInvites() {
        val pausedSurfaces =
            listOf(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaImageBubbles.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaFileBubble.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaVideo.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaVideoGridTile.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/MediaVoice.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/PublicJpegMessagePreviews.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/ReceivedMessageEmoji.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/reactions/ReactionArtworkSource.kt",
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/RemoteGiphyMediaBubble.kt",
            )
        pausedSurfaces.forEach(::assertControllerPausedSurface)
        val policySource =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentDownloadPolicy.kt",
            )
        assertTrue(
            "automaticEncryptedAttachmentDownloadsPaused must delegate to automaticAttachmentDownloadsPaused",
            "return automaticAttachmentDownloadsPaused(" in policySource,
        )
        val stickerSource =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/conversation/stickers/StickerImage.kt")
        assertTrue(
            "StickerImage.kt must check controller.automaticMediaBlockedFor(...)",
            "controller.automaticMediaBlockedFor(" in stickerSource,
        )
    }

    private fun assertControllerPausedSurface(path: String) {
        val controllerPausedPattern =
            Regex("""controller\??\.automatic(?:Encrypted)?AttachmentDownloadsPaused\(""")
        val appStatePausedPattern = Regex("""appState\.automaticAttachmentDownloadsPaused\(""")
        val controllerFallbackPattern =
            Regex(
                """controller\?\.automaticAttachmentDownloadsPaused\([^)]*\)\s*\?:\s*""" +
                    """appState\.automaticAttachmentDownloadsPaused\(\)""",
            )
        val fallbackAllowed =
            "src/main/java/dev/ipf/whitenoise/android/ui/conversation/messages/PublicJpegMessagePreviews.kt"
        val source = appModuleSource(path)
        assertTrue(
            "$path must call controller.automaticAttachmentDownloadsPaused(...) or " +
                "automaticEncryptedAttachmentDownloadsPaused(...)",
            controllerPausedPattern.containsMatchIn(source),
        )
        val appStateMatches = appStatePausedPattern.findAll(source).count()
        if (path == fallbackAllowed) {
            assertEquals("$path may only use appState pause once as fallback", 1, appStateMatches)
            assertTrue(
                "$path must gate appState pause behind controller?.",
                controllerFallbackPattern.containsMatchIn(source),
            )
        } else {
            assertEquals("$path must not bypass controller pause with appState", 0, appStateMatches)
        }
    }

    private fun assertPendingInviteMediaPoliciesBlocked(paused: Boolean) {
        assertTrue(paused)
        assertFalse(
            shouldMaterializeAttachmentAutomatically(
                mine = false,
                mediaAutoDownloadAllowed = true,
                automaticDownloadsPaused = paused,
            ),
        )
        assertFalse(
            shouldStartVideoAttachmentDownload(
                mine = false,
                videoAutoDownload = true,
                automaticDownloadsPaused = paused,
                hasCachedAttachment = false,
                hasCachedFile = false,
            ),
        )
        assertFalse(
            shouldStartVoiceAttachmentDownload(
                mine = false,
                audioAutoDownload = true,
                automaticDownloadsPaused = paused,
                hasCachedAttachment = false,
                hasCachedFile = false,
            ),
        )
        assertFalse(
            reactionArtworkAutoDownloadAllowed(
                mediaAutoDownloadAllowed = true,
                automaticDownloadsPaused = paused,
            ),
        )
        assertFalse(
            shouldLoadRemoteGiphyMedia(
                automaticDownloadsPaused = paused,
                automaticAllowed = true,
                manualRequest = false,
            ),
        )
    }

    private suspend fun durable(priority: AttachmentDownloadPriority): Boolean {
        val request = qualifiedRequest(0)
        return fixture.state.downloadAttachmentForDurableWork(request, priority)
    }

    private suspend fun expectDeferred(
        type: MediaAutoDownloadType?,
        hold: AutomaticAttachmentHold,
    ) {
        try {
            durable(AttachmentDownloadPriority.Automatic)
            fail("expected AttachmentAutomaticPolicyDeferredException with hold=$hold")
        } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
            assertEquals(type, deferred.type)
            assertEquals(hold, deferred.hold)
            assertFalse(hold.waits)
            assertFalse(isTransientAttachmentDownloadFailure(deferred))
        }
    }

    private suspend fun expectTransientSourceFailure(hold: AutomaticAttachmentHold) {
        try {
            durable(AttachmentDownloadPriority.Automatic)
            fail("expected AttachmentSourceUnavailableException with hold=$hold")
        } catch (unavailable: AttachmentSourceUnavailableException) {
            assertEquals(hold, unavailable.hold)
            assertTrue(isTransientAttachmentDownloadFailure(unavailable))
            assertTrue(shouldRetryAttachmentDownloadWork(transientRetrySpent = false, failure = unavailable))
            assertFalse(shouldRetryAttachmentDownloadWork(transientRetrySpent = true, failure = unavailable))
        }
    }

    private fun worker(
        appContext: Context,
        runAttemptCount: Int,
        request: AttachmentTransferRequest,
        download: PerformDurableAttachmentDownload,
    ): AttachmentDownloadWorker =
        TestListenableWorkerBuilder
            .from<AttachmentDownloadWorker>(appContext, AttachmentDownloadWorker::class.java)
            .setWorkerFactory(
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ) = AttachmentDownloadWorker(appContext, workerParameters, download)
                },
            ).setInputData(AttachmentDownloadWorkData.encode(request))
            .setRunAttemptCount(runAttemptCount)
            .build()

    private fun setWifiNetwork() {
        val state = fixture.state
        state.network.hasActiveNetworkSnapshot = true
        state.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
        state.network.validatedInternetNetworks.update(1L, available = true)
    }

    private fun groupDetails(
        groupIdHex: String,
        pending: Boolean,
    ) = testGroupMutationResult(listOf(ACCOUNT_ID), emptyList()).details.let { details ->
        details.copy(group = details.group.copy(groupIdHex = groupIdHex, pendingConfirmation = pending))
    }

    private fun account() = stateBAccount(ACCOUNT, ACCOUNT_ID).copy(running = true)

    private companion object {
        val ACCOUNT_ID = "aa".repeat(32)
        val SENDER_ID = "bb".repeat(32)
        val PAYLOAD = byteArrayOf(1, 2, 3, 4)
    }
}
