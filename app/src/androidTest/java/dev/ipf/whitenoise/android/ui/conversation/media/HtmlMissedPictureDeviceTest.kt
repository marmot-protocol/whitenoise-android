package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.sandbox.ImageInspection
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeReply
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.Base64

/** With the app's real isolated decoder: which page without all of its pictures still gives chat a still. */
@RunWith(AndroidJUnit4::class)
class HtmlMissedPictureDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val picture =
        ByteArrayOutputStream().use {
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(PNG, 100, it)
            it.toByteArray()
        }

    /** Puts the app's own decoder back. */
    @After
    fun restoreDecoder() = IsolatedMediaDecoder.install(context)

    /** The decoder refuses a damaged picture, and says so. */
    @Test
    fun aDamagedPictureStillAllowsAStill() {
        IsolatedMediaDecoder.install(context)
        val state = open(picture.copyOf(picture.size / 2).also { it.fill(7, fromIndex = 20) })
        assertEquals("the reader shows the page without it", 0, checkNotNull(state.page).pictures.size)
        assertNotNull(state.openingPage)
    }

    /** A valid PNG header can be read even when the image data fails to decode. */
    @Test
    fun aReadableHeaderWithDamagedPixelsStillAllowsAStill() {
        IsolatedMediaDecoder.install(context)
        val tag = "IDAT".encodeToByteArray()
        val headerEnd =
            picture.indices.first { start ->
                start + tag.size <= picture.size && tag.indices.all { picture[start + it] == tag[it] }
            } + tag.size
        val damaged = picture.copyOf().apply { fill(0, fromIndex = headerEnd, toIndex = headerEnd + 2) }
        assertNotNull(IsolatedMediaDecoder.inspect(damaged))

        val state = open(damaged)

        assertEquals(0, checkNotNull(state.page).pictures.size)
        assertNotNull(state.openingPage)
    }

    /** A decoder that gives nothing at all is busy or starting. The next opening has the picture and the still. */
    @Test
    fun aBusyDecoderGivesNoStillUntilTheNextOpening() {
        IsolatedMediaDecoder.installTestTransport(Busy)
        val missed = open(picture)
        assertEquals(0, checkNotNull(missed.page).pictures.size)
        assertNull(missed.openingPage)

        IsolatedMediaDecoder.install(context)
        assertEquals(1, checkNotNull(open(picture).openingPage).pictures.size)
    }

    /** Reopening during a watchdog cooldown cannot permanently lose the picture in the preview. */
    @Test
    fun aCooldownGivesNoStillUntilThePictureCanDecode() {
        val key = "decode:2048:true:${MediaDecodeReply.sha256Hex(picture)}"
        val cooldown = MediaRefusalLedger()
        cooldown.refuse(key, SystemClock.elapsedRealtime() + 60_000)
        try {
            IsolatedMediaDecoder.installTestTransport(Busy)
            val missed = open(picture)
            assertTrue(cooldown.refused(key, SystemClock.elapsedRealtime()))
            assertEquals(0, checkNotNull(missed.page).pictures.size)
            assertNull(missed.openingPage)
        } finally {
            cooldown.refuse(key, SystemClock.elapsedRealtime())
        }
        IsolatedMediaDecoder.install(context)
        assertEquals(1, checkNotNull(open(picture).openingPage).pictures.size)
    }

    /** Opens a new page with a word and the picture in [encoded]. */
    private fun open(encoded: ByteArray): HtmlDocumentState {
        val html = "<p>Word</p><img src='data:image/png;base64,${Base64.getEncoder().encodeToString(encoded)}'>"
        val state = HtmlDocumentState("account", "file", HtmlPictureLabels("Download", "Retry"), { true }, { "" })
        runBlocking { state.open(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(html.toByteArray()))) }
        assertNull(state.error)
        return state
    }

    private object Busy : MediaDecodeTransport {
        override fun decode(
            bytes: ByteArray,
            edge: Int,
            oriented: Boolean,
            operation: Int,
        ): Bitmap? = null

        override fun inspect(bytes: ByteArray): ImageInspection? = null
    }

    private companion object {
        val PNG = Bitmap.CompressFormat.PNG
    }
}
