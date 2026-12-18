package dev.ipf.whitenoise.android.ui.conversation.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoAttachmentCacheProbePublicationTest {
    @Test
    fun staleCacheMissPreservesResolverPublication() {
        val cachedFile = newVideoAttachmentCacheFileState()
        val expectedFile = cachedFile.value
        val resolvedFile = File("resolved-video.mp4")
        cachedFile.value = resolvedFile
        publishVideoAttachmentCacheProbe(cachedFile, expectedFile, null)
        assertEquals(resolvedFile, cachedFile.value)
    }

    @Test
    fun staleCacheHitPreservesResolverPublication() {
        val originalFile = File("original-video.mp4")
        val cachedFile = newVideoAttachmentCacheFileState().apply { value = originalFile }
        val expectedFile = cachedFile.value
        val resolvedFile = File("resolved-video.mp4")
        cachedFile.value = resolvedFile
        publishVideoAttachmentCacheProbe(cachedFile, expectedFile, File("probed-video.mp4"))
        assertEquals(resolvedFile, cachedFile.value)
    }

    @Test
    fun staleCacheMissPreservesSamePathResolverPublication() {
        val originalFile = File("reused-video.mp4")
        val cachedFile = newVideoAttachmentCacheFileState().apply { value = originalFile }
        val expectedFile = cachedFile.value
        val resolvedFile = File(originalFile.path)
        cachedFile.value = resolvedFile
        publishVideoAttachmentCacheProbe(cachedFile, expectedFile, null)
        assertTrue(cachedFile.value === resolvedFile)
    }

    @Test
    fun unchangedCacheStateAcceptsProbeAndClear() {
        val cachedFile = newVideoAttachmentCacheFileState()
        val probedFile = File("probed-video.mp4")
        publishVideoAttachmentCacheProbe(cachedFile, null, probedFile)
        assertEquals(probedFile, cachedFile.value)
        publishVideoAttachmentCacheProbe(cachedFile, probedFile, null)
        assertNull(cachedFile.value)
    }
}
