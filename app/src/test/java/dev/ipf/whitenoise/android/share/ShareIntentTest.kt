package dev.ipf.whitenoise.android.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.FileProviderStrategyCacheRule
import dev.ipf.whitenoise.android.state.AUDIT_LOG_ARCHIVE_MIME_TYPE
import dev.ipf.whitenoise.android.state.AUDIT_LOG_ARCHIVE_NAME
import dev.ipf.whitenoise.android.state.auditLogShareChooserIntent
import dev.ipf.whitenoise.android.unreadableSendMultiple
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ShareIntentTest {
    @get:Rule
    val fileProviderStrategyCacheRule = FileProviderStrategyCacheRule()

    /** The diagnostic export's chooser target parses as one ZIP stream carrying the exact issued URI. */
    @Test
    fun diagnosticExportChooserTargetParsesAsOneZipStream() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val archive =
            java.io.File(context.cacheDir, "audit_logs/session/$AUDIT_LOG_ARCHIVE_NAME").apply {
                parentFile!!.mkdirs()
                writeText("zip")
            }
        val chooser = auditLogShareChooserIntent(context, archive, "Share")
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!

        val request = parseShareRequest(send)!!

        assertEquals(listOf(send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)), request.payload.streamUris)
        assertEquals(AUDIT_LOG_ARCHIVE_MIME_TYPE, request.payload.intentMimeType)
        assertNull(request.payload.text)
        archive.parentFile!!.deleteRecursively()
    }

    @Test
    fun sendText_plain_returnsPayload() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "hello share")
            }
        val payload = parseShareIntent(intent)
        assertEquals("hello share", payload?.text)
        assertTrue(payload?.streamUris?.isEmpty() == true)
    }

    @Test
    fun send_blankText_returnsNull() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "   ")
            }
        assertNull(parseShareIntent(intent))
    }

    @Test
    fun send_stream_returnsUri() {
        val uri = Uri.parse("content://example/image.jpg")
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
            }
        val payload = parseShareIntent(intent)
        assertEquals(listOf(uri), payload?.streamUris)
    }

    @Test
    fun sendMultiple_streams_returnsDistinctUris() {
        val first = Uri.parse("content://example/one")
        val second = Uri.parse("content://example/two")
        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second, first))
            }
        val payload = parseShareIntent(intent)
        assertEquals(listOf(first, second), payload?.streamUris)
    }

    private fun mixedStreamIntent(
        caption: String? = null,
        clip: android.content.ClipData? = null,
    ): Pair<Intent, Uri> {
        val good = Uri.parse("content://example/good")
        val mixed = arrayListOf<Any>(good, "not a uri") as ArrayList<android.os.Parcelable>
        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, mixed)
                caption?.let { putExtra(Intent.EXTRA_TEXT, it) }
                clipData = clip
            }
        return intent to good
    }

    @Test
    @Config(sdk = [30])
    fun sendMultiple_mixedStreamList_keepsOnlyUrisOnApi30() {
        val (intent, good) = mixedStreamIntent(caption = "  keep\n")
        val payload = parseShareIntent(intent)
        assertEquals(listOf(good), payload?.streamUris)
        assertEquals("  keep\n", payload?.text)
    }

    @Test
    @Config(sdk = [33])
    fun sendMultiple_mixedStreamList_keepsOnlyUrisOnApi33() {
        val (intent, good) = mixedStreamIntent()
        assertEquals(listOf(good), parseShareIntent(intent)?.streamUris)
    }

    @Test
    @Config(sdk = [30])
    fun sendMultiple_onlyInvalidStreamElements_fallsBackToClipData() {
        val clipUri = Uri.parse("content://example/clip")
        val clip = android.content.ClipData.newRawUri("share", clipUri)
        val (intent, _) = mixedStreamIntent(clip = clip)
        intent.putParcelableArrayListExtra(
            Intent.EXTRA_STREAM,
            arrayListOf<Any>("a", "b") as ArrayList<android.os.Parcelable>,
        )
        assertEquals(listOf(clipUri), parseShareIntent(intent)?.streamUris)
    }

    @Test
    @Config(sdk = [33])
    fun sendMultiple_onlyInvalidStreamElements_withoutClipData_isNotAShare() {
        val (intent, _) = mixedStreamIntent()
        intent.putParcelableArrayListExtra(
            Intent.EXTRA_STREAM,
            arrayListOf<Any>("a") as ArrayList<android.os.Parcelable>,
        )
        assertNull(parseShareIntent(intent))
    }

    @Test
    @Config(sdk = [30])
    fun sendMultiple_wrongTypedStreamExtra_isNotAShare() {
        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, "not a list")
            }
        assertNull(parseShareIntent(intent))
    }

    @Test
    fun sendMultiple_textPlain_returnsPayload() {
        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "shared lines")
            }
        val payload = parseShareIntent(intent)
        assertEquals("shared lines", payload?.text)
        assertTrue(payload?.streamUris?.isEmpty() == true)
    }

    @Test
    fun unsupportedAction_returnsNull() {
        assertNull(parseShareIntent(Intent(Intent.ACTION_VIEW)))
    }

    @Test
    fun malformedNullIntent_returnsNull() {
        assertNull(parseShareIntent(null))
    }

    /**
     * Verifies raw EXTRA_TEXT parsing independently of stream contents; production draft merge is tested separately.
     */
    @Test
    fun plainTextPreservesWhitespaceWithoutReadingFileContents() {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "  original text\n")
            }
        assertEquals("  original text\n", parseShareIntent(intent)?.text)
    }

    /** A multiple share whose extras fail to unparcel is not a share, rather than an exception at the Activity. */
    @Test
    @Config(sdk = [30])
    fun multipleShareWithUnreadableExtrasIsNotAShare() {
        assertNull(parseShareIntent(unreadableSendMultiple()))
    }
}
