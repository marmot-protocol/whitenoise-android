package dev.ipf.whitenoise.android.media

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor

class PlaybackPlaintextPurgeTest {
    private val root = Files.createTempDirectory("playback-plaintext-purge").toFile()
    private val voice = File(root, MediaCacheDirs.VOICE).apply { mkdirs() }
    private val video = File(root, MediaCacheDirs.VIDEO).apply { mkdirs() }
    private lateinit var releaseExecutor: Executor

    @Before
    fun setUp() {
        releaseExecutor = AttachmentPlaintextCache.purgeOnReleaseExecutor
        AttachmentPlaintextCache.purgeOnReleaseExecutor = Executor(Runnable::run)
    }

    @After
    fun tearDown() {
        AttachmentPlaintextCache.purgeOnReleaseExecutor = releaseExecutor
        root.deleteRecursively()
    }

    @Test
    fun namesRoundTripThroughTheSharedWriterFormat() {
        val name = playbackPlaintextFileName("ab12", 3, 7uL, "m4a")

        assertEquals("ab12-3-7.m4a", name)
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL), parsePlaybackPlaintextName(name))
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL), parsePlaybackPlaintextName("$name.cache-4--1234.tmp"))
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL), parsePlaybackPlaintextName("$name.cache-4-1234.tmp"))
        assertNull(parsePlaybackPlaintextName("vidmeta-123.tmp"))
        assertNull(parsePlaybackPlaintextName("ab12-x-7.m4a"))
    }

    @Test
    fun purgeDeletesExactlyTheMessagesCopiesInBothDirectories() {
        val voiceCopy = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))
        val voiceTemp = file(voice, playbackPlaintextFileName("abc", 1, 1uL, "ogg") + ".cache-2-99.tmp")
        val videoCopy = file(video, playbackPlaintextFileName("ABC", 2, 5uL, "mp4"))
        val longerId = file(voice, playbackPlaintextFileName("abcd", 0, 1uL, "m4a"))
        val dashedId = file(video, playbackPlaintextFileName("abc-1", 0, 5uL, "mp4"))
        val otherId = file(video, playbackPlaintextFileName("fff", 0, 1uL, "mp4"))
        val composerTemp = file(video, "vidmeta-1.tmp")

        val purged = purgeMessagePlaybackPlaintext(root, setOf("abc"))

        assertFalse(voiceCopy.exists())
        assertFalse(voiceTemp.exists())
        assertFalse(videoCopy.exists())
        assertTrue("a longer id sharing the prefix keeps its copy", longerId.exists())
        assertTrue("an id extended by a dash keeps its copy", dashedId.exists())
        assertTrue(otherId.exists())
        assertTrue(composerTemp.exists())
        assertEquals(
            setOf(
                PlaybackPlaintextName("abc", 0, 1uL),
                PlaybackPlaintextName("abc", 1, 1uL),
                PlaybackPlaintextName("ABC", 2, 5uL),
            ),
            purged,
        )
    }

    @Test
    fun aHeldCopyOutlivesThePurgeOnlyUntilItsLastHoldIsReleased() {
        val copy = file(video, playbackPlaintextFileName("abc", 0, 1uL, "mp4"))
        holdCacheFileInUse(copy)
        holdCacheFileInUse(copy)

        purgeMessagePlaybackPlaintext(root, setOf("abc"))
        assertTrue("a player still reading the copy keeps it", copy.exists())

        releaseCacheFileInUse(copy)
        assertTrue(copy.exists())
        releaseCacheFileInUse(copy)
        assertFalse("the last release deletes the purged copy", copy.exists())
    }

    @Test
    fun anUnpurgedHeldCopySurvivesItsRelease() {
        val copy = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))
        holdCacheFileInUse(copy)
        purgeMessagePlaybackPlaintext(root, setOf("other"))
        releaseCacheFileInUse(copy)

        assertTrue(copy.exists())
    }

    @Test
    fun purgeFencesAPublicationAlreadyInFlight() {
        val finalFile = File(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))
        val key = AttachmentCachePublication.attachmentKey("abc", 0, 1uL)
        val permit = requireNotNull(AttachmentCachePublication.capturePermit(key))
        file(voice, finalFile.name + ".cache-1-1.tmp")

        purgeMessagePlaybackPlaintext(root, setOf("abc"))
        val published = AttachmentCachePublication.publishWithPermit(key, finalFile, byteArrayOf(1, 2, 3), permit)

        assertFalse(published)
        assertFalse(finalFile.exists())
    }

    @Test
    fun purgeFencesAWriterThatHasNoTempFileYet() {
        val finalFile = File(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))
        val key = AttachmentCachePublication.attachmentKey("abc", 0, 1uL)
        val permit = requireNotNull(AttachmentCachePublication.capturePermit(key))

        purgeMessagePlaybackPlaintext(root, setOf("ABC"))
        val published = AttachmentCachePublication.publishWithPermit(key, finalFile, byteArrayOf(1, 2, 3), permit)

        assertFalse("a writer captured before the purge cannot land the removed message's copy", published)
        assertFalse(finalFile.exists())
        assertTrue("no temp file is left behind", voice.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun purgeKeepsPermitsOfOtherMessagesOnTheSameStripe() {
        val removedKey = AttachmentCachePublication.attachmentKey("abc", 0, 1uL)
        val keptId =
            generateSequence(0) { it + 1 }
                .map { "keep$it" }
                .first { id ->
                    AttachmentCachePublication.stripeIndex(AttachmentCachePublication.attachmentKey(id, 0, 1uL)) ==
                        AttachmentCachePublication.stripeIndex(removedKey)
                }
        val keptKey = AttachmentCachePublication.attachmentKey(keptId, 0, 1uL)
        val keptFile = File(voice, playbackPlaintextFileName(keptId, 0, 1uL, "m4a"))
        val keptPermit = requireNotNull(AttachmentCachePublication.capturePermit(keptKey))
        val removedCopy = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))

        purgeMessagePlaybackPlaintext(root, setOf("abc"))

        assertFalse(removedCopy.exists())

        assertTrue(AttachmentCachePublication.publishWithPermit(keptKey, keptFile, byteArrayOf(1, 2, 3), keptPermit))
        assertTrue(keptFile.exists())
    }

    @Test
    fun anUnfilteredPurgeFencesEveryEarlierWriterButNotLaterOnes() {
        val key = AttachmentCachePublication.attachmentKey("def", 0, 1uL)
        val finalFile = File(video, playbackPlaintextFileName("def", 0, 1uL, "mp4"))
        val earlier = requireNotNull(AttachmentCachePublication.capturePermit(key))

        purgeAllPlaybackPlaintext(root)

        assertFalse(AttachmentCachePublication.publishWithPermit(key, finalFile, byteArrayOf(1, 2, 3), earlier))
        assertFalse(finalFile.exists())
        val later = requireNotNull(AttachmentCachePublication.capturePermit(key))
        assertTrue(AttachmentCachePublication.publishWithPermit(key, finalFile, byteArrayOf(1, 2, 3), later))
    }

    @Test
    fun anUnfilteredPurgeTakesEveryPlaybackCopyButNothingElse() {
        val first = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))
        val second = file(video, playbackPlaintextFileName("def", 0, 1uL, "mp4"))
        val composerTemp = file(video, "vidmeta-1.tmp")

        purgeAllPlaybackPlaintext(root)

        assertFalse(first.exists())
        assertFalse(second.exists())
        assertTrue(composerTemp.exists())
    }

    @Test
    fun anEmptyIdSetPurgesNothing() {
        val copy = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))

        assertEquals(emptySet<PlaybackPlaintextName>(), purgeMessagePlaybackPlaintext(root, emptySet()))
        assertTrue(copy.exists())
    }

    private fun file(
        directory: File,
        name: String,
    ): File = File(directory, name).apply { writeBytes(byteArrayOf(1)) }
}
