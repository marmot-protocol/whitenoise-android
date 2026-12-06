package dev.ipf.whitenoise.android.media

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.ConversationAttachmentReader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Outgoing photos read from a real MediaStore row never leak the provider's display name. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class OutgoingMediaNamesDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val inserted = mutableListOf<Uri>()
    private lateinit var reader: ConversationAttachmentReader

    /** Builds the production reader over the app process's real content resolver. */
    @Before
    fun setUp() {
        val persistence =
            object : DraftPersistence {
                override fun read(): Map<String, String> = emptyMap()

                override fun write(
                    key: String,
                    value: String?,
                ) = Unit
            }
        lateinit var state: WhiteNoiseAppState
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            state =
                WhiteNoiseAppState(
                    context,
                    DraftStore(persistence),
                    { null },
                    emptyList(),
                    null,
                )
        }
        reader = ConversationAttachmentReader(state, context)
    }

    /** Removes every MediaStore row this test inserted. */
    @After
    fun tearDown() {
        inserted.forEach { context.contentResolver.delete(it, null, null) }
        inserted.clear()
    }

    /** A gallery pick goes out as capture_<digits>.<ext>, with no trace of the revealing display name. */
    @Test
    fun galleryPhotoIsSentUnderANeutralCaptureName() {
        listOf(
            Triple(REVEALING_JPEG, "image/jpeg", Bitmap.CompressFormat.JPEG),
            Triple(REVEALING_PNG, "image/png", Bitmap.CompressFormat.PNG),
        ).forEach { (displayName, mime, format) ->
            val uri = insertImage(displayName, mime, imageBytes(format))

            val attachment = reader.readImageAttachment(uri, REMAINING_BYTES, null).attachment

            val name = checkNotNull(attachment) { "the $displayName pick must be readable" }.fileName
            assertTrue(name, Regex("capture_\\d+\\.(jpg|png)").matches(name))
            assertFalse(name, name.contains("Alice", ignoreCase = true))
            assertFalse(name, name.contains("birthday", ignoreCase = true))
            assertFalse(name, name.contains("2026"))
        }
    }

    /** A Files/document pick keeps the provider's own display name. */
    @Test
    fun documentPickKeepsTheProviderDisplayName() {
        val uri = insertImage(REVEALING_JPEG, "image/jpeg", imageBytes(Bitmap.CompressFormat.JPEG))

        val attachment =
            reader.readImageAttachment(uri, REMAINING_BYTES, null, keepProviderName = true).attachment

        assertEquals(REVEALING_JPEG, checkNotNull(attachment).fileName)
    }

    /** A still HEIC reported as an opaque binary is routed to the image sanitizer, not sent raw. */
    @Test
    fun opaqueDocumentHoldingStillHeicRoutesToTheImageSanitizer() {
        val heic =
            byteArrayOf(0, 0, 0, 24) + "ftypheic".encodeToByteArray() + ByteArray(4) +
                "mif1heic".encodeToByteArray() + ByteArray(64)
        val uri = insertImage("Alice birthday 2026.heic", "image/heic", heic)

        val route = DocumentImageSniff.route("application/octet-stream", context.contentResolver, uri)

        assertEquals(DocumentImageSniff.Route.IMAGE, route)
    }

    private fun imageBytes(format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(BITMAP_EDGE, BITMAP_EDGE, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(format, JPEG_QUALITY, out)) { "bitmap compression failed" }
        bitmap.recycle()
        return out.toByteArray()
    }

    /** Inserts an app-owned image row with [displayName] and [bytes] and tracks it for cleanup. */
    private fun insertImage(
        displayName: String,
        mime: String,
        bytes: ByteArray,
    ): Uri {
        val values =
            ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
            }
        val uri =
            checkNotNull(context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) {
                "MediaStore refused the image insert"
            }
        inserted += uri
        checkNotNull(context.contentResolver.openOutputStream(uri)) { "no output stream for $uri" }
            .use { it.write(bytes) }
        return uri
    }

    private companion object {
        const val REVEALING_JPEG = "Alice birthday 2026.jpg"
        const val REVEALING_PNG = "Alice birthday 2026 cake.png"
        const val REMAINING_BYTES = 8L * 1024 * 1024
        const val BITMAP_EDGE = 64
        const val JPEG_QUALITY = 90
    }
}
