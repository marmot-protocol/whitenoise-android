package dev.ipf.whitenoise.android.media.sandbox

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.AnimationSourceAdmission
import dev.ipf.whitenoise.android.media.AnimationSourceKind
import dev.ipf.whitenoise.android.media.AnimationSourceRefusal
import dev.ipf.whitenoise.android.media.AnimationStartupException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ViewerAnimationRequestTest {
    /** Ordinary OPEN cannot smuggle dimensions, and viewer OPEN requires an exact bounded canvas. */
    @Test
    fun explicitOriginalOpenCannotBypassCanvasAdmission() {
        assertNull(readViewerAnimationOutput(Bundle()))
        val valid =
            Bundle().apply {
                putBoolean("viewerOriginal", true)
                putInt("viewerWidth", 4096)
                putInt("viewerHeight", 1024)
            }
        assertEquals(16 * 1024 * 1024, requireNotNull(readViewerAnimationOutput(valid)).capacityBytes)
        for ((width, height) in listOf(0 to 1, 4096 to 4096, Int.MAX_VALUE to Int.MAX_VALUE)) {
            val request =
                Bundle(valid).apply {
                    putInt("viewerWidth", width)
                    putInt("viewerHeight", height)
                }
            assertThrows(IllegalArgumentException::class.java) { readViewerAnimationOutput(request) }
        }
        for (name in listOf("viewerWidth", "viewerHeight")) {
            assertThrows(IllegalArgumentException::class.java) {
                readViewerAnimationOutput(Bundle().apply { putInt(name, 1) })
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            readViewerAnimationOutput(Bundle().apply { putBoolean("viewerSinglePassGif", true) })
        }
        val singlePass = Bundle(valid).apply { putBoolean("viewerSinglePassGif", true) }
        val parsedSinglePass = requireNotNull(readViewerAnimationOutput(singlePass))
        assertEquals(true, parsedSinglePass.singlePassGifBudget)
        assertNull(animationStatusTermination(AnimationFrameProtocol.PLAYBACK_COMPLETED, singlePassGifBudget = false))
        assertEquals(
            dev.ipf.whitenoise.android.media.AnimationTermination.PlaybackCompleted,
            animationStatusTermination(AnimationFrameProtocol.PLAYBACK_COMPLETED, singlePassGifBudget = true),
        )
    }

    /**
     * `createViewer` derives output dimensions from a precomputed admission without rescanning bytes on the host,
     * while still refusing non-GIF admissions in single-pass GIF mode and still walking bytes when none is supplied.
     */
    @Test
    fun createViewerReusesPrecomputedAdmissionWithoutHostContainerRescan() {
        val nonContainerBytes = byteArrayOf(0x01, 0x02, 0x03)
        val gifAdmission = AnimationSourceAdmission.Admitted(AnimationSourceKind.Gif, 498, 282, 256)
        val webpAdmission = AnimationSourceAdmission.Admitted(AnimationSourceKind.Webp, 320, 240, 24)
        val refused = AnimationSourceAdmission.Refused(AnimationSourceRefusal.WorkLimit)

        // Direct output derivation uses precomputed dimensions without inspecting nonContainerBytes.
        val gifOutput = requireNotNull(admitViewerAnimationOutput(nonContainerBytes, true, gifAdmission))
        assertEquals(498, gifOutput.width)
        assertEquals(282, gifOutput.height)
        assertEquals(true, gifOutput.singlePassGifBudget)

        val webpOutput = requireNotNull(admitViewerAnimationOutput(nonContainerBytes, false, webpAdmission))
        assertEquals(320, webpOutput.width)
        assertEquals(240, webpOutput.height)
        assertEquals(false, webpOutput.singlePassGifBudget)

        assertNull(admitViewerAnimationOutput(nonContainerBytes, true, webpAdmission))
        assertNull(admitViewerAnimationOutput(nonContainerBytes, true, refused))
        assertNull(admitViewerAnimationOutput(nonContainerBytes, true, AnimationSourceAdmission.NotAnimation))
        assertNull(admitViewerAnimationOutput(nonContainerBytes, true, precomputedAdmission = null))

        // Production createViewer reaches service binding when given precomputedAdmission, proving no second host scan.
        val bindCalls = AtomicInteger()
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val spyContext =
            object : ContextWrapper(baseContext) {
                override fun getApplicationContext(): Context = this

                override fun bindService(
                    service: Intent,
                    conn: ServiceConnection,
                    flags: Int,
                ): Boolean {
                    bindCalls.incrementAndGet()
                    return false
                }

                override fun bindIsolatedService(
                    service: Intent,
                    flags: Int,
                    instanceName: String,
                    executor: Executor,
                    conn: ServiceConnection,
                ): Boolean {
                    bindCalls.incrementAndGet()
                    return false
                }
            }
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor
                .submit {
                    assertNull(
                        IsolatedAnimationSession.createViewer(
                            context = spyContext,
                            bytes = nonContainerBytes,
                            singlePassGifBudget = true,
                            precomputedAdmission = null,
                        ),
                    )
                    assertEquals(0, bindCalls.get())

                    assertThrows(AnimationStartupException::class.java) {
                        IsolatedAnimationSession.createViewer(
                            context = spyContext,
                            bytes = nonContainerBytes,
                            singlePassGifBudget = true,
                            precomputedAdmission = gifAdmission,
                        )
                    }
                    assertEquals(1, bindCalls.get())

                    assertNull(
                        IsolatedAnimationSession.createViewer(
                            context = spyContext,
                            bytes = nonContainerBytes,
                            singlePassGifBudget = true,
                            precomputedAdmission = webpAdmission,
                        ),
                    )
                    assertEquals(1, bindCalls.get())
                }.get()
        } finally {
            executor.shutdownNow()
        }
    }
}
