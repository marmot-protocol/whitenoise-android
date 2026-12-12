package dev.ipf.whitenoise.android.state

import android.graphics.Bitmap
import dev.ipf.marmotkit.AttachmentTransferStateFfi
import dev.ipf.marmotkit.AttachmentTransferStateFfi.CANCELLED
import dev.ipf.marmotkit.AttachmentTransferStateFfi.CLEANED_BY_SETTING
import dev.ipf.marmotkit.AttachmentTransferStateFfi.COMPLETED_UNRETAINED
import dev.ipf.marmotkit.AttachmentTransferStateFfi.FAILED
import dev.ipf.marmotkit.AttachmentTransferStateFfi.PREVIOUSLY_ACQUIRED_UNAVAILABLE
import dev.ipf.marmotkit.AttachmentTransferStateFfi.READY
import dev.ipf.marmotkit.AttachmentTransferStateFfi.REMOVED
import dev.ipf.marmotkit.AttachmentTransferStateFfi.UNAVAILABLE
import dev.ipf.whitenoise.android.media.DiskByteCache
import dev.ipf.whitenoise.android.media.DiskByteCacheKeyProvider
import dev.ipf.whitenoise.android.media.DisplayThumbnailSource
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.media.PersistentDisplayThumbnails
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.IOException
import java.lang.reflect.Field
import java.time.Duration
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DisplayThumbnailRetentionTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var bitmap: Bitmap

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        fixture = MediaDownloadIntegrationFixture()
        bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
    }

    @After
    fun tearDown() {
        fixture.closeAndDrain(dispatcher)
        bitmap.recycle()
        Dispatchers.resetMain()
    }

    @Test
    fun deletedMessageEvictsEveryIndexAfterRestart() =
        runTest(dispatcher) {
            val first = source(0)
            val second = first.copy(attachmentKey = qualifiedRequest(0).copy(attachmentIndex = 1).cacheKey())
            val neighbor = source(1)
            listOf(first, second, neighbor).forEach(::seed)
            val reopened = reopenCache()
            val req = qualifiedRequest(0)
            fixture.state.removeMessageDisplayThumbnails(req.accountRef, req.groupIdHex, req.messageIdHex)
            assertEquals(setOf(neighbor), reopened.storedSources())
        }

    @Test
    fun nativeCleanupRemovesRemovedAndUnbackedSources() =
        runTest(dispatcher) {
            (0..7).map(::source).forEach(::seed)
            listOf(
                CLEANED_BY_SETTING,
                UNAVAILABLE,
                PREVIOUSLY_ACQUIRED_UNAVAILABLE,
                COMPLETED_UNRETAINED,
                FAILED,
                READY,
                CANCELLED,
                COMPLETED_UNRETAINED,
            ).forEachIndexed(fixture::setNativePhase)
            fixture.disk.put(qualifiedRequest(6).cacheKey(), byteArrayOf(1, 2, 3))
            fixture.disk.put(qualifiedRequest(7).cacheKey(), byteArrayOf(4, 5, 6))
            var snapshots = 0
            fixture.onNativeSnapshot = { snapshots++ }
            fixture.state.reconcileDisplayThumbnails()
            assertEquals(setOf(source(5), source(6), source(7)), fixture.thumbnails.storedSources())
            assertTrue("this device's own original stays", fixture.disk.contains(qualifiedRequest(6).cacheKey()))
            assertTrue("an unretained own upload keeps its copy", fixture.disk.contains(qualifiedRequest(7).cacheKey()))
            assertEquals(1, snapshots)
            assertEquals(0, fixture.nativeAssetReads.get())
            assertTrue(fixture.calls.isEmpty())
        }

    @Test
    fun tagAndFullOriginalRemovalRetireTheirDerivatives() =
        runTest(dispatcher) {
            (0..2).forEach { i ->
                seed(source(i))
                fixture.disk.put(
                    qualifiedRequest(i).cacheKey(),
                    byteArrayOf(1),
                    fixture.disk.capturePublicationToken(),
                    source(i).ciphertextTag,
                )
            }
            val originals = { (0..2).filter { fixture.disk.contains(qualifiedRequest(it).cacheKey()) } }
            fixture.state.removeMediaDiskCacheTags(setOf(source(0).ciphertextTag))
            assertEquals("only the tagged original is removed", listOf(1, 2), originals())
            assertEquals(setOf(source(1), source(2)), fixture.thumbnails.storedSources())
            fixture.state.clearMediaDiskCaches()
            assertEquals("every original is cleared", emptyList<Int>(), originals())
            assertEquals(emptySet<DisplayThumbnailSource>(), fixture.thumbnails.storedSources())
        }

    @Test
    fun onlyARetainedBodyOrOwnOriginalKeepsTheDerivative() {
        assertEquals(listOf(READY), AttachmentTransferStateFfi.entries.filter { it.keepsDisplayThumbnail { false } })
        AttachmentTransferStateFfi.entries.forEach { state ->
            assertEquals(!state.removesDisplayThumbnail(), state.keepsDisplayThumbnail { true })
        }
    }

    @Test
    fun foregroundReturnReusesARecentCompletePass() =
        runTest(dispatcher) {
            seed(source(0))
            fixture.state.reconcileDisplayThumbnails()
            assertNull(fixture.state.scheduleForegroundDisplayThumbnailReconciliation())
            ShadowSystemClock.advanceBy(Duration.ofMinutes(16))
            assertNotNull(fixture.state.scheduleForegroundDisplayThumbnailReconciliation())
        }

    @Test
    fun queuedDeletesShareOneSweep() =
        runTest(dispatcher) {
            listOf(source(0), source(1), source(2)).forEach(::seed)
            listOf(qualifiedRequest(0), qualifiedRequest(1)).forEach {
                fixture.state.fenceMessageDisplayThumbnails(it.accountRef, it.groupIdHex, it.messageIdHex)
            }
            assertEquals(setOf(source(0), source(1), source(2)), fixture.thumbnails.storedSources())
            fixture.state.sweepRemovedMessageDisplayThumbnails()
            assertEquals(setOf(source(2)), fixture.thumbnails.storedSources())
        }

    @Test
    fun failedNativeReadDoesNotCountAsAFreshPass() =
        runTest(dispatcher) {
            seed(source(0))
            fixture.onNativeSnapshot = { throw IOException("synthetic unavailable read") }
            fixture.state.reconcileDisplayThumbnails()
            assertNotNull(fixture.state.scheduleForegroundDisplayThumbnailReconciliation())
        }

    @Test
    fun onlyRemovalStatesRemoveTheOriginal() {
        assertEquals(
            setOf(UNAVAILABLE, REMOVED, CLEANED_BY_SETTING, PREVIOUSLY_ACQUIRED_UNAVAILABLE),
            AttachmentTransferStateFfi.entries.filter { it.removesDisplayThumbnail() }.toSet(),
        )
    }

    @Test
    fun failedNativeReadPreservesTheDerivative() =
        runTest(dispatcher) {
            seed(source(0))
            fixture.onNativeSnapshot = { throw IOException("synthetic unavailable read") }
            fixture.state.reconcileDisplayThumbnails()
            assertEquals(setOf(source(0)), fixture.thumbnails.storedSources())
        }

    @Test
    fun runtimeReplacementRejectsLateCleanup() =
        runTest(dispatcher) {
            seed(source(0))
            fixture.setNativePhase(0, CLEANED_BY_SETTING)
            fixture.onNativeSnapshot = { field("marmotRuntime").set(fixture.state, null) }
            fixture.state.reconcileDisplayThumbnails()
            assertEquals(setOf(source(0)), fixture.thumbnails.storedSources())
        }

    @Test
    fun accountLabelDelimitersRemainPartOfTheAccountIdentity() {
        val request = qualifiedRequest().copy(accountRef = "alice|phone")
        assertEquals(request, source(0).copy(attachmentKey = request.cacheKey()).transferRequest())
    }

    private fun seed(source: DisplayThumbnailSource) {
        fixture.thumbnails.write(source, MediaThumbnail(bitmap, 128), fixture.thumbnails.captureGeneration(source))
    }

    private fun reopenCache(): PersistentDisplayThumbnails =
        PersistentDisplayThumbnails(
            DiskByteCache(
                fixture.thumbnailRoot,
                maxBytes = 4L * 1024 * 1024,
                keyProvider = DiskByteCacheKeyProvider { SecretKeySpec(ByteArray(32) { 7 }, "AES") },
            ),
        ).also { field("displayThumbnails").set(fixture.state, it) }

    private fun source(index: Int): DisplayThumbnailSource =
        DisplayThumbnailSource(
            qualifiedRequest(index).cacheKey(),
            reference(index).sourceEpoch,
            reference(index).ciphertextSha256,
            qualifiedRequest(index).sourceMessageIdHex,
        )

    private fun field(name: String): Field =
        WhiteNoiseAppState::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
}
