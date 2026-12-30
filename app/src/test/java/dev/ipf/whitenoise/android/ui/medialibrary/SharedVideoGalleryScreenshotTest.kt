package dev.ipf.whitenoise.android.ui.medialibrary

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.NetworkCapabilities
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.PolicyBlockReasonFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import dev.ipf.whitenoise.android.media.Thumbhash
import dev.ipf.whitenoise.android.media.videoFixture
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentDownloadGate
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheKey
import dev.ipf.whitenoise.android.state.defaultNetworkCapabilitiesFor
import dev.ipf.whitenoise.android.state.networkTypesFor
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentOpenTestTag
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Runs the production shared Videos destination with local metadata and controllable native transfers. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SharedVideoGalleryScreenshotTest : ShotsComposeV2Test() {
    private val fixture = MediaDownloadIntegrationFixture()
    private val mounted = mutableStateOf(true)
    private val category = mutableStateOf(SharedContentCategory.Media)
    private var galleryBackDispatcher: OnBackPressedDispatcher? = null
    private val arrivingCategories = mutableStateOf(emptySet<AttachmentCategoryFfi>())
    private val galleryLifecycle =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }

    /** Disposes gallery observers before closing the native fixture. */
    @After
    fun closeLibrary() {
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        fixture.close()
    }

    /** Shows a cached poster, a sender's preview, and a clip with no preview in the same gallery. */
    @Test
    fun downloadControlsOverMixedPreviewsAmoled() {
        openMixedVideos(ShotsLook.Amoled)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_video_gallery_amoled.png")
        assertCompactHeader()
    }

    /** Ensures the action and all tile controls fit with two-times text in right-to-left layout. */
    @Test
    fun downloadControlsOverMixedPreviewsLargeRtl() {
        openMixedVideos(ShotsLook.LargeRtl)
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_video_gallery_light_large_rtl.png")
        assertCompactHeader()
    }

    /** Keeps the longer translated title and the action separate in the same header. */
    @Test
    @Config(qualifiers = "tr-rTR-w360dp-h780dp-mdpi")
    fun downloadControlFitsLongTitle() {
        assertEquals("Tümünü indir", appString(R.string.shared_video_download_all))
        openMixedVideos(ShotsLook.Amoled)
        assertCompactHeader()
    }

    /** One tap drives an unloaded second page while skipping non-eligible items and leaving the viewer closed. */
    @Test
    fun downloadAllReachesAnUnloadedVideoAndSkipsExistingTransfers() {
        val videos = List(12) { entry(it, "Clip ${it + 1}.mp4") }
        val history = GroupAttachmentFixture(videos, size = 6)
        fixture.historyEntries = videos
        usePagedHistory(history)
        fixture.retainNatively(1, videoFixture("mp4-tagged.mp4"))
        fixture.setNativePhase(2, AttachmentTransferStateFfi.DOWNLOADING)
        fixture.setNativePhase(3, AttachmentTransferStateFfi.CANCELLED)
        fixture.setNativePhase(4, AttachmentTransferStateFfi.FAILED)
        fixture.setNativePhase(5, AttachmentTransferStateFfi.POLICY_BLOCKED, PolicyBlockReasonFfi.UNTRUSTED_HOST)
        (6..10).forEach { fixture.setNativePhase(it, AttachmentTransferStateFfi.REMOVED) }
        openGallery(ShotsLook.Amoled, videosOnly = true)
        val batch = batchButton()
        batch.assertIsDisplayed()
        offscreenTile().assertDoesNotExist()
        assertEquals(0, fixture.explicitDemands.get())
        assertEquals(0, fixture.automaticDemands.get())
        composeRule.onNodeWithTag("shared.history.more").assertIsDisplayed()

        batch.performClick()
        awaitDemand(0)
        batch.assertIsNotEnabled()
        assertEquals("The second transfer waits for the first one", 1, fixture.explicitDemands.get())
        composeRule.runOnIdle { fixture.calls.single().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitDemand(11)
        offscreenTile().assertDoesNotExist()
        composeRule.onNodeWithTag("shared.history.more").assertIsDisplayed()
        composeRule.runOnIdle { fixture.calls.last().succeed(videoFixture("mp4-tagged.mp4")) }
        composeRule.waitUntil(WAIT_MS) {
            batch.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
        }

        val expectedBodies = listOf(0, 11).map { reference(it).ciphertextSha256 }
        assertEquals(expectedBodies, fixture.calls.map { it.reference.ciphertextSha256 })
        assertEquals(2, fixture.explicitDemands.get())
        assertEquals(0, fixture.retryDemands.get())
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(0, fixture.nativeAssetReads.get())
        composeRule.onNodeWithTag("shared.media.grid").assertIsDisplayed()
    }

    /** The bulk button respects metering while the individual tile remains actionable. */
    @Test
    fun downloadAllWaitsForAnUnmeteredConnection() {
        fixture.historyEntries = listOf(entry(0, "Clip.mp4"))
        openGallery(ShotsLook.Amoled, videosOnly = true)
        setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = false)
        batchButton().performClick()
        composeRule.runOnIdle {
            assertEquals(0, fixture.explicitDemands.get())
            val unavailable = AppText.Resource(R.string.shared_video_download_unmetered)
            assertEquals(unavailable, fixture.state.transientNotice?.title)
        }
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0)).performClick()
        awaitDemand(0)
    }

    /** One tap reaches a video in native page two even when page one has no video. */
    @Test
    fun downloadAllAppearsBeforeAnyVideoLoadsIntoTheGrid() {
        val rows = listOf(historyEntry(50), entry(11, "Older.mp4"))
        fixture.historyEntries = rows
        usePagedHistory(GroupAttachmentFixture(rows, size = 1))
        openGallery(ShotsLook.Amoled, waitForVideoTile = false)
        composeRule.onNodeWithTag("shared.filter.Videos").performClick()
        composeRule.onNodeWithTag("shared.history.more").assertIsDisplayed()
        offscreenTile().assertDoesNotExist()
        assertEquals(0, fixture.explicitDemands.get())
        batchButton().performClick()
        awaitDemand(11)
        assertEquals(1, fixture.explicitDemands.get())
        offscreenTile().assertDoesNotExist()
    }

    /** A video in retry backoff frees the batch slot and later exposes Play without leaving the gallery. */
    @Test
    fun downloadAllAdvancesPastRetryBackoff() {
        val parked = assertBatchAdvancesPast(AttachmentTransferStateFfi.RETRY_SCHEDULED)
        composeRule.runOnIdle { parked.succeed(videoFixture("mp4-tagged.mp4")) }
        composeRule.waitUntil(WAIT_MS) {
            composeRule
                .onAllNodesWithContentDescription(appString(R.string.reply_media_video))
                .fetchSemanticsNodes()
                .size == 2
        }
        assertEquals(2, fixture.explicitDemands.get())
    }

    /** A paused native download frees the next batch slot and later exposes its terminal Retry control. */
    @Test
    fun downloadAllAdvancesPastPausedTransfer() {
        val parked = assertBatchAdvancesPast(AttachmentTransferStateFfi.PAUSED)
        composeRule.runOnIdle { parked.fail(IOException("fixture transfer failed after pause")) }
        composeRule.waitUntil(WAIT_MS) {
            composeRule
                .onAllNodesWithContentDescription(appString(R.string.media_tap_to_retry))
                .fetchSemanticsNodes()
                .size == 1
        }
        assertEquals(2, fixture.explicitDemands.get())
    }

    /** When none of the known videos can start, a tap gives feedback without downloading anything. */
    @Test
    fun downloadAllReportsNoEligibleVideos() {
        fixture.historyEntries = listOf(entry(0, "Removed.mp4"))
        fixture.setNativePhase(0, AttachmentTransferStateFfi.REMOVED)
        openGallery(ShotsLook.Amoled, videosOnly = true, waitForVideoTile = false)
        batchButton().performClick()
        composeRule.waitUntil(WAIT_MS) {
            fixture.state.transientNotice?.title == AppText.Resource(R.string.shared_video_download_none)
        }
        batchButton().assertIsEnabled()
        assertEquals(0, fixture.explicitDemands.get())
    }

    /** Selecting Images lets the current clip finish while leaving the second clip cold. */
    @Test
    fun downloadAllStopsAfterSelectingImages() =
        assertBatchStopsAfterStartedTransfer(
            stop = {
                composeRule.onNodeWithTag("shared.filter.Images").performClick()
                batchButton().assertDoesNotExist()
            },
            resume = { composeRule.onNodeWithTag("shared.filter.Videos").performClick() },
        )

    /** Backgrounding during the first transfer leaves the next clip cold after resume. */
    @Test
    fun downloadAllStopsWhenBackgroundedDuringFirstTransfer() =
        assertBatchStopsAfterStartedTransfer(
            stop = { composeRule.runOnIdle { galleryLifecycle.lifecycle.currentState = Lifecycle.State.CREATED } },
            resume = { composeRule.runOnIdle { galleryLifecycle.lifecycle.currentState = Lifecycle.State.RESUMED } },
        )

    /** A metered handover during the first transfer blocks later bulk work without undoing that transfer. */
    @Test
    fun downloadAllStopsWhenMeteredDuringFirstTransfer() =
        assertBatchStopsAfterStartedTransfer(
            stop = { setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = false) },
            resume = {
                awaitAppCondition {
                    fixture.state.transientNotice?.title == AppText.Resource(R.string.shared_video_download_unmetered)
                }
                setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = true)
            },
        )

    /** Returning to Wi-Fi before the active clip settles still requires a new Download all tap. */
    @Test
    fun downloadAllRemembersMeteredRoundTripDuringTransfer() {
        assertBatchStopsAfterStartedTransfer(stop = ::meteredRoundTrip, resume = {})
    }

    /** The filter can appear when a photo arrives without a reader touching the filter chips. */
    @Test
    fun downloadAllStopsWhenAPhotoMakesAllTheVisibleFilter() {
        fixture.historyEntries = twoVideoHistory()
        openGallery(ShotsLook.Amoled, videosOnly = true)
        composeRule.onNodeWithTag("shared.filter.Images").assertDoesNotExist()
        batchButton().performClick()
        awaitDemand(0)
        composeRule.runOnIdle {
            fixture.historyEntries = twoVideoHistory() + historyEntry(2, category = AttachmentCategoryFfi.IMAGE)
            arrivingCategories.value = setOf(AttachmentCategoryFfi.IMAGE)
        }
        composeRule.onNodeWithTag("shared.filter.Images").assertIsDisplayed()
        batchButton().assertDoesNotExist()

        composeRule.runOnIdle { fixture.calls.single().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(0)
        composeRule.onNodeWithTag("shared.filter.Videos").performClick()
        batchButton().assertIsEnabled()
        assertEquals(1, fixture.explicitDemands.get())
        assertEquals(0, fixture.automaticDemands.get())
    }

    /** A storage-blocked clip keeps the reason and an explicit retry after the batch advances. */
    @Test
    fun downloadAllPreservesStorageRetryAfterAdvance() {
        fixture.historyEntries = twoVideoHistory()
        openGallery(ShotsLook.Amoled, videosOnly = true)
        batchButton().performClick()
        awaitDemand(0)
        composeRule.runOnIdle { fixture.calls.single().pause(AttachmentTransferStateFfi.STORAGE_BLOCKED) }
        awaitDemand(1)
        composeRule.runOnIdle { fixture.calls.last().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(1)
        retryAndCompleteFirstClip(appString(R.string.media_storage_blocked))
    }

    /** A queued bulk clip never starts after the reader presses Back. */
    @Test
    fun downloadAllDropsQueuedWorkAfterBack() =
        assertQueuedBatchDoesNotStart {
            composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        }

    /** System Back revokes the queued clip before the outer route has a chance to change. */
    @Test
    fun downloadAllDropsQueuedWorkOnSystemBackBeforeDisposal() {
        val closed = AtomicInteger()
        assertQueuedBatchDoesNotStart(
            open = { openGallery(ShotsLook.Amoled, videosOnly = true, close = { closed.incrementAndGet() }) },
        ) {
            composeRule.runOnIdle { checkNotNull(galleryBackDispatcher).onBackPressed() }
            assertEquals(1, closed.get())
            composeRule.onNodeWithTag("shared.media.grid").assertIsDisplayed()
        }
    }

    /** A queued bulk clip never starts after the gallery moves to the background. */
    @Test
    fun downloadAllDropsQueuedWorkAfterOnStop() =
        assertQueuedBatchDoesNotStart {
            composeRule.runOnIdle { galleryLifecycle.lifecycle.currentState = Lifecycle.State.CREATED }
        }

    /** A queued bulk clip rechecks the route before making its first native request. */
    @Test
    fun downloadAllDropsQueuedWorkAfterMeteredHandover() =
        assertQueuedBatchDoesNotStart {
            setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = false)
        }

    /** Returning to Wi-Fi before a queued permit opens cannot restore the old batch's authorization. */
    @Test
    fun downloadAllDropsQueuedWorkAfterMeteredRoundTrip() {
        assertQueuedBatchDoesNotStart(invalidate = ::meteredRoundTrip)
    }

    /** The tab event itself stops admission even while the destination is still rendering Videos. */
    @Test
    fun downloadAllStopsOnDocumentsTapBeforeCategoryChanges() {
        val clicked = AtomicInteger()
        assertQueuedBatchDoesNotStart(
            open = {
                openGallery(
                    ShotsLook.Amoled,
                    videosOnly = true,
                    otherCategories = setOf(AttachmentCategoryFfi.FILE),
                    selectCategory = { clicked.incrementAndGet() },
                )
            },
        ) {
            composeRule.onNodeWithTag("shared.category.Documents").performClick()
            assertEquals(1, clicked.get())
            composeRule.onNodeWithTag("shared.media.grid").assertIsDisplayed()
        }
    }

    /** A clip in flight can finish after a tab change, while the next clip remains cold. */
    @Test
    fun downloadAllStopsSubmittingWhenDocumentsOpens() {
        fixture.historyEntries = listOf(entry(0, "First.mp4"), entry(1, "Second.mp4"))
        openGallery(ShotsLook.Amoled, videosOnly = true, otherCategories = setOf(AttachmentCategoryFfi.FILE))
        batchButton().performClick()
        awaitDemand(0)
        composeRule.onNodeWithTag("shared.category.Documents").performClick()
        batchButton().assertDoesNotExist()
        composeRule.runOnIdle { fixture.calls.single().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(0)
        composeRule.onNodeWithTag("shared.category.Media").performClick()
        batchButton().assertIsEnabled()
        assertEquals(1, fixture.explicitDemands.get())
        assertEquals(0, fixture.automaticDemands.get())
        assertTrue(downloads().isNotEmpty())
    }

    /** A confirmed same-account clip can show a terminal native phase and Retry once. */
    @Test
    fun downloadAllFailureCanRetryAConfirmedOwnVideo() {
        openGallery(ShotsLook.Amoled, videosOnly = true) { controller ->
            val linkedClip = entry(0, "Linked clip.mp4").copy(sender = checkNotNull(controller.boundAccountIdHex))
            fixture.historyEntries = listOf(linkedClip, entry(1, "Second.mp4"))
        }
        batchButton().performClick()
        awaitDemand(0)
        composeRule.runOnIdle { fixture.calls.single().fail(IOException("fixture transfer failed")) }
        awaitDemand(1)
        composeRule.runOnIdle { fixture.calls.last().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(0)
        retryAndCompleteFirstClip(appString(R.string.media_tap_to_retry))
    }

    /** An absent route is blocked, but unmetered Ethernet admits a bulk clip without needing Wi-Fi or mobile. */
    @Test
    fun downloadAllAcceptsUnmeteredEthernetAfterNoNetwork() {
        fixture.historyEntries = listOf(entry(0, "Clip.mp4"))
        openGallery(ShotsLook.Amoled, videosOnly = true)
        fixture.state.network.noteActiveNetworkSnapshot(isOnline = false)
        batchButton().performClick()
        composeRule.runOnIdle {
            assertEquals(0, fixture.explicitDemands.get())
            assertEquals(
                AppText.Resource(R.string.shared_video_download_unmetered),
                fixture.state.transientNotice?.title,
            )
        }
        setDefaultNetwork(NetworkCapabilities.TRANSPORT_ETHERNET, unmetered = true)
        assertEquals(emptySet<MediaAutoDownloadNetwork>(), fixture.state.activeNetworkTypes())
        batchButton().performClick()
        awaitDemand(0)
    }

    /** Opens the same three clips in All and Videos and compares the body before and after the action appears. */
    private fun openMixedVideos(look: ShotsLook) {
        val poster = artwork(Color.rgb(174, 138, 104), Color.rgb(67, 94, 65))
        val senderPreview = artwork(Color.rgb(132, 170, 192), Color.rgb(52, 69, 97))
        val thumbhash = Thumbhash.encodeFromBitmap(senderPreview)
        senderPreview.recycle()
        fixture.historyEntries =
            listOf(entry(0, "Overlook.mp4"), entry(1, "Falls.mp4", thumbhash), entry(2, "Trail.mp4"))
        fixture.retainNatively(0, videoFixture("mp4-tagged.mp4"))
        openGallery(look) { controller ->
            val first = request(0)
            val token = AttachmentBodyFence.capture(first.accountRef)
            assertTrue(controller.cacheThumbnail(first.messageIdHex, 0, poster, bodyToken = token))
        }
        batchButton().assertDoesNotExist()
        val allLayout = galleryLayout()
        composeRule.onNodeWithTag("shared.filter.Videos").performClick()
        composeRule.waitUntil(WAIT_MS) { downloads().size == 2 }
        assertEquals("The bulk action must use the existing header height", allLayout, galleryLayout())
        assertEquals(0, fixture.explicitDemands.get())
        assertEquals(0, fixture.automaticDemands.get())
        assertEquals(0, fixture.nativeAssetReads.get())
    }

    /** Compares the filter, month label and first row without relying on glyph pixels. */
    private fun galleryLayout(): Triple<Float, Float, Float> {
        val filter = composeRule.onNodeWithTag("shared.filter.Videos")
        val month = composeRule.onNode(isHeading() and hasAnyAncestor(hasTestTag("shared.media.grid")))
        val firstTile = composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0))
        return Triple(
            filter.fetchSemanticsNode().boundsInRoot.top,
            month.fetchSemanticsNode().boundsInRoot.top,
            firstTile.fetchSemanticsNode().boundsInRoot.top,
        )
    }

    /** Verifies full title layout and separate, accessible targets above the existing filter row. */
    private fun assertCompactHeader() {
        val button =
            batchButton()
                .assertIsDisplayed()
                .assertIsEnabled()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        val title = composeRule.onNodeWithText(appString(R.string.shared_content_photos_videos)).assertIsDisplayed()
        val back = composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).assertIsDisplayed()
        val buttonBounds = button.fetchSemanticsNode().boundsInRoot
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        val backBounds = back.fetchSemanticsNode().boundsInRoot
        assertTrue("The bulk control must have room beside the title", !buttonBounds.overlaps(titleBounds))
        assertTrue("The bulk control must fit beside navigation", !buttonBounds.overlaps(backBounds))
        assertTrue("The title must fit beside navigation", !titleBounds.overlaps(backBounds))
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val lastLine = layout.lineCount - 1
        assertEquals(
            "The last line includes the end of the title",
            layout.layoutInput.text.length,
            layout.getLineEnd(lastLine),
        )
        assertTrue("The title fits vertically", !layout.didOverflowHeight)
        // Semantics can rebuild the paragraph at slot width even when the visible text node is narrower.
        repeat(layout.lineCount) { line ->
            val lineWidth = layout.getLineRight(line) - layout.getLineLeft(line)
            assertTrue("Title line $line is not ellipsized", !layout.isLineEllipsized(line))
            assertTrue(
                "Title line $line width $lineWidth fits ${titleBounds.width}",
                lineWidth <= titleBounds.width + 0.5f,
            )
        }
    }

    /** Mounts the conversation library and waits for its video controls. */
    private fun openGallery(
        look: ShotsLook,
        videosOnly: Boolean = false,
        waitForVideoTile: Boolean = true,
        otherCategories: Set<AttachmentCategoryFfi> = emptySet(),
        selectCategory: (SharedContentCategory) -> Unit = { category.value = it },
        close: () -> Unit = { mounted.value = false },
        prepareController: (ConversationController) -> Unit = {},
    ) {
        fixture.allowsQuietEvents = true
        fixture.verifyVideo()
        fixture.enableAutomaticImages()
        setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = true)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, false)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.WiFi, true)
        fixture.state.refreshNativeAttachmentPermissions()
        val controller = fixture.groupController()
        composeRule.runOnIdle {
            galleryLifecycle.lifecycle.currentState = Lifecycle.State.RESUMED
            prepareController(controller)
        }
        val history =
            buildSet {
                add(AttachmentCategoryFfi.VIDEO)
                if (!videosOnly) add(AttachmentCategoryFfi.IMAGE)
                addAll(otherCategories)
            }
        composeRule.setThemedContent(look) {
            if (mounted.value) {
                CompositionLocalProvider(
                    LocalSystemAnimationsEnabled provides false,
                    LocalLifecycleOwner provides galleryLifecycle,
                ) {
                    galleryBackDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                    BackHandler(onBack = close)
                    SharedContentDestination(
                        tiles = emptySharedMediaTiles(),
                        history = history + arrivingCategories.value,
                        controller = controller,
                        appState = fixture.state,
                        selectedCategory = category.value,
                        onSelectCategory = selectCategory,
                        onBack = close,
                        onJumpToMessage = {},
                    )
                }
            }
        }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithTag("shared.media.grid").fetchSemanticsNodes().size == 1
        }
        if (waitForVideoTile) composeRule.waitUntil(WAIT_MS) { downloads().isNotEmpty() }
    }

    /** Supplies real Android capability facts without overriding the bulk policy being tested. */
    private fun setDefaultNetwork(
        transport: Int,
        unmetered: Boolean,
    ) {
        val capabilities = ShadowNetworkCapabilities.newInstance()
        val shadow = shadowOf(capabilities)
        shadow.addTransportType(transport)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING)
        if (unmetered) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        fixture.state.network.noteActiveNetworkSnapshot(
            isOnline = true,
            networkTypes = networkTypesFor(capabilities),
            defaultCapabilities = defaultNetworkCapabilitiesFor(capabilities),
        )
    }

    private fun meteredRoundTrip() {
        setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = false)
        setDefaultNetwork(NetworkCapabilities.TRANSPORT_WIFI, unmetered = true)
    }

    /** Proves the first native call stays pending while a second becomes eligible for admission. */
    private fun assertBatchAdvancesPast(state: AttachmentTransferStateFfi): MediaDownloadIntegrationFixture.Call {
        fixture.historyEntries = twoVideoHistory()
        openGallery(ShotsLook.Amoled, videosOnly = true)
        batchButton().performClick()
        awaitDemand(0)
        val first = fixture.calls.single()
        composeRule.runOnIdle { first.pause(state) }
        awaitDemand(1)
        composeRule.runOnIdle { fixture.calls.last().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(1)
        composeRule.waitUntil(WAIT_MS) {
            batchButton().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
        }
        assertTrue(first.paused)
        assertTrue(!first.result.isCompleted)
        assertEquals(2, fixture.explicitDemands.get())
        assertEquals(0, fixture.retryDemands.get())
        return first
    }

    /** Invalidates the batch during native work and waits for that work to settle after returning. */
    private fun assertBatchStopsAfterStartedTransfer(
        stop: () -> Unit,
        resume: () -> Unit,
    ) {
        fixture.historyEntries = twoVideoHistory()
        openGallery(ShotsLook.Amoled)
        composeRule.onNodeWithTag("shared.filter.Videos").performClick()
        batchButton().performClick()
        awaitDemand(0)
        stop()
        composeRule.runOnIdle { fixture.calls.single().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(0)
        resume()
        composeRule.waitUntil(WAIT_MS) {
            batchButton().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Disabled) == null
        }
        assertEquals(1, fixture.explicitDemands.get())
        assertEquals(0, fixture.automaticDemands.get())
    }

    private fun twoVideoHistory() = listOf(entry(0, "First.mp4"), entry(1, "Second.mp4"))

    /** Holds every normal transfer permit until one queued video loses its admission. */
    private fun assertQueuedBatchDoesNotStart(
        open: () -> Unit = { openGallery(ShotsLook.Amoled, videosOnly = true) },
        invalidate: () -> Unit,
    ) {
        fixture.historyEntries = listOf(entry(0, "Queued.mp4"))
        open()
        val gate = fixture.state.downloads.attachmentDownloadGate
        val held = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val holders =
            List(AttachmentDownloadGate.DEFAULT_PARALLELISM) {
                CoroutineScope(Dispatchers.Default).launch {
                    gate.withPermit {
                        held.incrementAndGet()
                        release.await()
                    }
                }
            }
        try {
            composeRule.waitUntil(WAIT_MS) { held.get() == holders.size }
            batchButton().performClick()
            composeRule.waitUntil(WAIT_MS) { gate.isQueuedForTest(request(0).cacheKey()) }
            invalidate()
            release.complete(Unit)
            awaitAcquisitionEnd(0)
            assertEquals(0, fixture.explicitDemands.get())
            assertEquals(0, fixture.automaticDemands.get())
        } finally {
            release.complete(Unit)
        }
    }

    /** Keeps the replacement body pending until the tile joins it for in-place playback. */
    private fun retryAndCompleteFirstClip(label: String) {
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithContentDescription(label).fetchSemanticsNodes().size == 1
        }
        composeRule.runOnIdle { fixture.markConversationVisible() }
        assertEquals(2, fixture.explicitDemands.get())
        assertEquals(0, fixture.retryDemands.get())
        composeRule.onNodeWithContentDescription(label).performClick()
        awaitAppCondition { fixture.explicitDemands.get() >= 3 && fixture.calls.size >= 3 }
        assertEquals(3, fixture.explicitDemands.get())
        assertEquals(1, fixture.retryDemands.get())
        val expectedBodies = listOf(0, 1, 0).map { reference(it).ciphertextSha256 }
        assertEquals(expectedBodies, fixture.calls.map { it.reference.ciphertextSha256 })
        composeRule.runOnIdle { fixture.calls.last().succeed(videoFixture("mp4-tagged.mp4")) }
        awaitAcquisitionEnd(0)
        composeRule.onNodeWithTag("shared.media.grid").assertIsDisplayed()
    }

    /** Waits for the app-owned acquisition, not just the gallery's cancelled coroutine. */
    private fun awaitAcquisitionEnd(index: Int) {
        val key = request(index).cacheKey()
        awaitAppCondition { !fixture.state.hasActiveAttachmentAcquisition(key) }
    }

    /** Exposes history pages to the production scanner without asking the grid to load them. */
    private fun usePagedHistory(history: GroupAttachmentFixture) {
        val native = fixture.state.marmot()
        val paged =
            object : MarmotInterface by native {
                /** Returns only the page identified by the requested cursor. */
                override suspend fun attachmentHistoryPage(
                    account: String,
                    groupIdHex: String,
                    limit: UInt,
                    cursor: AttachmentHistoryCursor?,
                ) = history.page(cursor)

                /** Keeps the paged fixture stable through the scan. */
                override suspend fun attachmentHistoryVersion(
                    account: String,
                    groupIdHex: String,
                ) = history.version()
            }
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(fixture.state, AppMarmotRuntime("paged-videos-test", paged))
    }

    /** Pumps Android Main while waiting for the fixture to admit the specified body. */
    private fun awaitDemand(index: Int) {
        val expectedBody = reference(index).ciphertextSha256
        awaitAppCondition {
            fixture.calls
                .lastOrNull()
                ?.reference
                ?.ciphertextSha256 == expectedBody
        }
    }

    /** Pumps the app's Android Main work, which runs outside the Compose test clock. */
    private fun awaitAppCondition(condition: () -> Boolean) {
        composeRule.waitUntil(WAIT_MS) { composeRule.runOnIdle(condition) }
    }

    /** Finds the late page's tile without scrolling or loading another page. */
    private fun offscreenTile() = composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(11).messageIdHex, 0))

    /** Locates the compact toolbar action by its accessible name. */
    private fun batchButton() = composeRule.onNodeWithContentDescription(appString(R.string.shared_video_download_all))

    /** Returns the visible per-clip download controls. */
    private fun downloads() =
        composeRule
            .onAllNodesWithContentDescription(appString(R.string.media_tap_to_download))
            .fetchSemanticsNodes()

    /** Builds a real indexed video reference with optional sender art. */
    private fun entry(
        index: Int,
        name: String,
        thumbhash: String? = null,
    ): AttachmentEntryFfi {
        val slot = request(index)
        val video = reference(index).copy(fileName = name, mediaType = "video/mp4", thumbhash = thumbhash)
        return historyEntry(index, category = AttachmentCategoryFfi.VIDEO).copy(
            messageIdHex = slot.messageIdHex,
            sourceMessageIdHex = checkNotNull(slot.sourceMessageIdHex),
            sender = "02".repeat(32),
            attachment = MediaAttachmentOutcomeFfi.Accepted(0u, video),
        )
    }

    /** Generates repeatable artwork for matching native visual captures. */
    private fun artwork(
        top: Int,
        bottom: Int,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint().apply { shader = LinearGradient(0f, 0f, 50f, 96f, top, bottom, Shader.TileMode.CLAMP) }
        canvas.drawRect(0f, 0f, 96f, 96f, paint)
        return bitmap
    }

    private companion object {
        const val WAIT_MS = 10_000L
    }
}
