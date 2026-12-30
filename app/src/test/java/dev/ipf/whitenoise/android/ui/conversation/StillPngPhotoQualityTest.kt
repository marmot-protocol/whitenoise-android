package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.containsAscii
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.PendingAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * A still PNG is sent at the chosen photo quality when its pixels start within the first 8 MiB, after any color
 * profile, text or camera data. Past that the original is kept. An animated PNG keeps its frames.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StillPngPhotoQualityTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private val files = mutableListOf<File>()

    /** Installs the scripted provider and the in-process decoder used by each pick. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        Robolectric.setupContentProvider(ScriptedPickProvider::class.java, AUTHORITY)
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }

    /** Removes the picked files and closes the fixture. */
    @After
    fun close() {
        files.forEach { file ->
            ScriptedPickProvider.picks.remove(file.name)
            file.delete()
        }
        fixture.close()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }

    /** Low, Standard and High shrink the picture; Original keeps the PNG. Private text is gone in every case. */
    @Test
    fun stillPngWithALongStartFollowsTheChosenQuality() {
        val uri = pick(withChunksAfterHeader(widePng(), privateText()))
        for (quality in MediaQuality.entries) {
            for (sent in sendBothWays(uri, quality)) {
                val label = "$quality ${sent.mediaType}"
                assertFalse(label, sent.plaintextBytes.containsAscii(PRIVATE_MARKER))
                if (quality.preservesOriginalImageBytes) {
                    assertEquals(label, "image/png", sent.mediaType)
                    assertEquals(label, SOURCE_WIDTH, sent.plaintextBytes.decodedWidth())
                } else {
                    assertEquals(label, "image/jpeg", sent.mediaType)
                    assertTrue(label, sent.plaintextBytes.decodedWidth() < SOURCE_WIDTH)
                }
            }
        }
    }

    /** A turned picture cannot stay a PNG without its camera data, so it is sent as an upright JPEG, not refused. */
    @Test
    fun turnedStillPngWithALongStartIsSentInsteadOfRefused() {
        val uri = pick(withChunksAfterHeader(widePng(), privateText() + pngChunk("eXIf", quarterTurnExif())))
        for (quality in MediaQuality.entries) {
            sendBothWays(uri, quality).forEach { assertEquals("$quality", "image/jpeg", it.mediaType) }
        }
    }

    /** The size limit applies to the smaller JPEG, so a PNG that is over it by itself is still sent. */
    @Test
    fun stillPngOverTheSizeLimitIsSentWhenItsJpegFits() {
        val png = withChunksAfterHeader(widePng(), privateText(length = 2 * SMALL_LIMIT_BYTES))
        assertTrue(png.size > SMALL_LIMIT_BYTES)

        for (sent in sendBothWays(pick(png), MediaQuality.Low, limitBytes = SMALL_LIMIT_BYTES.toLong())) {
            assertEquals("image/jpeg", sent.mediaType)
            assertTrue(sent.plaintextBytes.size <= SMALL_LIMIT_BYTES)
        }
    }

    /** The animation control chunk after a long start still keeps the PNG at every quality. */
    @Test
    fun animatedPngWithALongStartKeepsItsAnimationAtEveryQuality() {
        val animationControl =
            ByteBuffer
                .allocate(8)
                .putInt(1)
                .putInt(0)
                .array()
        val frameControl =
            ByteBuffer
                .allocate(26)
                .putInt(0)
                .putInt(SOURCE_WIDTH)
                .putInt(SOURCE_HEIGHT)
                .putInt(0)
                .putInt(0)
                .putShort(1)
                .putShort(10)
                .array()
        val animation = pngChunk("acTL", animationControl) + pngChunk("fcTL", frameControl)
        val uri = pick(withChunksAfterHeader(widePng(), privateText() + animation))
        for (quality in MediaQuality.entries) {
            for (sent in sendBothWays(uri, quality)) {
                assertEquals("$quality", "image/png", sent.mediaType)
                assertTrue("$quality", sent.plaintextBytes.containsAscii("acTL"))
                assertFalse("$quality", sent.plaintextBytes.containsAscii(PRIVATE_MARKER))
            }
        }
    }

    /** Reads [uri] as a photo and as a picked document within [limitBytes], as the two attachment pickers do. */
    private fun sendBothWays(
        uri: Uri,
        quality: MediaQuality,
        limitBytes: Long = MAX_ATTACHMENT_BYTES,
    ): List<PendingAttachment> =
        runBlocking {
            fixture.state.updateMediaQuality(quality)
            val reader = ConversationAttachmentReader(fixture.state, context)
            val photo =
                withContext(Dispatchers.IO) {
                    reader.readImageAttachment(uri, limitBytes, pick = null).attachment
                }
            assertNotNull("$quality photo was refused", photo)
            val documents = reader.readPickedDocuments(listOf(uri), bytesBudget = limitBytes).attachments
            assertEquals("$quality document was refused", 1, documents.size)
            listOfNotNull(photo) + documents
        }

    /** Serves [bytes] through the scripted provider as a PNG. */
    private fun pick(bytes: ByteArray): Uri {
        val file = File.createTempFile("long-start-", ".png", context.cacheDir).apply { writeBytes(bytes) }
        files += file
        ScriptedPickProvider.picks[file.name] = ScriptedPick(file, "image/png", bytes.size.toLong())
        return Uri.parse("content://$AUTHORITY/${file.name}")
    }

    /** A picture wider than every size limit below Original. */
    private fun widePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(SOURCE_WIDTH, SOURCE_HEIGHT, Bitmap.Config.ARGB_8888)
        val sweep = LinearGradient(0f, 0f, SOURCE_WIDTH.toFloat(), 0f, Color.RED, Color.BLUE, Shader.TileMode.CLAMP)
        Canvas(bitmap).drawPaint(Paint().apply { shader = sweep })
        return ByteArrayOutputStream()
            .also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            .toByteArray()
    }

    /** A text chunk that alone is longer than the 4096 bytes other formats are recognized from. */
    private fun privateText(length: Int = 6_000): ByteArray {
        val text = "Comment\u0000$PRIVATE_MARKER" + "x".repeat(length)
        return pngChunk("tEXt", text.toByteArray(Charsets.ISO_8859_1))
    }

    /** A minimal big-endian camera record whose only entry says the picture is stored a quarter turn off. */
    private fun quarterTurnExif(): ByteArray =
        ByteBuffer
            .allocate(26)
            .put("MM".toByteArray(Charsets.US_ASCII))
            .putShort(42)
            .putInt(8)
            .putShort(1)
            .putShort(0x0112)
            .putShort(3)
            .putInt(1)
            .putShort(6)
            .putShort(0)
            .putInt(0)
            .array()

    /** Puts [chunks] between the header chunk and the rest of [png]. */
    private fun withChunksAfterHeader(
        png: ByteArray,
        chunks: ByteArray,
    ): ByteArray = png.copyOf(PNG_HEADER_END) + chunks + png.copyOfRange(PNG_HEADER_END, png.size)

    /** One PNG chunk with a correct checksum. */
    private fun pngChunk(
        type: String,
        data: ByteArray,
    ): ByteArray {
        val typeAndData = type.toByteArray(Charsets.US_ASCII) + data
        val checksum = CRC32().apply { update(typeAndData) }.value.toInt()
        return ByteBuffer
            .allocate(typeAndData.size + 2 * Int.SIZE_BYTES)
            .putInt(data.size)
            .put(typeAndData)
            .putInt(checksum)
            .array()
    }

    /** The width a receiver would decode. */
    private fun ByteArray.decodedWidth(): Int =
        BitmapFactory
            .Options()
            .apply { inJustDecodeBounds = true }
            .also { BitmapFactory.decodeByteArray(this, 0, size, it) }
            .outWidth

    private companion object {
        const val AUTHORITY = "dev.ipf.whitenoise.test.pngquality"
        const val PRIVATE_MARKER = "synthetic-private-note"
        const val SOURCE_WIDTH = 5_000
        const val SOURCE_HEIGHT = 500
        const val PNG_HEADER_END = 33
        const val MAX_ATTACHMENT_BYTES = 32L * 1024 * 1024
        const val SMALL_LIMIT_BYTES = 40_000
    }
}
