package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** The actual production request serializer carries exact doubles, not rounded legacy region integers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReusableSvgPayloadTest {
    /**
     * Inspects the serialized vector request to distinguish fractional SVG bounds from the integer raster
     * protocol.
     */
    @Test
    fun defaultTransportSerializesOnlyTheDedicatedFractionalShape() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("svg-request-", ".xml", context.cacheDir).apply { writeText("<svg/>") }
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                SharedMemory.create("svg-payload-test", 4).use { output ->
                    // ReusableMediaTransport sends exactly this bundle for every decode request.
                    val payloadFor = { request: MediaDecodeRequest ->
                        MediaDecodeReply.decodeRequestBundle(context, input, output, request)
                    }
                    val region = ViewerSvgRegion(12.0, 12.0, 12.023, 12.023)
                    val payload =
                        payloadFor(
                            MediaDecodeRequest(2803, false, MediaDecodePolicy.VIEWER_SVG_REGION, svgRegion = region),
                        )
                    assertEquals(MediaDecodePolicy.VIEWER_SVG_REGION, payload.getInt("operation"))
                    assertEquals(region, readViewerSvgRegion(payload))
                    assertEquals(2803, payload.getInt("edge"))
                    assertFalse(payload.containsKey("width"))
                    assertFalse(payload.containsKey("height"))
                    assertFalse(payload.containsKey("left"))
                    val rasterRegion = MediaImageRegion(0, 0, 1, 1)
                    val raster =
                        payloadFor(MediaDecodeRequest(1, false, MediaDecodePolicy.REGION, region = rasterRegion))
                    assertTrue(raster.containsKey("left"))
                    assertFalse(raster.containsKey("svgLeft"))
                }
            }
        } finally {
            check(file.delete())
        }
    }

    /** Pins the transport to the serializer that the test above exercises. */
    @Test
    fun reusableTransportSendsTheSharedDecodeBundle() {
        val exchange = mainSource("media/sandbox/ReusableMediaTransport.kt").functionBody("exchange")
        assertTrue(
            "the request path must send the shared decode bundle",
            "MediaDecodeReply.decodeRequestBundle(context, input, output, request)" in exchange,
        )
    }
}
