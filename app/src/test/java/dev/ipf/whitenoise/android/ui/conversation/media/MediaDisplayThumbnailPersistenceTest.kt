package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.percentOffset
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.AttachmentOpenDestination
import dev.ipf.whitenoise.android.state.AttachmentTransferRequest
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.cacheThumbnail
import dev.ipf.whitenoise.android.state.clearMediaDiskCaches
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.msgMediaPng
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Production bubble ownership while the encoder is busy or a cache removal races an original load. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaDisplayThumbnailPersistenceTest {
    private val effectJobs = MainLooperEffectJobs()

    @get:Rule val composeRule = createComposeRule(effectContext = effectJobs)
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController

    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        controller = fixture.groupController()
    }

    @After
    fun tearDown() = fixture.close()

    /** A non-active account reuses its existing L1 pixels before any native metadata or original read. */
    @Test
    fun nonActiveAccountUsesItsMemoryThumbnailOnTheFirstFrame() {
        controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = conversationTimelineTestGroup().copy(groupIdHex = MediaDownloadIntegrationFixture.GROUP),
                accountRefOverride = MediaDownloadIntegrationFixture.ACCOUNT,
            )
        controller.cacheThumbnail(request(0).messageIdHex, 0, Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
        fixture.activateAccount("another-synthetic-account")
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        composeRule.onNodeWithContentDescription(reference(0).fileName).assertIsDisplayed()
        assertEquals(0, fixture.nativeAssetReads.get())
        assertEquals(0, fixture.calls.size)
        composeRule.mainClock.autoAdvance = true
    }

    /** A still-visible L1 image waits for an occupied encoder and persists when that encoder becomes free. */
    @Test
    fun busyEncoderEventuallyPersistsAVisibleMemoryHit() {
        fixture.setNativePhase(0, AttachmentTransferStateFfi.READY)
        runBlocking {
            fixture.state.displayThumbnailWrites.permit
                .acquire()
        }
        controller.cacheThumbnail(request(0).messageIdHex, 0, Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        awaitLoaded()
        assertEquals(0L, fixture.thumbnails.residentBytes())
        fixture.state.displayThumbnailWrites.permit
            .release()
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            fixture.thumbnails.residentBytes() > 0L
        }
        assertEquals(0, fixture.nativeAssetReads.get())
    }

    /** A first view with empty L1 and L2 decodes its original and then leaves a matching derivative in the L2 store. */
    @Test
    fun firstViewDecodeOfAnOriginalPersistsAMatchingDerivativeToTheEncryptedStore() {
        fixture.enableAutomaticImages()
        fixture.setNativePhase(0, AttachmentTransferStateFfi.READY)
        fixture.retainNatively(0, imageBytes())
        val key =
            mediaCacheKey(
                MediaDownloadIntegrationFixture.ACCOUNT,
                MediaDownloadIntegrationFixture.GROUP,
                request(0).messageIdHex,
                0,
            )
        assertEquals(null, fixture.thumbnails.readStoredByAttachmentKey(key))
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        awaitLoaded()
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            fixture.thumbnails.residentBytes() > 0L
        }
        val stored = checkNotNull(fixture.thumbnails.readStoredByAttachmentKey(key))
        assertEquals(key, stored.source.attachmentKey)
        assertEquals(reference(0).ciphertextSha256, stored.source.ciphertextTag)
        assertEquals(reference(0).sourceEpoch, stored.source.sourceEpoch)
        stored.thumbnail.bitmap.recycle()
    }

    /** A pending outgoing photo is not a seed: its seed-shaped reference still decodes the local bytes and opens. */
    @Test
    fun pendingOutgoingPhotoWithSeedShapedReferenceDecodesItsLocalBytesAndOpensTheViewer() {
        val pending = queuePendingPhoto()
        val opened = AtomicInteger()
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaImageBubble(
                    item = pending,
                    reference = seedShapedReference(),
                    attachmentIndex = 0,
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = { opened.incrementAndGet() },
                    mine = true,
                    uploading = true,
                )
            }
        }
        awaitDisplayed(SEED_SHAPED_FILE_NAME)
        // The centered upload indicator absorbs taps, so tap the photo itself near its corner.
        composeRule.onNodeWithContentDescription(SEED_SHAPED_FILE_NAME).performTouchInput {
            click(percentOffset(0.15f, 0.15f))
        }
        composeRule.waitForIdle()
        assertEquals(1, opened.get())
    }

    /** Every pending outgoing album tile with a seed-shaped reference decodes its local bytes and opens on itself. */
    @Test
    fun pendingOutgoingAlbumTileWithSeedShapedReferenceDecodesItsLocalBytesAndOpensTheViewer() {
        val pending = queuePendingPhoto(listOf(SEED_SHAPED_FILE_NAME, SECOND_SEED_SHAPED_FILE_NAME))
        val openedIndexes = mutableListOf<Int>()
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaVisualGridBubble(
                    item = pending,
                    attachments =
                        listOf(
                            IndexedValue(0, seedShapedReference()),
                            IndexedValue(1, seedShapedReference().copy(fileName = SECOND_SEED_SHAPED_FILE_NAME)),
                        ),
                    controller = controller,
                    appState = fixture.state,
                    onOpenConversationMedia = { openedIndexes += it.tappedAttachmentIndex },
                    mine = true,
                    uploading = true,
                )
            }
        }
        listOf(SEED_SHAPED_FILE_NAME, SECOND_SEED_SHAPED_FILE_NAME).forEachIndexed { index, fileName ->
            awaitDisplayed(fileName)
            composeRule.onNodeWithContentDescription(fileName).performClick()
            composeRule.waitForIdle()
            assertEquals((0..index).toList(), composeRule.runOnIdle { openedIndexes.toList() })
        }
    }

    /** Disposing a visible image cancels its queued persistence before the encoder is released. */
    @Test
    fun disposedMemoryHitCannotWriteAfterWaitingForTheEncoder() {
        runBlocking {
            fixture.state.displayThumbnailWrites.permit
                .acquire()
        }
        controller.cacheThumbnail(request(0).messageIdHex, 0, Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888))
        var shown by mutableStateOf(true)
        composeRule.setContent { WhiteNoiseTheme { if (shown) Bubble() } }
        awaitLoaded()
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
        fixture.state.displayThumbnailWrites.permit
            .release()
        runBlocking {
            fixture.state.displayThumbnailWrites.permit
                .acquire()
            fixture.state.displayThumbnailWrites.permit
                .release()
        }
        assertEquals(0L, fixture.thumbnails.residentBytes())
    }

    /** A cache-only wipe during a native original read must restart the current loader. */
    @Test
    fun clearDuringAnOriginalLoadCannotLeaveTheBubbleBlank() {
        fixture.enableAutomaticImages()
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            fixture.calls.size == 1
        }
        runBlocking(kotlinx.coroutines.Dispatchers.IO) { fixture.state.clearMediaDiskCaches() }
        composeRule.runOnIdle { fixture.calls.single().succeed(imageBytes()) }
        awaitLoaded()
        assertEquals(1, fixture.calls.size)
    }

    /** Cleanup retires the previous oversized-source affordance before offering a fresh download. */
    @Test
    fun aNewDownloadClearsTheOversizedStateForACleanedOriginal() {
        fixture.retainNatively(0, imageBytes())
        fixture.nativeAssetDeclaredBytes = Long.MAX_VALUE.toULong()
        var loadState: ImageLoadState? = null
        composeRule.setThemed { loadState = ObserveLoad() }
        composeRule.runOnIdle { checkNotNull(loadState).decodeRequest.onSizeChanged(IntSize(128, 128)) }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            loadState?.tooLargeToPreview == true
        }
        composeRule.runOnIdle {
            fixture.setNativePhase(0, AttachmentTransferStateFfi.CLEANED_BY_SETTING)
            armOriginalDownload()
        }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            loadState?.tooLargeToPreview == false
        }
        assertEquals(0, fixture.calls.size)
        assertEquals(0, fixture.nativeAssetReads.get())
    }

    /** A user request for a cleaned original reaches durable scheduling while passive loading stays suppressed. */
    @Test
    fun cleanedOriginalDownloadIntentEnqueuesInteractiveWork() {
        fixture.setNativePhase(0, AttachmentTransferStateFfi.CLEANED_BY_SETTING)
        val transfer = armOriginalDownload()
        composeRule.setContent { WhiteNoiseTheme { Bubble() } }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            fixture.state.hasInteractive(transfer)
        }
        assertTrue(controller.hasAttachmentDownloadIntent(request(0).messageIdHex, 0))
        assertEquals(0, fixture.calls.size)
        assertEquals(0, fixture.nativeAssetReads.get())
    }

    /** A revoked metadata-read owner cannot restore durable demand after its native call returns. */
    @Test
    fun cancelledMetadataCheckCannotReenqueueTheOriginalDownload() {
        fixture.setNativePhase(0, AttachmentTransferStateFfi.CLEANED_BY_SETTING)
        val transfer = armOriginalDownload()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owners = ConcurrentHashMap.newKeySet<Job>()
        fixture.onNativeSnapshot = {
            owners += effectJobs.currentMainOwner()
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        var shown by mutableStateOf(true)
        try {
            composeRule.setContent { WhiteNoiseTheme { if (shown) ObserveLoad() } }
            composeRule.waitUntil(10_000) { entered.count == 0L }
            composeRule.runOnIdle {
                val request = checkNotNull(fixture.state.attachmentOpens.openRequest(transfer))
                fixture.state.attachmentOpens.cancelOpen(request)
                fixture.state.clearInteractiveAttachmentDownloadIntent(transfer)
                shown = false
            }
            composeRule.waitForIdle()
            release.countDown()
            composeRule.waitUntil(10_000) {
                composeRule.waitForIdle()
                owners.all { it.isCompleted }
            }
            assertTrue(!fixture.state.hasInteractive(transfer))
            assertEquals(0, fixture.calls.size)
        } finally {
            release.countDown()
        }
    }

    /**
     * Re-arming an intent after availability changes cannot cancel its already-running visual producer.
     *
     * Every Compose job that reads native transfer state is recorded, not only the first — a short-lived
     * refresh can read before the long-lived producer does and has finished, uncancelled, by the check.
     */
    @Test
    fun durableAvailabilityDoesNotRestartAnInFlightOriginalLoad() {
        val transfer = armOriginalDownload()
        var state: ImageLoadState? = null
        composeRule.setContent { WhiteNoiseTheme { state = ObserveLoad() } }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            state?.startDownload == true && state?.downloadActionReady == true && fixture.state.hasInteractive(transfer)
        }
        val producers = ConcurrentHashMap.newKeySet<Job>()
        fixture.onNativeSnapshot = {
            effectJobs.currentMainOwnerOrNull()?.let(producers::add)
        }
        composeRule.runOnIdle { checkNotNull(state).decodeRequest.onSizeChanged(IntSize(128, 128)) }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            fixture.calls.size == 1 && producers.any { it.isActive }
        }
        composeRule.runOnIdle { fixture.state.cacheMediaPlaintext(request(0).cacheKey(), imageBytes()) }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            !controller.hasAttachmentDownloadIntent(request(0).messageIdHex, 0)
        }
        composeRule.runOnIdle {
            assertTrue("a producer was cancelled: $producers", producers.none { it.isCancelled })
            assertTrue("no producer is still loading: $producers", producers.any { it.isActive })
            fixture.calls.single().succeed(imageBytes())
        }
        composeRule.waitUntil(10_000) {
            composeRule.waitForIdle()
            state?.presentation != null
        }
        assertEquals(1, fixture.calls.size)
    }

    /** Preserves foreground demand while modeling scheduler registration that must be restored by the loader. */
    private fun armOriginalDownload(): AttachmentTransferRequest {
        fixture.state.attachmentOpens.setDestination(
            AttachmentOpenDestination(
                accountRef = MediaDownloadIntegrationFixture.ACCOUNT,
                groupIdHex = MediaDownloadIntegrationFixture.GROUP,
                navigationGeneration = 1L,
            ),
        )
        val transfer = MediaDownloadIntegrationFixture.qualifiedRequest(0)
        assertTrue(controller.requestAttachmentDownload(request(0).messageIdHex, 0))
        fixture.state.clearInteractiveAttachmentDownloadIntent(transfer)
        assertTrue(!fixture.state.hasInteractive(transfer))
        assertTrue(controller.hasAttachmentDownloadIntent(request(0).messageIdHex, 0))
        return transfer
    }

    /** Captures the actual Compose owners before native metadata reads dispatch to IO. */
    private class MainLooperEffectJobs :
        AbstractCoroutineContextElement(Key),
        ThreadContextElement<Job?> {
        private val current = ThreadLocal<Job?>()
        private val mainJobs = ConcurrentHashMap.newKeySet<Job>()

        override fun updateThreadContext(context: CoroutineContext): Job? {
            val previous = current.get()
            val job = context[Job]
            current.set(job)
            if (job != null && Looper.myLooper() == Looper.getMainLooper()) mainJobs += job
            return previous
        }

        override fun restoreThreadContext(
            context: CoroutineContext,
            oldState: Job?,
        ) {
            current.set(oldState)
        }

        /** Requires a Compose effect owner for a test that deliberately blocks its metadata read. */
        fun currentMainOwner(): Job = checkNotNull(currentMainOwnerOrNull()) { "the read has no Compose owner" }

        /** Ignores app-owned native snapshots while locating the Compose producer under test. */
        @OptIn(ExperimentalCoroutinesApi::class)
        fun currentMainOwnerOrNull(): Job? {
            var job = current.get()
            while (job != null && job !in mainJobs) {
                job = job.parent
            }
            return job
        }

        private companion object Key : CoroutineContext.Key<MainLooperEffectJobs>
    }

    /** Mounts the production loader with layout admission controlled separately by the test. */
    @Composable
    private fun ObserveLoad(): ImageLoadState =
        rememberImageLoadState(
            controller = controller,
            appState = fixture.state,
            messageIdHex = request(0).messageIdHex,
            attachmentIndex = 0,
            reference = reference(0),
            mine = false,
            decodeKeys = listOf(controller, request(0).messageIdHex),
            fallbackAspectRatio = 1f,
            intentIdentity = "thumbnail-cleanup-source",
            failureLogTag = "ThumbnailPersistenceTest",
            failureLogMessage = "synthetic failure",
        )

    /** Mounts the shipping image path with a synthetic received row. */
    @Composable
    private fun Bubble() {
        MediaImageBubble(
            item = localTimelineMessage(timelineAppMessage(request(0).messageIdHex)),
            reference = reference(0),
            attachmentIndex = 0,
            controller = controller,
            appState = fixture.state,
            onOpenConversationMedia = {},
            mine = false,
        )
    }

    /**
     * Queues one in-memory PNG as a pending outgoing send and returns its optimistic row, which is not a seed. Sending
     * needs a resolved self member, so this swaps in a fixture whose active account appears in the group roster.
     */
    private fun queuePendingPhoto(fileNames: List<String> = listOf(SEED_SHAPED_FILE_NAME)): TimelineMessage =
        runBlocking {
            controller.onCleared()
            fixture.close()
            fixture =
                MediaDownloadIntegrationFixture(
                    accounts = listOf(ShotsFixtures.account(MediaDownloadIntegrationFixture.ACCOUNT, SELF_ID)),
                )
            controller =
                ConversationController(
                    appState = fixture.state,
                    initialGroup = conversationTimelineTestGroup().copy(groupIdHex = selfRoster().groupIdHex),
                    initialMemberSnapshot =
                        GroupMemberSnapshot(
                            listOf(
                                AppGroupMemberRecordFfi(
                                    memberIdHex = SELF_ID,
                                    account = MediaDownloadIntegrationFixture.ACCOUNT,
                                    local = true,
                                ),
                            ),
                        ),
                    groupRosterReader = { _, _ -> selfRoster() },
                )
            controller.retryMembers()
            assertTrue("the pending-photo controller must be able to send", controller.canSendMessages)
            val attachments = fileNames.map { PendingAttachment(imageBytes(), "image/png", it, "16x16") }
            val queued = requireNotNull(controller.queueAttachments(attachments = attachments, caption = null))
            val pending =
                TimelineMessage(
                    id = queued.key,
                    record = queued.optimistic,
                    status = MessageStatus.Pending,
                    timelineOrder = queued.optimisticOrder,
                )
            assertTrue(controller.pendingAttachmentsList(pending.record.messageIdHex).all { it.inMemoryBytes != null })
            pending
        }

    /** The stable authoritative roster in which the fixture's active account is the only, local member. */
    private fun selfRoster() =
        GroupRosterFfi(
            groupIdHex = MediaDownloadIntegrationFixture.GROUP,
            members =
                listOf(
                    GroupMemberDetailsFfi(
                        memberIdHex = SELF_ID,
                        account = MediaDownloadIntegrationFixture.ACCOUNT,
                        local = true,
                        isAdmin = true,
                        isSelf = true,
                        npub = "npub-$SELF_ID",
                        displayName = null,
                    ),
                ),
            epoch = 1uL,
            rosterRevision = 1uL,
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = 1u,
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** A reference with no locators, hashes or epoch, the shape a first-frame seed has but without being one. */
    private fun seedShapedReference() =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "",
            plaintextSha256 = "",
            nonceHex = "",
            fileName = SEED_SHAPED_FILE_NAME,
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 0uL,
            dim = "16x16",
            thumbhash = null,
        )

    /** Waits until an image with [description] is shown. */
    private fun awaitDisplayed(description: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Waits for actual displayed-image semantics before changing encoder ownership. */
    private fun awaitLoaded() {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(reference(0).fileName).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Supplies a valid small native body for the clear-during-load regression. */
    private fun imageBytes() = msgMediaPng(verifyDecodes = false)

    /** Constants shared by the pending-photo tests. */
    private companion object {
        /** File name a seed-shaped reference carries. */
        const val SEED_SHAPED_FILE_NAME = "pending-photo.png"

        /** File name of the album's second seed-shaped frame. */
        const val SECOND_SEED_SHAPED_FILE_NAME = "pending-photo-2.png"

        /** Synthetic account ID for the pending-photo sender. */
        val SELF_ID = "5a".repeat(32)
    }
}
