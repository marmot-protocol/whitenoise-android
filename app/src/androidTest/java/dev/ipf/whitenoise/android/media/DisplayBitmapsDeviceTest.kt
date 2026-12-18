package dev.ipf.whitenoise.android.media

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
        assertEquals(64 * 48 * 4, DisplayBitmaps.byteCount(decoded))

        val software =
            Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.rgb(32, 120, 210))
            }
        val promoted = DisplayBitmaps.toHardwareForDisplay(software)
        assertEquals(Bitmap.Config.HARDWARE, promoted.config)
        assertTrue(software.isRecycled)
        assertTrue(DisplayBitmaps.pixelsSameAs(decoded, promoted))

        composeRule.setContent {
            Image(
                bitmap = decoded.asImageBitmap(),
                contentDescription = "hardware-display-bitmap",
                modifier = Modifier.size(64.dp),
            )
        }
        composeRule.waitForIdle()

        verifySoftwareBoundariesOnDevice(decoded)
        decoded.recycle()
        promoted.recycle()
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
