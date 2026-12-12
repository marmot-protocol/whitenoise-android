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
import kotlinx.coroutines.test.TestScope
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

/** Automatic attachment guards for pending invites, unresolved groups, blocked senders, and unreadable block lists. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AutomaticAttachmentSourceGuardTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: MediaDownloadIntegrationFixture

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = MediaDownloadIntegrationFixture(accounts = listOf(account()), seedEmptyBlockList = false)
        fixture.state.network.apply {
            hasActiveNetworkSnapshot = true
            activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
            validatedInternetNetworks.update(1L, available = true)
        }
    }

    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.closeAndDrain(dispatcher)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pendingInviteDefersDurableAutomaticWorkBeforeLookup() =
        runTest(dispatcher) {
            fixture.onGroupDetails = { _, groupIdHex -> groupDetails(groupIdHex, pending = true) }
            expectDeferred(type = null, hold = AutomaticAttachmentHold.PendingInvite)
            assertNoAutoWork(noHistoryReads = true)
        }

    @Test
    fun unresolvedGroupDetailsFailsClosedBeforeLookupAndRetries() =
        runTest(dispatcher) {
            fixture.onGroupDetails = { _, _ -> error("group details unavailable") }
            expectTransientSourceFailure(AutomaticAttachmentHold.GroupUnavailable)
            assertNoAutoWork(noHistoryReads = true)
        }

    @Test
    fun blockedSenderDefersDurableAutomaticWork() =
        runTest(dispatcher) {
            fixture.onIsUserBlocked = { _, _ -> true }
            expectDeferred(type = MediaAutoDownloadType.Image, hold = AutomaticAttachmentHold.BlockedSender)
            assertNoAutoWork()
        }

    @Test
    fun unreadableBlockListFailsClosedAndRetriesForDurableAutomaticWork() =
        runTest(dispatcher) {
            fixture.onIsUserBlocked = { _, _ -> error("block list unavailable") }
            expectTransientSourceFailure(AutomaticAttachmentHold.BlockStateUnavailable)
            assertNoAutoWork()
        }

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
            val r = qualifiedRequest(0)
            val state = fixture.state
            state.scheduleReceivedMessageAttachments(r.accountRef, r.groupIdHex, r.messageIdHex, 1_000L, SENDER_ID)
            assertNoAutoWork(noHistoryReads = true)
            expectTransientSourceFailure(AutomaticAttachmentHold.BlockStateUnavailable)
            assertNoAutoWork()
            mirror.stop()
        }

    @Test
    fun durableWorkerRetriesTransientGroupDetailsFailureAndSucceedsOnRecovery() =
        runTest(dispatcher) {
            val appContext = ApplicationProvider.getApplicationContext<Context>()
            val request = qualifiedRequest(0)
            attachmentIntentStore(appContext).resetTransientRetry(request)
            val groupReads = AtomicInteger(0)
            fixture.onGroupDetails = { _, groupIdHex ->
                if (groupReads.incrementAndGet() == 1) error("transient storage busy")
                groupDetails(groupIdHex, pending = false)
            }
            fixture.state.refreshNativeAttachmentPermissions()
            advanceUntilIdle()
            val runWorker: suspend (Int) -> ListenableWorker.Result = { attempt ->
                worker(appContext, attempt, request).doWork()
            }
            assertEquals(ListenableWorker.Result.retry(), runWorker(0))
            assertNoAutoWork()
            assertEquals(ListenableWorker.Result.success(), completeWithPayload { runWorker(1) })
            assertEquals(1, fixture.automaticDemands.get())
        }

    @Test
    fun acceptedGroupWithUnblockedSenderDownloadsAutomatically() =
        runTest(dispatcher) {
            fixture.state.refreshNativeAttachmentPermissions()
            advanceUntilIdle()
            assertTrue(completeWithPayload { durable(AttachmentDownloadPriority.Automatic) })
            assertEquals(1, fixture.automaticDemands.get())
        }

    @Test
    fun manualUserInitiatedDownloadSucceedsInAcceptedConversation() =
        runTest(dispatcher) {
            assertTrue(completeWithPayload { durable(AttachmentDownloadPriority.Interactive) })
            assertNoAutoWork()
            assertEquals(1, fixture.explicitDemands.get())
        }

    @Test
    fun openedPendingInviteRefusesAutomaticPresentationDownloadButAllowsManualAndCached() =
        runTest(dispatcher) {
            val request = qualifiedRequest(0)
            withPresentation(request, allowAutomaticNetwork = false) { presentation ->
                assertPendingInviteDeferred("expected automatic download to be refused while invite is pending") {
                    presentation.download(request, 0, AttachmentDownloadPriority.Automatic)
                }
                assertNoAutoWork()
                assertEquals(0, fixture.explicitDemands.get())
                val manual =
                    completeWithPayload { presentation.download(request, 0, AttachmentDownloadPriority.Interactive) }
                assertArrayEquals(PAYLOAD, manual)
                assertEquals(1, fixture.explicitDemands.get())
                assertArrayEquals(PAYLOAD, presentation.download(request, 0, AttachmentDownloadPriority.Automatic))
                assertNoAutoWork()
            }
        }

    @Test
    fun acceptedConversationAllowsUncachedAutomaticPresentationDownload() =
        runTest(dispatcher) {
            val request = qualifiedRequest(1)
            withPresentation(request, allowAutomaticNetwork = true) { presentation ->
                val auto =
                    completeWithPayload { presentation.download(request, 1, AttachmentDownloadPriority.Automatic) }
                assertArrayEquals(PAYLOAD, auto)
                assertEquals(1, fixture.automaticDemands.get())
            }
        }

    @Test
    fun openedPendingInviteControllerBlocksAutomaticMediaPoliciesAndSourceDownloads() =
        runTest(dispatcher) {
            val request = qualifiedRequest(0)
            val pendingGroup = groupDetails(request.groupIdHex, pending = true).group
            val controller = ConversationController(appState = fixture.state, initialGroup = pendingGroup)
            try {
                assertTrue(controller.automaticMediaBlockedByPendingInvite)
                assertPendingInviteMediaPoliciesBlocked(controller.automaticAttachmentDownloadsPaused())
                assertPendingInviteDeferred(
                    "expected downloadAttachmentSource to refuse Automatic network fetch on pending invite",
                ) {
                    controller
                        .downloadAttachmentSource(
                            request.messageIdHex,
                            request.attachmentIndex,
                            reference(0),
                            AttachmentDownloadPriority.Automatic,
                        ).use { }
                }
                assertNoAutoWork()
                val peerSender = "22".repeat(32)
                controller.group = pendingGroup.copy(pendingConfirmation = false)
                assertFalse(controller.automaticMediaBlockedByPendingInvite)
                assertTrue(controller.automaticAttachmentDownloadsPaused(senderPubkeyHex = peerSender))
                fixture.state.runtimeMirrors.blocks
                    .install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT)
                assertFalse(controller.automaticAttachmentDownloadsPaused(senderPubkeyHex = peerSender))
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun openedConversationMediaSurfacesGatePendingInvites() {
        PAUSED_SURFACES.forEach(::assertControllerPausedSurface)
        val policySource = appModuleSource("$UI_CONV/media/AttachmentDownloadPolicy.kt")
        assertTrue(
            "automaticEncryptedAttachmentDownloadsPaused must delegate to automaticAttachmentDownloadsPaused",
            "return automaticAttachmentDownloadsPaused(" in policySource,
        )
        val stickerSource = appModuleSource("$UI_CONV/stickers/StickerImage.kt")
        assertTrue(
            "StickerImage.kt must check controller.automaticMediaBlockedFor(...)",
            "controller.automaticMediaBlockedFor(" in stickerSource,
        )
    }

    private fun assertNoAutoWork(noHistoryReads: Boolean = false) {
        if (noHistoryReads) assertEquals(0, fixture.historyPageReads.get())
        assertEquals(0, fixture.automaticDemands.get())
    }

    private suspend fun <T> TestScope.completeWithPayload(block: suspend () -> T): T {
        val job = async { block() }
        fixture.entered.receive().succeed(PAYLOAD)
        return job.await()
    }

    private suspend fun assertPendingInviteDeferred(
        message: String,
        block: suspend () -> Unit,
    ) {
        try {
            block()
            fail(message)
        } catch (deferred: AttachmentAutomaticPolicyDeferredException) {
            assertEquals(AutomaticAttachmentHold.PendingInvite, deferred.hold)
        }
    }

    private suspend fun withPresentation(
        request: AttachmentTransferRequest,
        allowAutomaticNetwork: Boolean,
        block: suspend (ConversationAttachmentPresentation) -> Unit,
    ) {
        val presentation =
            ConversationAttachmentPresentation(
                fixture.state,
                request.accountRef,
                request.groupIdHex,
                sourceMessageId = { request.sourceMessageIdHex },
                allowAutomaticNetwork = { allowAutomaticNetwork },
            )
        try {
            block(presentation)
        } finally {
            presentation.dispose()
        }
    }

    private suspend fun ConversationAttachmentPresentation.download(
        request: AttachmentTransferRequest,
        index: Int,
        priority: AttachmentDownloadPriority,
    ) = downloadAttachment(request.messageIdHex, request.attachmentIndex, reference(index), priority)

    private fun assertControllerPausedSurface(path: String) {
        val source = appModuleSource(path)
        assertTrue(
            "$path must call controller.automaticAttachmentDownloadsPaused(...) or " +
                "automaticEncryptedAttachmentDownloadsPaused(...)",
            CONTROLLER_PAUSED_PATTERN.containsMatchIn(source),
        )
        val appStateMatches = APP_STATE_PAUSED_PATTERN.findAll(source).count()
        if (path == FALLBACK_ALLOWED_SURFACE) {
            assertEquals("$path may only use appState pause once as fallback", 1, appStateMatches)
            assertTrue(
                "$path must gate appState pause behind controller?.",
                CONTROLLER_FALLBACK_PATTERN.containsMatchIn(source),
            )
        } else {
            assertEquals("$path must not bypass controller pause with appState", 0, appStateMatches)
        }
    }

    private fun assertPendingInviteMediaPoliciesBlocked(paused: Boolean) {
        assertTrue(paused)
        assertFalse(shouldMaterializeAttachmentAutomatically(mine = false, true, automaticDownloadsPaused = paused))
        assertFalse(shouldStartVideoAttachmentDownload(mine = false, true, paused, false, hasCachedFile = false))
        assertFalse(shouldStartVoiceAttachmentDownload(mine = false, true, paused, false, hasCachedFile = false))
        assertFalse(reactionArtworkAutoDownloadAllowed(mediaAutoDownloadAllowed = true, paused))
        assertFalse(shouldLoadRemoteGiphyMedia(paused, automaticAllowed = true, manualRequest = false))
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
    ): AttachmentDownloadWorker {
        val factory =
            object : WorkerFactory() {
                override fun createWorker(
                    ctx: Context,
                    name: String,
                    params: WorkerParameters,
                ) = AttachmentDownloadWorker(ctx, params) { _, target, priority ->
                    fixture.state.downloadAttachmentForDurableWork(target, priority)
                }
            }
        return TestListenableWorkerBuilder
            .from<AttachmentDownloadWorker>(appContext, AttachmentDownloadWorker::class.java)
            .setWorkerFactory(factory)
            .setInputData(AttachmentDownloadWorkData.encode(request))
            .setRunAttemptCount(runAttemptCount)
            .build()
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
        const val UI_CONV = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        const val FALLBACK_ALLOWED_SURFACE = "$UI_CONV/messages/PublicJpegMessagePreviews.kt"
        val PAUSED_SURFACES =
            listOf(
                "$UI_CONV/media/MediaImageBubbles.kt",
                "$UI_CONV/media/MediaFileBubble.kt",
                "$UI_CONV/media/MediaVideo.kt",
                "$UI_CONV/media/MediaVideoGridTile.kt",
                "$UI_CONV/media/MediaVoice.kt",
                FALLBACK_ALLOWED_SURFACE,
                "$UI_CONV/messages/ReceivedMessageEmoji.kt",
                "$UI_CONV/reactions/ReactionArtworkSource.kt",
                "$UI_CONV/media/RemoteGiphyMediaBubble.kt",
            )
        val CONTROLLER_PAUSED_PATTERN = Regex("""controller\??\.automatic(?:Encrypted)?AttachmentDownloadsPaused\(""")
        val APP_STATE_PAUSED_PATTERN = Regex("""appState\.automaticAttachmentDownloadsPaused\(""")
        val CONTROLLER_FALLBACK_PATTERN =
            Regex(
                """controller\?\.automaticAttachmentDownloadsPaused\([^)]*\)\s*\?:\s*""" +
                    """appState\.automaticAttachmentDownloadsPaused\(\)""",
            )
    }
}
