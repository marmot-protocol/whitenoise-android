package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Picture
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.core.rowSizedAvatar
import dev.ipf.whitenoise.android.notifications.notificationConversationIcon
import dev.ipf.whitenoise.android.share.QrShareCardRenderer
import dev.ipf.whitenoise.android.share.QrShareCardSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

/**
 * On-device HWUI verification for [DisplayBitmaps] `Bitmap.Config.HARDWARE` promotion, direct hardware decode,
 * Compose GPU rendering, and safe software-boundary conversion (thumbnail/avatar encoders, QR share card,
 * and notification icons). Leaves user app data untouched.
 */
@RunWith(AndroidJUnit4::class)
class DisplayBitmapsDeviceTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Real Android hardware enables HARDWARE display bitmaps and reports accurate allocation bytes. */
    @Test
    fun hardwareBitmapsDecodePromoteRenderAndRoundTripOnDevice() {
        assertTrue("real Android device must enable HARDWARE display bitmaps", DisplayBitmaps.hardwareEnabled())
        val png = encodedPng(64, 48, Color.rgb(32, 120, 210))
        val decoded = requireNotNull(DisplayBitmaps.decodeDisplayByteArray(png, 0, png.size))
        assertEquals(Bitmap.Config.HARDWARE, decoded.config)
        assertFalse(decoded.isMutable)
        val expectedMinBytes = 64 * 48 * 4
        val bytes = DisplayBitmaps.byteCount(decoded)
        assertTrue(
            "expected byteCount in $expectedMinBytes..${expectedMinBytes * 2}, was $bytes",
            bytes in expectedMinBytes..(expectedMinBytes * 2),
        )

        val software =
            Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(32, 120, 210))
            }
        val promoted = DisplayBitmaps.toHardwareForDisplay(software)
        assertEquals(Bitmap.Config.HARDWARE, promoted.config)
        assertTrue(software.isRecycled)
        assertTrue(DisplayBitmaps.pixelsSameAs(decoded, promoted))

        val picture =
            Picture().apply {
                val canvas = beginRecording(64, 48)
                canvas.drawBitmap(decoded, 0f, 0f, null)
                endRecording()
            }
        composeRule.setContent {
            Column {
                Image(
                    bitmap = decoded.asImageBitmap(),
                    contentDescription = "hardware-display-bitmap",
                    modifier = Modifier.size(64.dp),
                )
                Canvas(modifier = Modifier.size(64.dp)) {
                    drawIntoCanvas { it.nativeCanvas.drawPicture(picture) }
                }
            }
        }
        composeRule.waitForIdle()

        verifySoftwareBoundariesOnDevice(decoded)
        verifyOversizedRowAvatarOnDevice()
        decoded.recycle()
        promoted.recycle()
    }

    /** Oversized HARDWARE avatars downscale cleanly to a HARDWARE row copy without recycling the source. */
    private fun verifyOversizedRowAvatarOnDevice() {
        val oversized =
            DisplayBitmaps.toHardwareForDisplay(
                Bitmap.createBitmap(320, 280, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.rgb(16, 160, 96))
                },
            )
        assertEquals(Bitmap.Config.HARDWARE, oversized.config)
        val row = rowSizedAvatar(oversized, edgePx = 128)
        assertEquals(Bitmap.Config.HARDWARE, row.config)
        assertEquals(128, row.width)
        assertEquals(128, row.height)
        assertFalse(oversized.isRecycled)
        row.recycle()
        oversized.recycle()
    }

    /** Encoders, QR share cards, and notification icons accept a shared HARDWARE bitmap without crashing. */
    private fun verifySoftwareBoundariesOnDevice(hardware: Bitmap) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "display-bitmaps-device-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val disk =
                DiskByteCache(
                    File(dir, "thumbs"),
                    maxBytes = PersistentDisplayThumbnails.MAX_BYTES,
                    keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 9 }, "AES") },
                )
            val store = PersistentDisplayThumbnails(disk)
            val source = DisplayThumbnailSource("acct|grp|msg|0", 1uL, "device-hw-tag")
            val token = store.captureGeneration(source)
            store.write(source, MediaThumbnail(hardware, 128), token)
            val restored = requireNotNull(store.read(source, 128, token))
            assertEquals(Bitmap.Config.HARDWARE, restored.bitmap.config)
            restored.bitmap.recycle()

            val encodedAvatar =
                requireNotNull(DisplayAvatarCodec.encode(DisplayAvatarPixels(hardware, animated = false)))
            val decodedAvatar = requireNotNull(DisplayAvatarCodec.decode(encodedAvatar))
            decodedAvatar.bitmap.recycle()

            val card =
                QrShareCardRenderer.render(
                    QrShareCardSpec(
                        headline = "Connect",
                        qrPayload = "nostr:npub1devicecheck",
                        displayName = "Device Check",
                        avatar = hardware,
                    ),
                )
            assertEquals(Bitmap.Config.ARGB_8888, card.config)
            card.recycle()

            val icon = notificationConversationIcon("Device Check", "seed", hardware)
            assertNotNull(icon.toIcon(context))
            assertFalse("shared hardware bitmap must not be recycled by boundaries", hardware.isRecycled)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun encodedPng(
        width: Int,
        height: Int,
        color: Int,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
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
