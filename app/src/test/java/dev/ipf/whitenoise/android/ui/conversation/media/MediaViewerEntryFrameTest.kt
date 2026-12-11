package dev.ipf.whitenoise.android.ui.conversation.media

import android.os.Looper
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.BroadcastFrameClock
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Window admission waits for a submitted hardware frame and cannot outlive a cancelled viewer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaViewerEntryFrameTest {
    @Test
    fun hardwareEntryDoesNotBeginAtPreDrawOrBeforeCommit() =
        runBlocking {
            val view = hardwareView()
            var entered = false
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    awaitMediaViewerEntryFrame(view)
                    entered = true
                }
            assertFalse(entered)
            view.viewTreeObserver.dispatchOnPreDraw()
            assertFalse(entered)
            val callbacks = captureCommits(view)
            assertEquals(1, callbacks.size)
            callbacks.single().run()
            yield()
            assertTrue(entered)
            job.join()
        }

    @Test
    fun softwareHostProceedsAtPreDrawWithoutWaitingForAnUnsupportedCommit() =
        runBlocking {
            val view = View(ApplicationProvider.getApplicationContext())
            var entered = false
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    awaitMediaViewerEntryFrame(view)
                    entered = true
                }
            assertFalse(entered)
            view.viewTreeObserver.dispatchOnPreDraw()
            yield()
            assertTrue(entered)
            assertTrue(captureCommits(view).isEmpty())
            job.join()
        }

    @Test
    fun cancellationBeforePreDrawRemovesThePendingAdmission() =
        runBlocking {
            val view = hardwareView()
            var entered = false
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    awaitMediaViewerEntryFrame(view)
                    entered = true
                }
            job.cancelAndJoin()
            shadowOf(Looper.getMainLooper()).idle()
            view.viewTreeObserver.dispatchOnPreDraw()
            assertTrue(captureCommits(view).isEmpty())
            assertFalse(entered)
        }

    @Test
    fun cancellationAfterPreDrawUnregistersTheCommitCallback() =
        runBlocking {
            val view = hardwareView()
            val job = launch(start = CoroutineStart.UNDISPATCHED) { awaitMediaViewerEntryFrame(view) }
            view.viewTreeObserver.dispatchOnPreDraw()
            job.cancelAndJoin()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(captureCommits(view).isEmpty())
        }

    @Test
    fun commitAlreadyCapturedByTheRendererCannotReviveACancelledViewer() =
        runBlocking {
            val view = hardwareView()
            var entered = false
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    awaitMediaViewerEntryFrame(view)
                    entered = true
                }
            view.viewTreeObserver.dispatchOnPreDraw()
            val committed = captureCommits(view).single()
            job.cancelAndJoin()
            shadowOf(Looper.getMainLooper()).idle()
            committed.run()
            yield()
            assertFalse(entered)
        }

    @Test
    fun sourceLossDuringWindowAdmissionUnregistersCommitAndFallsBackWithoutTravel() = sourceLossDuringAdmission(false)

    @Test
    fun rendererCapturedCommitCannotStartTravelAfterItsSourceWasLost() = sourceLossDuringAdmission(true)

    @Test
    fun midCloseSourceLossKeepsCurrentProgressWithoutSnappingBackToFullscreen() =
        runBlocking {
            val clock = BroadcastFrameClock()
            val progress = Animatable(1f)
            var available = true
            var lost = false
            val job =
                launch(clock, start = CoroutineStart.UNDISPATCHED) {
                    lost =
                        animateMediaViewerMotion(
                            progress,
                            closing = true,
                            sourceAvailable = { available },
                            awaitEntryFrame = {},
                            onSettled = {},
                        )
                }
            yield()
            clock.sendFrame(0L)
            yield()
            clock.sendFrame(80_000_000L)
            yield()
            val midClose = progress.value
            assertTrue("closing travel must be mid-flight before source loss: $midClose", midClose in 0.05f..0.95f)
            available = false
            clock.sendFrame(96_000_000L)
            withTimeout(5_000) { job.join() }
            assertTrue("source loss must be reported", lost)
            assertTrue("mid-close source loss must not snap back to 1f: ${progress.value}", progress.value < 0.99f)
        }

    @Test
    fun interruptedOpenToCloseScalesDurationByRemainingFraction() =
        runBlocking {
            val clock = BroadcastFrameClock()
            val progress = Animatable(0.4f)
            val job =
                launch(clock, start = CoroutineStart.UNDISPATCHED) {
                    animateMediaViewerMotion(
                        progress,
                        closing = true,
                        sourceAvailable = { true },
                        awaitEntryFrame = {},
                        onSettled = {},
                    )
                }
            yield()
            clock.sendFrame(0L)
            yield()
            // Scaled duration for 0.4 remaining is ~92 ms (< full 230 ms).
            clock.sendFrame(120_000_000L)
            withTimeout(5_000) { job.join() }
            assertEquals(0f, progress.value, 0f)
        }

    /**
     * Drives an entry flight whose thumbnail disappears while waiting for the window frame, optionally after the
     * renderer captured the commit, and checks it settles once at full progress with no commit callback left behind.
     */
    private fun sourceLossDuringAdmission(captureBeforeLoss: Boolean) =
        runBlocking {
            val view = hardwareView()
            val clock = BroadcastFrameClock()
            val progress = Animatable(0f)
            var available = true
            var settled = 0
            val job =
                launch(clock, start = CoroutineStart.UNDISPATCHED) {
                    animateMediaViewerMotion(
                        progress,
                        closing = false,
                        sourceAvailable = { available },
                        awaitEntryFrame = { awaitMediaViewerEntryFrame(view) },
                        onSettled = { settled++ },
                    )
                }
            yield()
            view.viewTreeObserver.dispatchOnPreDraw()
            val captured = if (captureBeforeLoss) captureCommits(view).single() else null
            available = false
            clock.sendFrame(1_000_000L)
            withTimeout(5_000) { job.join() }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(captureCommits(view).isEmpty())
            captured?.run()
            yield()
            assertEquals(1f, progress.value, 0f)
            assertEquals(1, settled)
            assertFalse(job.isActive)
        }

    private fun hardwareView(): View =
        object : View(ApplicationProvider.getApplicationContext()) {
            override fun isHardwareAccelerated(): Boolean = true
        }

    /** Simulates ViewRootImpl taking ownership of one frame's callbacks before submitting it. */
    @Suppress("UNCHECKED_CAST")
    private fun captureCommits(view: View): List<Runnable> {
        val method = android.view.ViewTreeObserver::class.java.getDeclaredMethod("captureFrameCommitCallbacks")
        method.isAccessible = true
        return method.invoke(view.viewTreeObserver) as? List<Runnable> ?: emptyList()
    }
}
