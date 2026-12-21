package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.rowSizedAvatar
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.notifications.PinnedConversationShortcuts
import dev.ipf.whitenoise.android.propertyInitializerCall
import dev.ipf.whitenoise.android.share.QrShareCardRenderer
import dev.ipf.whitenoise.android.share.QrShareCardSpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

/**
 * Enforces the `Bitmap.Config.HARDWARE` display-only policy:
 * - Display-only cache and Compose decode paths promote immutable bitmaps through [DisplayBitmaps].
 * - CPU-read, encoding, worker IPC, and notification/software-Canvas decode paths stay software `ARGB_8888`.
 * - Shared bitmap caches account for bytes through [DisplayBitmaps.byteCount] so hardware bitmaps are not undercounted.
 * - Platform and encoder boundaries that may receive a cached bitmap safely convert through [DisplayBitmaps].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DisplayBitmapsCoverageTest {
    /** Resets the hardware-bitmap policy override after every test. */
    @After
    fun resetOverride() {
        DisplayBitmaps.hardwareEnabledOverride = null
    }

    /** Robolectric defaults to software rendering so Roborazzi and software Canvas tests never crash. */
    @Test
    fun robolectricDefaultsToSoftwareDisplayBitmaps() {
        assertFalse(DisplayBitmaps.hardwareEnabled())
        val source = solidSoftwareBitmap(8, 8, Color.RED)
        val result = DisplayBitmaps.toHardwareForDisplay(source)
        assertEquals(Bitmap.Config.ARGB_8888, result.config)
        assertFalse(result.isRecycled)
    }

    /** Enabling hardware bitmaps promotes software copies to immutable HARDWARE and recycles the replaced copy. */
    @Test
    fun toHardwareForDisplayPromotesAndRecyclesSoftwareSource() {
        DisplayBitmaps.hardwareEnabledOverride = true
        val source = solidSoftwareBitmap(16, 16, Color.BLUE)
        val promoted = DisplayBitmaps.toHardwareForDisplay(source)
        assertEquals(Bitmap.Config.HARDWARE, promoted.config)
        assertFalse(promoted.isMutable)
        assertFalse(promoted.isRecycled)
        assertTrue(source.isRecycled)
        assertEquals(promoted, DisplayBitmaps.toHardwareForDisplay(promoted))
    }

    /** In-process display thumbnail decoding requests HARDWARE when enabled and stays ARGB_8888 when disabled. */
    @Test
    fun decodePersistentDisplayThumbnailHonorsHardwarePolicy() {
        val png = encodedPngBytes(12, 12, Color.GREEN)
        DisplayBitmaps.hardwareEnabledOverride = false
        val software = requireNotNull(decodePersistentDisplayThumbnail(png, 0, png.size))
        assertEquals(Bitmap.Config.ARGB_8888, software.config)
        assertFalse(software.isMutable)

        DisplayBitmaps.hardwareEnabledOverride = true
        val hardware = requireNotNull(decodePersistentDisplayThumbnail(png, 0, png.size))
        assertEquals(Bitmap.Config.HARDWARE, hardware.config)
        assertFalse(hardware.isMutable)
    }

    /** Software conversion helpers keep the shared HARDWARE source intact and recycle temporary copies. */
    @Test
    fun softwareConversionBoundariesPreserveHardwareSource() {
        DisplayBitmaps.hardwareEnabledOverride = true
        val hardware = DisplayBitmaps.toHardwareForDisplay(solidSoftwareBitmap(10, 10, Color.MAGENTA))
        assertEquals(Bitmap.Config.HARDWARE, hardware.config)

        val ensured = requireNotNull(DisplayBitmaps.ensureSoftware(hardware))
        assertEquals(Bitmap.Config.ARGB_8888, ensured.config)
        assertFalse(hardware.isRecycled)
        assertEquals(Color.MAGENTA, ensured.getPixel(0, 0))

        var tempCopy: Bitmap? = null
        val sampledPixel =
            DisplayBitmaps.withSoftwareCopy(hardware) { software ->
                tempCopy = software
                assertEquals(Bitmap.Config.ARGB_8888, software.config)
                software.getPixel(0, 0)
            }
        assertEquals(Color.MAGENTA, sampledPixel)
        assertTrue(requireNotNull(tempCopy).isRecycled)
        assertFalse(hardware.isRecycled)
        assertTrue(DisplayBitmaps.pixelsSameAs(hardware, ensured))
    }

    /** Recycled, null, and differing inputs fail closed without throwing across helpers. */
    @Test
    fun recycledNullAndDifferingBitmapsFailClosed() {
        val recycled = solidSoftwareBitmap(8, 8, Color.RED).apply { recycle() }
        assertNull(DisplayBitmaps.ensureSoftware(recycled))
        assertNull(DisplayBitmaps.withSoftwareCopy(recycled) { it.width })

        val red = solidSoftwareBitmap(8, 8, Color.RED)
        val blue = solidSoftwareBitmap(8, 8, Color.BLUE)
        val taller = solidSoftwareBitmap(8, 12, Color.RED)
        assertFalse(DisplayBitmaps.pixelsSameAs(red, null))
        assertFalse(DisplayBitmaps.pixelsSameAs(null, red))
        assertFalse(DisplayBitmaps.pixelsSameAs(red, recycled))
        assertFalse(DisplayBitmaps.pixelsSameAs(red, blue))
        assertFalse(DisplayBitmaps.pixelsSameAs(red, taller))
        assertTrue(DisplayBitmaps.pixelsSameAs(null, null))
    }

    /** Oversized HARDWARE avatars scale safely for both pinned shortcuts (software) and chat rows (HARDWARE). */
    @Test
    fun oversizedHardwareBitmapScalesForShortcutsAndChatRows() {
        DisplayBitmaps.hardwareEnabledOverride = true
        val oversized = DisplayBitmaps.toHardwareForDisplay(solidSoftwareBitmap(320, 280, Color.GREEN))
        assertEquals(Bitmap.Config.HARDWARE, oversized.config)

        val shortcuts = PinnedConversationShortcuts(ApplicationProvider.getApplicationContext())
        val bounded = requireNotNull(shortcuts.boundedPinnedAvatar(oversized))
        assertEquals(Bitmap.Config.ARGB_8888, bounded.config)
        assertTrue(maxOf(bounded.width, bounded.height) <= 192)
        assertFalse(oversized.isRecycled)

        val row = rowSizedAvatar(oversized, edgePx = 128)
        assertEquals(Bitmap.Config.HARDWARE, row.config)
        assertEquals(128, row.width)
        assertEquals(128, row.height)
        assertFalse(oversized.isRecycled)
    }

    /** Byte accounting reports positive accurate pixel bytes for both software and HARDWARE bitmaps. */
    @Test
    fun byteCountAccountsAccuratelyForSoftwareAndHardwareBitmaps() {
        val software = solidSoftwareBitmap(32, 16, Color.CYAN)
        assertEquals(32 * 16 * 4, DisplayBitmaps.byteCount(software))

        DisplayBitmaps.hardwareEnabledOverride = true
        val hardware = DisplayBitmaps.toHardwareForDisplay(solidSoftwareBitmap(32, 16, Color.CYAN))
        assertEquals(Bitmap.Config.HARDWARE, hardware.config)
        assertEquals(32 * 16 * 4, DisplayBitmaps.byteCount(hardware))
    }

    /** Hardware bitmaps round-trip safely through thumbnail persistence, avatar encoding, and QR share rendering. */
    @Test
    fun hardwareBitmapsRoundTripAcrossEncodersAndShareCard() {
        DisplayBitmaps.hardwareEnabledOverride = true
        val hardwareThumb = DisplayBitmaps.toHardwareForDisplay(solidSoftwareBitmap(32, 32, Color.YELLOW))
        val dir = Files.createTempDirectory("display-bitmaps-test").toFile()
        try {
            val disk =
                DiskByteCache(
                    File(dir, "thumbs"),
                    maxBytes = PersistentDisplayThumbnails.MAX_BYTES,
                    keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") },
                )
            val store = PersistentDisplayThumbnails(disk)
            val source = DisplayThumbnailSource("acct|grp|msg|0", 1uL, "tag-hw")
            val token = store.captureGeneration(source)
            store.write(source, MediaThumbnail(hardwareThumb, 128), token)
            val restored = requireNotNull(store.read(source, 128, token))
            assertEquals(Bitmap.Config.HARDWARE, restored.bitmap.config)
            assertFalse(hardwareThumb.isRecycled)

            val encodedAvatar =
                requireNotNull(DisplayAvatarCodec.encode(DisplayAvatarPixels(hardwareThumb, animated = false)))
            assertNotNull(DisplayAvatarCodec.decode(encodedAvatar))
            assertFalse(hardwareThumb.isRecycled)

            val card =
                QrShareCardRenderer.render(
                    QrShareCardSpec(
                        headline = "Connect",
                        qrPayload = "nostr:npub1example",
                        displayName = "Alice",
                        avatar = hardwareThumb,
                    ),
                )
            assertEquals(Bitmap.Config.ARGB_8888, card.config)
            card.recycle()
            assertFalse(hardwareThumb.isRecycled)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Every display-only cache decode path routes through [DisplayBitmaps] hardware promotion or decode. */
    @Test
    fun displayOnlyPathsPromoteThroughDisplayBitmaps() {
        val displayPaths =
            listOf(
                "media/PersistentDisplayThumbnails.kt" to "::decodePersistentDisplayThumbnail",
                "media/PersistentDisplayThumbnails.kt" to "DisplayBitmaps.hardwareEnabled()",
                "media/PublicJpegPreviews.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "media/Thumbhash.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "core/AvatarImageLoader.kt" to "decodeProfileDisplayBitmap(",
                "core/ProfileImageCache.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "core/ChatRowAvatarPixels.kt" to "DisplayBitmaps.toHardwareForDisplay",
                "core/GroupAvatarImageLoader.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "state/StickerConversationActions.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "state/FirstFrameDisplayAvatars.kt" to "DisplayBitmaps.toHardwareForDisplay",
                "state/ChatRowAvatarResidency.kt" to "DisplayBitmaps.toHardwareForDisplay",
                "state/ConversationControllerMediaCacheKeys.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/conversation/media/ChatSvgPreview.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/conversation/media/ReceivedVideoPoster.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/conversation/media/PdfDocumentPages.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/conversation/media/ViewerImageDetail.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/conversation/media/ViewerGifPreviewBudget.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/profile/AvatarViewer.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/settings/StoredAttachmentThumbnails.kt" to "DisplayBitmaps::toHardwareForDisplay",
                "ui/CustomEmojiStore.kt" to "DisplayBitmaps::toHardwareForDisplay",
            )
        displayPaths.forEach { (path, expected) ->
            assertTrue("$path must use $expected", mainSource(path).contains(expected))
        }
    }

    /** Disk avatar restore promotes to HARDWARE on the IO reader, never on the UI thread in publishDisplayAvatar. */
    @Test
    fun publishDisplayAvatarNeverPromotesOnUiThread() {
        val source = mainSource("state/FirstFrameDisplayAvatars.kt")
        val publishBody = source.functionBody("publishDisplayAvatar")
        assertFalse(
            "publishDisplayAvatar runs on Main and must not call toHardwareForDisplay",
            publishBody.contains("toHardwareForDisplay"),
        )
        assertFalse(
            "publishDisplayAvatar runs on Main and must not call promoteForDisplay",
            publishBody.contains("promoteForDisplay"),
        )
        assertTrue(
            "publishDisplayAvatar must keep the generation check at publication",
            publishBody.contains("publishIfCurrent(generation)"),
        )
        val startupBody = source.functionBody("restoreStartupDisplayAvatars")
        assertTrue(
            "restoreStartupDisplayAvatars must promote off-main on IO",
            startupBody.contains("Dispatchers.IO") && startupBody.contains("toHardwareForDisplay"),
        )
        val singleBody = source.functionBody("restoreDisplayAvatar")
        assertTrue(
            "restoreDisplayAvatar must promote off-main on IO",
            singleBody.contains("Dispatchers.IO") && singleBody.contains("toHardwareForDisplay"),
        )
    }

    /** CPU-read, encoding, worker IPC, and notification paths never request HARDWARE bitmaps. */
    @Test
    fun cpuReadAndNotificationDecodePathsStaySoftware() {
        val forbidden =
            listOf(
                "Bitmap.Config.HARDWARE",
                "ALLOCATOR_HARDWARE",
                "toHardwareForDisplay",
                "decodePersistentDisplayThumbnail",
            )
        val softwareOnlyPaths =
            listOf(
                "media/MediaPipeline.kt",
                "media/OutgoingJpegPassthrough.kt",
                "media/PrivateContactPicturePreparation.kt",
                "media/editor/PhotoEditorDecoder.kt",
                "media/editor/PhotoEditorRenderer.kt",
                "media/sandbox/PlatformMediaDecoder.kt",
                "media/sandbox/MediaDecodeReply.kt",
                "media/sandbox/WorkerAnimation.kt",
                "media/sandbox/WorkerBitmapOutput.kt",
                "media/sandbox/PdfPageDecoder.kt",
                "media/sandbox/ViewerSvgDecoder.kt",
                "ui/conversation/ConversationMediaSenderAttachments.kt",
                "notifications/InterruptibleEmojiDecode.kt",
                "notifications/NotificationIdentityRendering.kt",
                "notifications/NotificationGroupSenderImages.kt",
                "notifications/NotificationEmojiArtwork.kt",
                "notifications/NotificationReactionPresentation.kt",
                "notifications/NotificationReactionChips.kt",
                "share/QrShareCard.kt",
            )
        softwareOnlyPaths.forEach { path ->
            val content = mainSource(path)
            forbidden.forEach { token ->
                assertFalse("$path must stay software (found $token)", content.contains(token))
            }
        }
    }

    /** Shared bitmap caches account for entry sizes through [DisplayBitmaps.byteCount]. */
    @Test
    fun cachesAccountBytesThroughDisplayBitmaps() {
        val publicJpegSource = mainSource("media/PublicJpegPreviews.kt")
        val pdfSource = mainSource("ui/conversation/media/PdfDocumentPages.kt")
        val appStateThumbCache = mainSource("state/AppState.kt").propertyInitializerCall("mediaThumbnailCache")
        assertTrue(
            "AppState.mediaThumbnailCache must size entries via mediaThumbnailByteCount",
            appStateThumbCache.contains("mediaThumbnailByteCount"),
        )
        val cacheByteAccounting =
            listOf(
                "AppStateMediaCacheLimits.mediaThumbnailByteCount" to mainSource("state/AppStateMediaCacheLimits.kt"),
                "PublicJpegPreviewLoader.pixels" to
                    publicJpegSource.kotlinBlockFrom(
                        openDelimiter = publicJpegSource.indexOf("LruCache<String, Bitmap>"),
                        description = "PublicJpegPreviewLoader.pixels LruCache",
                        searchForOpening = true,
                    ),
                "PartitionedProfileImageCache" to
                    mainSource("core/ProfileImageCache.kt").functionBody("byteBudgetedCache"),
                "ChatRowAvatarPixels" to mainSource("core/ChatRowAvatarPixels.kt"),
                "GroupAvatarImageLoader.cache" to
                    mainSource("core/GroupAvatarImageLoader.kt").propertyInitializerCall("cache"),
                "AccountStickerRegistry" to mainSource("state/StickerConversationActions.kt"),
                "PdfDocumentPages" to
                    pdfSource.kotlinBlockFrom(
                        openDelimiter = pdfSource.indexOf("LruCache<Int, Bitmap>"),
                        description = "PdfDocumentPages LruCache",
                        searchForOpening = true,
                    ),
            )
        cacheByteAccounting.forEach { (name, block) ->
            assertTrue(
                "$name must size entries with DisplayBitmaps.byteCount",
                block.contains("DisplayBitmaps.byteCount"),
            )
        }
    }

    /** Software-Canvas, encoder, shortcut, and notification boundaries guard cached HARDWARE bitmaps. */
    @Test
    fun softwareBoundariesGuardHardwareBitmaps() {
        val guardedBoundaries =
            listOf(
                "PersistentDisplayThumbnails.encode" to
                    mainSource("media/PersistentDisplayThumbnails.kt") to
                    "DisplayBitmaps.withSoftwareCopy",
                "DisplayAvatarCodec.encode" to
                    mainSource("media/DisplayAvatarCodec.kt") to
                    "DisplayBitmaps.withSoftwareCopy",
                "QrShareCardRenderer.drawAvatar" to
                    mainSource("share/QrShareCard.kt").functionBody("drawAvatar") to
                    "DisplayBitmaps.withSoftwareCopy",
                "PinnedConversationShortcuts.boundedPinnedAvatar" to
                    mainSource("notifications/PinnedConversationShortcuts.kt").functionBody("boundedPinnedAvatar") to
                    "ensureSoftware",
                "NotificationIdentityRendering" to
                    mainSource("notifications/NotificationIdentityRendering.kt") to
                    "ensureSoftware",
                "NotificationIdentityImage" to
                    mainSource("notifications/NotificationIdentityImage.kt") to
                    "ensureSoftware",
                "NotificationSenderReconciliation" to
                    mainSource("notifications/NotificationSenderReconciliation.kt") to
                    "ensureSoftware",
                "LocalNotificationPresenterLateIdentity" to
                    mainSource("notifications/LocalNotificationPresenterLateIdentity.kt") to
                    "DisplayBitmaps.pixelsSameAs",
            )
        guardedBoundaries.forEach { (namedBlock, guard) ->
            val (name, block) = namedBlock
            assertTrue("$name must guard hardware bitmaps with $guard", block.contains(guard))
        }
    }

    private fun solidSoftwareBitmap(
        width: Int,
        height: Int,
        color: Int,
    ): Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun encodedPngBytes(
        width: Int,
        height: Int,
        color: Int,
    ): ByteArray {
        val bitmap = solidSoftwareBitmap(width, height, color)
        return try {
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
