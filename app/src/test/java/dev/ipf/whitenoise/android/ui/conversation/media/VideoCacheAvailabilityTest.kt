package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs the production video cache-availability effect with only its disk probe replaced where a test needs it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VideoCacheAvailabilityTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A metadata-only epoch change keeps a valid retained file and clears one that is no longer on disk. */
    @Test
    fun epochChangeRevalidatesTheRetainedFile() {
        val retained = File(context.cacheDir, "retained-video.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val epoch = mutableStateOf(1uL)
        val probedEpochs = CopyOnWriteArrayList<ULong>()
        lateinit var availability: VideoCacheAvailability
        composeRule.setContent {
            val reference = videoReference(epoch.value)
            availability =
                rememberCachedVideoAttachmentFileState(context, MESSAGE, 0, reference) { _, _, _, probed ->
                    probedEpochs += probed.sourceEpoch
                    null
                }
        }
        awaitProbe { availability.resolved.value }
        composeRule.runOnIdle { availability.file.value = retained }

        composeRule.runOnIdle { epoch.value = 2uL }
        awaitProbe { 2uL in probedEpochs && availability.resolved.value }
        composeRule.runOnIdle { assertEquals("a valid retained file survives", retained, availability.file.value) }

        retained.delete()
        composeRule.runOnIdle { epoch.value = 3uL }
        awaitProbe { 3uL in probedEpochs && availability.resolved.value }
        composeRule.runOnIdle { assertNull("a missing retained file is cleared", availability.file.value) }
    }

    /** A cache miss that finishes after a resolver published its file never clears that file. */
    @Test
    fun lateProbeMissKeepsTheResolverPublication() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resolved = File(context.cacheDir, "resolved-video.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        lateinit var availability: VideoCacheAvailability
        composeRule.setContent {
            availability =
                rememberCachedVideoAttachmentFileState(context, MESSAGE, 0, videoReference(1uL)) { _, _, _, _ ->
                    entered.countDown()
                    check(release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)) { "probe was not released" }
                    null
                }
        }
        awaitProbe { entered.count == 0L }
        composeRule.runOnIdle { availability.file.value = resolved }
        release.countDown()
        awaitProbe { availability.resolved.value }

        composeRule.runOnIdle { assertEquals(resolved, availability.file.value) }
    }

    /** Without an injected probe, as in the viewer, a valid file in the video cache is found on entry. */
    @Test
    fun defaultProbeFindsTheCachedVideoFile() {
        val reference = videoReference(1uL)
        val cached =
            videoAttachmentCacheFileForTests(context, MESSAGE, 0, reference).apply {
                parentFile!!.mkdirs()
                writeBytes(byteArrayOf(7, 8, 9))
            }
        lateinit var availability: VideoCacheAvailability
        composeRule.setContent { availability = rememberCachedVideoAttachmentFileState(context, MESSAGE, 0, reference) }
        awaitProbe { availability.resolved.value }

        composeRule.runOnIdle { assertEquals(cached, availability.file.value) }
        cached.delete()
    }

    /** Waits for [settled], idling Compose on each poll so the main looper delivers the probe's publication. */
    private fun awaitProbe(settled: () -> Boolean) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            settled()
        }
    }

    /** A video reference whose content identity stays fixed while [sourceEpoch] changes. */
    private fun videoReference(sourceEpoch: ULong) =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "c".repeat(64),
            plaintextSha256 = "p".repeat(64),
            nonceHex = "n".repeat(24),
            fileName = "clip.mp4",
            mediaType = "video/mp4",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = sourceEpoch,
            dim = null,
            thumbhash = null,
        )

    private companion object {
        const val MESSAGE = "video-cache-availability"
        const val WAIT_MILLIS = 10_000L
    }
}
