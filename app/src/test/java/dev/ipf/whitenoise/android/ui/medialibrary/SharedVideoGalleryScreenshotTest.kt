package dev.ipf.whitenoise.android.ui.medialibrary

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.captureToImage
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
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentOpenTestTag
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.enableAutomaticImages
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import dev.ipf.whitenoise.android.ui.screenshot.setThemedContent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File

/** Runs the production shared Videos destination with local metadata and controllable native transfers. */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SharedVideoGalleryScreenshotTest : ShotsComposeV2Test() {
    private val fixture = MediaDownloadIntegrationFixture()
    private val mounted = mutableStateOf(true)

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
        openMixedVideos(ShotsLook.Amoled, "amoled")
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_video_gallery_amoled.png")
        assertCompactHeader()
    }

    /** Ensures the action and all tile controls fit with two-times text in right-to-left layout. */
    @Test
    fun downloadControlsOverMixedPreviewsLargeRtl() {
        openMixedVideos(ShotsLook.LargeRtl, "large-rtl")
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_video_gallery_light_large_rtl.png")
        assertCompactHeader()
    }

    /** Keeps the longer translated title and the action separate in the same header. */
    @Test
    @Config(qualifiers = "tr-rTR-w360dp-h780dp-mdpi")
    fun downloadControlFitsLongTitle() {
        assertEquals("Tümünü indir", appString(R.string.shared_video_download_all))
        openMixedVideos(ShotsLook.Amoled, "turkish")
        val output = File("build/outputs/issue-6580/shared-video-gallery-proposed-turkish.png")
        output.parentFile.mkdirs()
        val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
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
        fixture.state.network.activeNetworkTypesSnapshot =
            setOf(MediaAutoDownloadNetwork.Mobile, MediaAutoDownloadNetwork.Metered)
        batchButton().performClick()
        composeRule.runOnIdle {
            assertEquals(0, fixture.explicitDemands.get())
            val unavailable = AppText.Resource(R.string.shared_video_download_unmetered)
            assertEquals(unavailable, fixture.state.transientNotice?.title)
        }
        composeRule.onNodeWithTag(videoAttachmentOpenTestTag(request(0).messageIdHex, 0)).performClick()
        awaitDemand(0)
    }

    /** Opens the same three clips in All and Videos and compares the body before and after the action appears. */
    private fun openMixedVideos(
        look: ShotsLook,
        suffix: String,
    ) {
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
        println("gallery-layout $suffix first-row-y=${allLayout.third} filter-y=${allLayout.first}")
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
        prepareController: (ConversationController) -> Unit = {},
    ) {
        fixture.allowsQuietEvents = true
        fixture.verifyVideo()
        fixture.enableAutomaticImages()
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Image, MediaAutoDownloadNetwork.WiFi, false)
        fixture.state.setMediaAutoDownload(MediaAutoDownloadType.Video, MediaAutoDownloadNetwork.WiFi, true)
        fixture.state.refreshNativeAttachmentPermissions()
        val controller = fixture.groupController()
        composeRule.runOnIdle { prepareController(controller) }
        val history =
            buildSet {
                add(AttachmentCategoryFfi.VIDEO)
                if (!videosOnly) add(AttachmentCategoryFfi.IMAGE)
            }
        composeRule.setThemedContent(look) {
            if (mounted.value) {
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                    SharedContentDestination(
                        tiles = emptySharedMediaTiles(),
                        history = history,
                        controller = controller,
                        appState = fixture.state,
                        selectedCategory = SharedContentCategory.Media,
                        onSelectCategory = {},
                        onBack = {},
                        onJumpToMessage = {},
                    )
                }
            }
        }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.onAllNodesWithTag("shared.media.grid").fetchSemanticsNodes().size == 1
        }
        composeRule.waitUntil(WAIT_MS) { downloads().isNotEmpty() }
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
        composeRule.waitUntil(WAIT_MS) {
            // The app-owned acquisition runs on Android Main, outside the Compose test clock.
            composeRule.runOnIdle {
                fixture.calls
                    .lastOrNull()
                    ?.reference
                    ?.ciphertextSha256 == expectedBody
            }
        }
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
