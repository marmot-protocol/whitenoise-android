package dev.ipf.whitenoise.android.ui.conversation.messages

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheMediaPlaintext
import dev.ipf.whitenoise.android.state.cacheMediaThumbnail
import dev.ipf.whitenoise.android.state.cacheThumbnail
import dev.ipf.whitenoise.android.state.displayThumbnailWarmKey
import dev.ipf.whitenoise.android.state.localAssetFixture
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises controller-backed observation, including updates after the kept card's first frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class KeptMediaLiveStateTest {
    @get:Rule val composeRule = createComposeRule()

    /** Trim preserves visible kept pixels through unrelated publications; disposal and explicit removal still win. */
    @Test
    fun trimCannotBlankTheKeptCardOrRetainItAfterDisposal() {
        val surface = surface("image/png")
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val cacheKey = mediaCacheKey(SWIPE_TEST_ACCOUNT_REF, SWIPE_TEST_GROUP_ID, SWIPE_TEST_MESSAGE_ID, 0)
        surface.controller.cacheThumbnail(SWIPE_TEST_MESSAGE_ID, 0, bitmap)
        val mounted = androidx.compose.runtime.mutableStateOf(true)
        var presentation: KeptMessagePresentation? = null
        composeRule.setThemed {
            if (mounted.value) {
                KeptMediaTestHost(
                    surface.item,
                    conversation = surface.controller,
                    onPresentation = { presentation = it },
                )
            }
        }
        composeRule.runOnIdle {
            surface.appState.trimPresentationMemory(dev.ipf.whitenoise.android.media.PresentationMemoryTrim.EMPTY)
            surface.appState.cacheMediaThumbnail("unrelated", Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertSame(
                bitmap,
                presentation!!
                    .attachments
                    .single()
                    .thumbnail
                    ?.asAndroidBitmap(),
            )
            surface.appState.removeMediaMemoryCacheEntry(cacheKey)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertNull(presentation!!.attachments.single().thumbnail)
            surface.controller.cacheThumbnail(SWIPE_TEST_MESSAGE_ID, 0, bitmap)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { mounted.value = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            surface.appState.trimPresentationMemory(dev.ipf.whitenoise.android.media.PresentationMemoryTrim.EMPTY)
            assertNull(surface.appState.cachedMediaThumbnail(cacheKey))
            assertFalse(bitmap.isRecycled)
        }
    }

    /** Decoding can publish after plaintext hydration; no unrelated cache mutation is necessary. */
    @Test
    fun lateThumbnailPublicationUpdatesTheVisibleCard() {
        val surface = surface("image/png")
        var presentation: KeptMessagePresentation? = null
        composeRule.setThemed {
            KeptMediaTestHost(
                surface.item,
                conversation = surface.controller,
                onPresentation = { presentation = it },
            )
        }
        composeRule.runOnIdle { assertNull(presentation!!.attachments.single().thumbnail) }
        val plaintextRevision = surface.appState.mediaCacheRevision.value
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        composeRule.runOnIdle { surface.controller.cacheThumbnail(SWIPE_TEST_MESSAGE_ID, 0, bitmap) }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertSame(
                bitmap,
                presentation!!
                    .attachments
                    .single()
                    .thumbnail
                    ?.asAndroidBitmap(),
            )
            assertEquals(plaintextRevision, surface.appState.mediaCacheRevision.value)
        }
        val replacement = Bitmap.createBitmap(5, 5, Bitmap.Config.ARGB_8888)
        composeRule.runOnIdle { surface.controller.cacheThumbnail(SWIPE_TEST_MESSAGE_ID, 0, replacement) }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertSame(
                replacement,
                presentation!!
                    .attachments
                    .single()
                    .thumbnail
                    ?.asAndroidBitmap(),
            )
            surface.appState.mediaMemoryCacheKeysSnapshot().forEach(surface.appState::removeMediaMemoryCacheEntry)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertNull(presentation!!.attachments.single().thumbnail) }
    }

    /** Native source-based audio work has no host plaintext waiter to announce downloading or failure. */
    @Test
    fun nativeOnlyAudioTransferUpdatesTheVisibleCard() {
        val surface = surface("audio/ogg")
        val native = KeptMediaNativeFixture(surface.appState, AttachmentTransferStateFfi.DOWNLOADING)
        var presentation: KeptMessagePresentation? = null
        composeRule.setThemed {
            KeptMediaTestHost(
                surface.item,
                conversation = surface.controller,
                onPresentation = { presentation = it },
            )
        }
        awaitPresentation { presentation?.attachments?.singleOrNull()?.statusLabel == "Downloading" }
        native.publish(AttachmentTransferStateFfi.FAILED)
        awaitPresentation {
            presentation?.attachments?.singleOrNull()?.statusLabel == "Download failed. Open the original to retry"
        }
        composeRule.onNodeWithText("Audio · Download failed. Open the original to retry").assertIsDisplayed()
        native.publish(AttachmentTransferStateFfi.REMOVED)
        awaitPresentation {
            presentation?.attachments?.singleOrNull()?.statusLabel ==
                "Removed from this device. Open the original to download again"
        }
        assertNoAcquisition(native)
    }

    @Test
    fun ownVideoShowsExistingNativeFailure() {
        val surface = surface("video/mp4", mine = true)
        val native = KeptMediaNativeFixture(surface.appState, AttachmentTransferStateFfi.FAILED)
        var presentation: KeptMessagePresentation? = null
        composeRule.setThemed {
            KeptMediaTestHost(
                surface.item,
                conversation = surface.controller,
                onPresentation = { presentation = it },
            )
        }
        awaitPresentation {
            presentation?.attachments?.singleOrNull()?.statusLabel == "Download failed. Open the original to retry"
        }
        composeRule.onNodeWithText("Video · Download failed. Open the original to retry").assertIsDisplayed()
        assertNoAcquisition(native)
    }

    @Test
    fun cacheEvictionRestartsReadOnlyNativeObservation() {
        val surface = surface("video/mp4")
        val native = KeptMediaNativeFixture(surface.appState, AttachmentTransferStateFfi.FAILED)
        val cacheKey = mediaCacheKey(SWIPE_TEST_ACCOUNT_REF, SWIPE_TEST_GROUP_ID, SWIPE_TEST_MESSAGE_ID, 0)
        surface.appState.cacheMediaPlaintext(cacheKey, byteArrayOf(1, 2, 3))
        var presentation: KeptMessagePresentation? = null
        composeRule.setThemed {
            KeptMediaTestHost(
                surface.item,
                conversation = surface.controller,
                onPresentation = { presentation = it },
            )
        }
        composeRule.runOnIdle {
            val status = presentation!!.attachments.single().statusLabel
            assertEquals("Available on this device", status)
        }
        composeRule.runOnIdle { surface.appState.removeMediaMemoryCacheEntry(cacheKey) }
        awaitPresentation {
            // Native observation probes Android's main-thread cache again after the disk miss.
            presentation?.attachments?.singleOrNull()?.statusLabel == "Download failed. Open the original to retry"
        }
        assertNoAcquisition(native)
    }

    /** Unrelated cache updates must not restart a kept card's passive native feed or flicker its status. */
    @Test
    fun unrelatedCacheRevisionDoesNotRestartReadOnlyNativeObservation() {
        val surface = surface("video/mp4")
        val native = KeptMediaNativeFixture(surface.appState, AttachmentTransferStateFfi.FAILED)
        val unrelatedKey = mediaCacheKey(SWIPE_TEST_ACCOUNT_REF, SWIPE_TEST_GROUP_ID, "ff".repeat(32), 0)
        var presentation: KeptMessagePresentation? = null
        val observedAfterSettled = mutableListOf<String>()
        var settled = false
        composeRule.setThemed {
            KeptMediaTestHost(
                surface.item,
                conversation = surface.controller,
                onPresentation = { updated ->
                    presentation = updated
                    if (settled) {
                        val label = updated?.attachments?.singleOrNull()?.statusLabel
                        if (label != null) observedAfterSettled.add(label)
                    }
                },
            )
        }
        awaitPresentation {
            presentation?.attachments?.singleOrNull()?.statusLabel == "Download failed. Open the original to retry"
        }
        val opensBefore = native.calls.count { it == "subscribeAttachmentTransfers" }
        assertEquals(1, opensBefore)
        settled = true
        composeRule.runOnIdle { surface.appState.cacheMediaPlaintext(unrelatedKey, byteArrayOf(7, 8, 9)) }
        composeRule.runOnIdle { surface.appState.removeMediaMemoryCacheEntry(unrelatedKey) }
        composeRule.waitForIdle()
        assertEquals(1, native.calls.count { it == "subscribeAttachmentTransfers" })
        assertTrue(observedAfterSettled.all { it == "Download failed. Open the original to retry" })
        assertNoAcquisition(native)
    }

    /** Stopping native observation when cached must discard prior samples so eviction starts clean. */
    @Test
    fun evictionAfterCollectingNativeProgressStartsWithoutStaleStatus() {
        val surface = surface("video/mp4")
        val native = KeptMediaNativeFixture(surface.appState, AttachmentTransferStateFfi.FAILED)
        val cacheKey = mediaCacheKey(SWIPE_TEST_ACCOUNT_REF, SWIPE_TEST_GROUP_ID, SWIPE_TEST_MESSAGE_ID, 0)
        var presentation: KeptMessagePresentation? = null
        val labelsAfterEviction = mutableListOf<String>()
        var recordingEviction = false
        composeRule.setThemed {
            KeptMediaTestHost(
                surface.item,
                conversation = surface.controller,
                onPresentation = { updated ->
                    presentation = updated
                    if (recordingEviction) {
                        val label = updated?.attachments?.singleOrNull()?.statusLabel
                        if (label != null && label != "Available on this device") labelsAfterEviction.add(label)
                    }
                },
            )
        }
        awaitPresentation {
            presentation?.attachments?.singleOrNull()?.statusLabel == "Download failed. Open the original to retry"
        }
        composeRule.runOnIdle { surface.appState.cacheMediaPlaintext(cacheKey, byteArrayOf(1, 2, 3)) }
        awaitPresentation { presentation?.attachments?.singleOrNull()?.statusLabel == "Available on this device" }

        native.holdNextSubscription = true
        recordingEviction = true
        composeRule.runOnIdle { surface.appState.removeMediaMemoryCacheEntry(cacheKey) }
        awaitPresentation { labelsAfterEviction.isNotEmpty() && !native.holdNextSubscription }
        composeRule.waitForIdle()
        assertEquals("Attachment unavailable", labelsAfterEviction.first())
        assertFalse(labelsAfterEviction.contains("Download failed. Open the original to retry"))

        native.publish(AttachmentTransferStateFfi.DOWNLOADING)
        awaitPresentation { presentation?.attachments?.singleOrNull()?.statusLabel == "Downloading" }
        assertNoAcquisition(native)
    }

    @Test
    fun firstOwnFileProbeCommitsBeforeNativeFailureCanAppear() {
        val surface = surface("video/mp4", mine = true)
        val firstProbe = CountDownLatch(1)
        val laterProbe = CountDownLatch(1)
        val probes = AtomicInteger()
        val native =
            KeptMediaNativeFixture(surface.appState, AttachmentTransferStateFfi.FAILED) {
                val gate = if (probes.incrementAndGet() == 1) firstProbe else laterProbe
                check(gate.await(10, TimeUnit.SECONDS))
                localAssetFixture("retained-fixture", 3u)
            }
        var presentation: KeptMessagePresentation? = null
        try {
            composeRule.setThemed {
                KeptMediaTestHost(
                    surface.item,
                    conversation = surface.controller,
                    onPresentation = { presentation = it },
                )
            }
            awaitPresentation { "subscribeAttachmentTransfers" in native.calls && probes.get() > 0 }
            composeRule.runOnIdle {
                assertEquals("Checking availability", presentation!!.attachments.single().statusLabel)
            }
            firstProbe.countDown()
            awaitPresentation {
                presentation?.attachments?.singleOrNull()?.statusLabel != "Checking availability"
            }
            composeRule.runOnIdle {
                assertEquals("Available on this device", presentation!!.attachments.single().statusLabel)
            }
            assertEquals(1, probes.get())
        } finally {
            firstProbe.countDown()
            laterProbe.countDown()
        }
    }

    /** Native callbacks post through Android's paused main looper as well as the Compose test scheduler. */
    private fun awaitPresentation(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            org.robolectric.Shadows
                .shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(16))
            condition()
        }
    }

    /** Loads the accepted reference into the actual controller, not just the presentation input. */
    private fun surface(
        mediaType: String,
        mine: Boolean = false,
    ): SwipeTestSurface {
        val surface = swipeTestSurface(ApplicationProvider.getApplicationContext(), false, mine, true)
        val record = surface.item.projected!!
        // The shared fixture is named as a PDF; give each media type a matching name so the document extension
        // hint cannot route the reference to a file card.
        val fileName = "kept." + mediaType.substringAfter('/')
        val accepted = MessageAttachments.acceptedReferences(record.media).single()
        val reference = accepted.copy(mediaType = mediaType, fileName = fileName)
        runBlocking {
            surface.controller.testRefreshCurrentTimeline(SWIPE_TEST_ACCOUNT_REF) {
                TimelinePageFfi(
                    listOf(record.copy(media = MessageAttachments.acceptedOutcomes(listOf(reference)))),
                    false,
                    false,
                )
            }
        }
        // Timeline seeding also queues unrelated profile warming. Quiesce that fixture actor before
        // installing the strict attachment proxy, leaving media and controller observation live.
        val profiles =
            WhiteNoiseAppState::class.java
                .getDeclaredField("profileScope")
                .apply { isAccessible = true }
                .get(surface.appState) as CoroutineScope
        val profileJob = profiles.coroutineContext.job
        profileJob.cancel()
        // The first page also warms persisted posters, which reads native transfer state. Let that settle too, so
        // the proxy records only what the kept card asks for.
        val warmKey = displayThumbnailWarmKey(SWIPE_TEST_MESSAGE_ID, 0)
        awaitPresentation {
            profileJob.isCompleted &&
                surface.controller.hasPreparedInitialPresentation &&
                !surface.controller.displayThumbnailWarms.contains(warmKey)
        }
        return surface.copy(item = surface.controller.timeline.single())
    }

    /** Keeping a card must never request, retry, cancel, download or read attachment bytes. */
    private fun assertNoAcquisition(native: KeptMediaNativeFixture) {
        val allowed = setOf("displayName", "recordHostTiming", "attachmentLocalAssets", "subscribeAttachmentTransfers")
        assertFalse(native.calls.toString(), native.calls.any { it !in allowed })
    }

    /** A file without a caption is recognizable instead of leaving an empty card. */
    @Test
    fun mediaOnlyFileShowsItsName() {
        render(keptMediaTestMessage("application/pdf", SWIPE_TEST_FILE_NAME))
        composeRule.onNodeWithText(SWIPE_TEST_FILE_NAME).assertIsDisplayed()
        composeRule.onNodeWithText("File · Open the original to view").assertIsDisplayed()
    }

    @Test
    fun captionedImageShowsTypeNameAndCaption() {
        render(keptMediaTestMessage("image/png", "Sketch.png", "The revised sketch"))
        composeRule.onNodeWithText("Sketch.png").assertIsDisplayed()
        composeRule.onNodeWithText("Image · Open the original to view").assertIsDisplayed()
        composeRule.onNodeWithText("The revised sketch").assertIsDisplayed()
    }

    @Test
    fun audioOnlyMessageIsRecognizable() {
        render(keptMediaTestMessage("audio/ogg", "Voice note.ogg"))
        composeRule.onNodeWithText("Voice note.ogg").assertIsDisplayed()
        composeRule.onNodeWithText("Audio · Open the original to view").assertIsDisplayed()
    }

    @Test
    fun unnamedVideoHasAUsefulTitle() {
        render(keptMediaTestMessage("video/mp4", ""))
        composeRule.onNodeWithText("Video", substring = false).assertIsDisplayed()
    }

    /** Native tombstones remove the kept content immediately, even if the row still exists. */
    @Test
    fun deletionPrunesTheKeptMedia() {
        var item by mutableStateOf(keptMediaTestMessage("image/png", "Sketch.png"))
        composeRule.setContent { WhiteNoiseTheme { KeptMediaTestHost(item) } }
        composeRule.onNodeWithText("Sketch.png").assertIsDisplayed()
        composeRule.runOnIdle { item = item.copy(projected = item.projected!!.copy(deleted = true)) }
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).assertDoesNotExist()
        composeRule.runOnIdle { item = item.copy(projected = item.projected!!.copy(deleted = false)) }
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).assertDoesNotExist()
    }

    /** Expiry or removal from the authoritative timeline clears the reference, not just the preview. */
    @Test
    fun missingRowPrunesTheKeptMedia() {
        var item by mutableStateOf<TimelineMessage?>(keptMediaTestMessage("audio/ogg", "Voice.ogg"))
        composeRule.setContent { WhiteNoiseTheme { KeptMediaTestHost(item) } }
        composeRule.onNodeWithText("Voice.ogg").assertIsDisplayed()
        composeRule.runOnIdle { item = null }
        composeRule.onNodeWithTag(KEPT_MESSAGE_CARD_TAG).assertDoesNotExist()
    }

    /** The existing jump action continues to identify the exact kept account, conversation and message. */
    @Test
    fun goToOriginalUsesTheKeptTarget() {
        val item = keptMediaTestMessage("application/pdf", SWIPE_TEST_FILE_NAME)
        var opened: KeptMessageKey? = null
        composeRule.setContent { WhiteNoiseTheme { KeptMediaTestHost(item, onOpen = { opened = it }) } }
        composeRule.onNodeWithTag(KEPT_MESSAGE_MENU_TAG).performClick()
        composeRule.onNodeWithText("Go to message").performClick()
        composeRule.waitForIdle()
        assertEquals(KeptMessageKey(SWIPE_TEST_ACCOUNT_REF, SWIPE_TEST_GROUP_ID, SWIPE_TEST_MESSAGE_ID), opened)
    }

    /** Installs one fixture in the real card. */
    private fun render(item: TimelineMessage) {
        composeRule.setContent { WhiteNoiseTheme { KeptMediaTestHost(item) } }
    }
}
