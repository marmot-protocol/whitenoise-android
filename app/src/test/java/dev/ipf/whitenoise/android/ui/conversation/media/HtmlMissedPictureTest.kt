package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.os.SystemClock
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeReply
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.MediaRefusalLedger
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Chat's still is made from a page that lacks a picture only when no later opening would show that picture either. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HtmlMissedPictureTest {
    @get:Rule val folder = TemporaryFolder()
    private var now = 0L
    private var onSourcePicture: () -> Unit = {}
    private val refusals = MediaRefusalLedger()
    private val state =
        HtmlDocumentState(
            account = "account",
            file = "file",
            labels = HtmlPictureLabels("Download", "Retry"),
            isCurrent = { true },
            sourcePicture = {
                onSourcePicture()
                "[picture $it]"
            },
            nanoTime = { now },
        )

    /** Puts the shared test decoder back. */
    @After fun restoreDecoder() = IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)

    /** A decoder that is busy or still starting costs the page its picture and its still, until the next opening. */
    @Test fun aBusyDecoderGivesNoStillUntilTheNextOpening() =
        runTest {
            install { _, _ -> null }
            open(picture(1))
            assertEquals("the reader shows the page without it", 0, checkNotNull(state.page).pictures.size)
            assertNull("nothing to make a still from", state.openingPage)

            IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
            state.reset()
            open(picture(1))
            assertEquals(1, checkNotNull(state.openingPage).pictures.size)
        }

    /** Losing the bytes after reading the markup leaves the still for a later opening. */
    @Test fun aFailedPictureReadGivesNoStillUntilTheNextOpening() =
        runTest {
            val html = "<p>Word</p><img src='${picture(1)}'>"
            val file = folder.newFile().apply { writeText(html) }
            onSourcePicture = { file.writeText("") }
            state.open(HtmlReaderBytes(file))
            assertEquals(0, checkNotNull(state.page).pictures.size)
            assertNull(state.openingPage)

            state.reset()
            onSourcePicture = {}
            file.writeText(html)
            state.open(HtmlReaderBytes(file))
            assertEquals(1, checkNotNull(state.openingPage).pictures.size)
        }

    /** One missed picture is enough, wherever it is on the page. */
    @Test fun oneMissedPictureOfSeveralGivesNoStill() =
        runTest {
            for (missed in 1..3) {
                val busyFor = testPicture(edge = missed)
                install { bytes, edge -> if (bytes.contentEquals(busyFor)) null else decodeForTest(bytes, edge) }
                state.reset()
                open(picture(1), picture(2), picture(3))
                assertEquals(2, checkNotNull(state.page).pictures.size)
                assertNull("picture $missed", state.openingPage)
            }
        }

    /** The decoder refuses a damaged or unsupported picture every time, so the page is shown as it always will be. */
    @Test fun aRefusedPictureStillAllowsAStill() =
        runTest {
            install { bytes, _ -> refuse(bytes, rejected = true) }
            open(picture(REFUSED_EDGE))
            assertEquals(0, checkNotNull(state.page).pictures.size)
            assertSame(state.page, assertStill())
        }

    /** A picture that is no picture, or too large for the reader, is never sent to the decoder at all. */
    @Test fun aPictureThatCannotBeReadStillAllowsAStill() =
        runTest {
            install { _, _ -> error("nothing to decode") }
            open("data:image/png;base64,=", "data:image/png;base64,")
            assertStill()
            val tooLarge = Base64.getEncoder().encodeToString(ByteArray(HTML_PICTURE_MAX_BYTES + 1))
            state.reset()
            open("data:image/png;base64,$tooLarge")
            assertStill()
        }

    /** The decoder gives up on a picture that takes it too long, which can go faster the next time. */
    @Test fun aPictureThatTookTooLongGivesNoStill() =
        runTest {
            install { bytes, _ ->
                now += TimeUnit.SECONDS.toNanos(6)
                refuse(bytes, rejected = false)
            }
            open(picture(TOO_LONG_EDGE))
            assertNotNull(state.page)
            assertNull(state.openingPage)
        }

    /** Pictures that are not read because the page's time ran out are missed too. */
    @Test fun picturesAfterTheTimeRanOutGiveNoStill() =
        runTest {
            install { bytes, edge ->
                now += TimeUnit.SECONDS.toNanos(15)
                decodeForTest(bytes, edge)
            }
            open(picture(1), picture(2))
            assertEquals(1, checkNotNull(state.page).pictures.size)
            assertNull(state.openingPage)
        }

    /** The page the still is made from, which there has to be. */
    private fun assertStill(): LocalHtmlDocument {
        assertNull(state.error)
        return checkNotNull(state.openingPage) { "a still is allowed" }
    }

    /** Opens a page with a word and these pictures. */
    private suspend fun open(vararg pictures: String) {
        val html = "<p>Word</p>" + pictures.joinToString("") { "<img src='$it'>" }
        state.open(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(html.toByteArray())))
    }

    /** A picture of [edge] pixels, as a file holds it. */
    private fun picture(edge: Int): String {
        val bytes = testPicture(edge = edge)
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes)
    }

    /** Records whether the decoder rejected the picture or stopped before decoding it. */
    private fun refuse(
        bytes: ByteArray,
        rejected: Boolean,
    ): Bitmap? {
        val key = "0:1:0:" + MediaDecodeReply.sha256Hex(bytes)
        refusals.refuse(key, SystemClock.elapsedRealtime() + 60_000, rejected = rejected)
        return null
    }

    /** Decodes as the shared test decoder does. */
    private fun decodeForTest(
        bytes: ByteArray,
        edge: Int,
    ) = TestMediaDecodeTransport.decode(bytes, edge, oriented = true, operation = 0)

    /** Installs a decoder that answers with [decode]. */
    private fun install(decode: (ByteArray, Int) -> Bitmap?) =
        IsolatedMediaDecoder.installTestTransport(
            object : MediaDecodeTransport by TestMediaDecodeTransport {
                override fun decode(
                    bytes: ByteArray,
                    edge: Int,
                    oriented: Boolean,
                    operation: Int,
                ) = decode(bytes, edge)
            },
        )

    private companion object {
        /** Only for refused pictures, because a refusal can outlast its test. */
        const val REFUSED_EDGE = 9
        const val TOO_LONG_EDGE = 10
    }
}
