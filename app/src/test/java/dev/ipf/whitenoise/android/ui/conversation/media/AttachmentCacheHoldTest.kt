package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.media.AttachmentPlaintextCache
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.holdCacheFileInUse
import dev.ipf.whitenoise.android.media.releaseCacheFileInUse
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentCacheHoldTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val root = Files.createTempDirectory("attachment-cache-hold").toFile()

    private val directory = File(root, MediaCacheDirs.VIDEO).apply { mkdirs() }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    /** Save and Share read a materialized video under a hold, so a trim meanwhile keeps it, and later evicts it. */
    @Test
    fun aMaterializedFileIsHeldWhileItIsUsed() =
        runTest {
            val file = File(directory, "clip.mp4").apply { writeBytes(ByteArray(8)) }

            val keptDuringUse =
                withHeldMaterializedFile(materialize = { file }) { held ->
                    AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
                    held.isFile
                }

            assertTrue(keptDuringUse)
            AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
            assertFalse(file.isFile)
        }

    @Test
    fun aFileEvictedBeforeTheHoldIsMaterializedAgain() =
        runTest {
            val file = File(directory, "clip.mp4")
            var materializations = 0

            val readable =
                withHeldMaterializedFile(
                    materialize = {
                        materializations++
                        // The first publication is evicted before the hold, the second lands under it.
                        if (materializations == 2) file.writeBytes(ByteArray(8))
                        file
                    },
                ) { held -> held.isFile }

            assertTrue(readable)
            assertEquals(2, materializations)
        }

    @Test
    fun aRepublicationOnAnotherPathIsHeldAndUsed() =
        runTest {
            val evicted = File(directory, "evicted.mp4")
            val republished = File(directory, "republished.mp4")
            var materializations = 0

            val used =
                withHeldMaterializedFile(
                    materialize = {
                        materializations++
                        if (materializations == 1) {
                            evicted
                        } else {
                            republished.apply { writeBytes(ByteArray(8)) }
                        }
                    },
                ) { held ->
                    AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
                    held.takeIf(File::isFile)
                }

            assertEquals(republished, used)
            AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
            assertFalse(republished.isFile)
        }

    /**
     * A hold that lands while a trim has already chosen its file is never confirmed for a file that trim then deletes:
     * the holder's presence check waits for the trim. A hold that lands before the trim reaches a file keeps it,
     * since the trim reads the holds again before each deletion.
     */
    @Test
    fun aHoldRacingAnEvictionIsNeverConfirmedForADeletedFile() {
        val raced = File(directory, "raced.mp4").apply { writeBytes(ByteArray(8)) }
        val waiting = File(directory, "waiting.mp4").apply { writeBytes(ByteArray(8)) }
        assertTrue(raced.setLastModified(1_000L) && waiting.setLastModified(2_000L))
        val chosen = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        AttachmentPlaintextCache.beforeEvictionForTests = { file ->
            if (file == raced) {
                chosen.countDown()
                proceed.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            val trim = thread { AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L) }
            assertTrue(chosen.await(5, TimeUnit.SECONDS))
            holdCacheFileInUse(raced)
            holdCacheFileInUse(waiting)
            var racedConfirmed = false
            var waitingConfirmed = false
            val check =
                thread {
                    racedConfirmed = AttachmentPlaintextCache.isHeldFilePresent(raced)
                    waitingConfirmed = AttachmentPlaintextCache.isHeldFilePresent(waiting)
                }
            // Let the check reach the trim's lock before the trim deletes the file it already chose.
            check.join(200L)
            proceed.countDown()
            trim.join(5_000L)
            check.join(5_000L)
            assertFalse(racedConfirmed && !raced.isFile)
            assertTrue(waitingConfirmed && waiting.isFile)
        } finally {
            AttachmentPlaintextCache.beforeEvictionForTests = null
            releaseCacheFileInUse(raced)
            releaseCacheFileInUse(waiting)
        }
    }

    @Test
    fun aComposedViewerHoldsItsFileUntilItLeaves() {
        val file = File(directory, "clip.mp4").apply { writeBytes(ByteArray(8)) }
        val showing = mutableStateOf(true)
        composeRule.setContent { if (showing.value) HoldCacheFileWhileComposed(file) }
        composeRule.waitForIdle()
        AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
        assertTrue(file.isFile)
        composeRule.runOnIdle { showing.value = false }
        composeRule.waitForIdle()
        AttachmentPlaintextCache.trimDirectoryToByteCap(directory, 0L)
        assertFalse(file.isFile)
    }

    private val context: Context = ApplicationProvider.getApplicationContext()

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

    /** The default cache probe locates a committed ephemeral video file for the active slot. */
    @Test
    fun defaultProbeFindsTheCachedVideoFile() {
        val reference = videoReference(1uL)
        val slot =
            EphemeralPlaybackSlot(
                context.cacheDir,
                MediaCacheDirs.VIDEO,
                MESSAGE,
                0,
                reference.sourceEpoch,
                reference.ciphertextSha256,
            )
        val entry = EphemeralPlaybackStore.beginPublication(slot)
        entry.file.parentFile!!.mkdirs()
        entry.file.writeBytes(byteArrayOf(7, 8, 9))
        assertTrue(EphemeralPlaybackStore.commitPublication(entry))
        val cached = entry.file
        lateinit var availability: VideoCacheAvailability
        composeRule.setContent { availability = rememberCachedVideoAttachmentFileState(context, MESSAGE, 0, reference) }
        awaitProbe { availability.resolved.value }
        composeRule.runOnIdle { assertEquals(cached, availability.file.value) }
        EphemeralPlaybackStore.forgetFile(cached)
        cached.delete()
    }

    private fun awaitProbe(settled: () -> Boolean) {
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.waitForIdle()
            settled()
        }
    }

    private fun videoReference(sourceEpoch: ULong) =
        attachmentReference(
            ciphertextSha256 = "c".repeat(64),
            plaintextSha256 = "p".repeat(64),
            nonceHex = "n".repeat(24),
            fileName = "clip.mp4",
            mediaType = "video/mp4",
            sourceEpoch = sourceEpoch,
        )

    private companion object {
        const val MESSAGE = "video-cache-availability"
        const val WAIT_MILLIS = 10_000L
    }
}
