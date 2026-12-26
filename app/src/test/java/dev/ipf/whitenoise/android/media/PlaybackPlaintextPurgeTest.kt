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

    /** Names, with and without a ciphertext hash, parse back from the writer format. */
    @Test
    fun namesRoundTripThroughTheSharedWriterFormat() {
        val name = playbackPlaintextFileName("ab12", 3, 7uL, "m4a")

        assertEquals("ab12-3-7.v2.m4a", name)
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL), parsePlaybackPlaintextName(name))
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL), parsePlaybackPlaintextName("$name.cache-4--1234.tmp"))
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL), parsePlaybackPlaintextName("$name.cache-4-1234.tmp"))
        val hashed = playbackPlaintextFileName("ab12", 3, 7uL, "m4a", HASH_A.uppercase())
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL, HASH_A), parsePlaybackPlaintextName(hashed))
        val hashedTemp = "$hashed.cache-4--9.tmp"
        assertEquals(PlaybackPlaintextName("ab12", 3, 7uL, HASH_A), parsePlaybackPlaintextName(hashedTemp))
        val malformed = playbackPlaintextFileName("ab12", 3, 7uL, "m4a", "zz")
        assertEquals("a malformed hash is left out of the name", name, malformed)
        assertNull(parsePlaybackPlaintextName("vidmeta-123.tmp"))
        assertNull(parsePlaybackPlaintextName("ab12-x-7.m4a"))
    }

    /** Upgrading the player must not strand unverified plaintext or partial publications after deletion. */
    @Test
    fun purgeStillRecognizesUnversionedCopiesAndTheirTemporaryFiles() {
        val oldVoice = file(voice, "abc-0-1.m4a")
        val oldVideo = file(video, "def-3-2-$HASH_A.mp4.cache-4--9.tmp")
        purgeMessagePlaybackPlaintext(root, setOf("abc"), setOf(HASH_A))
        assertFalse(oldVoice.exists())
        assertFalse(oldVideo.exists())
    }

    /** A purge deletes exactly the named messages' copies in both directories. */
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

    /** A held copy is deleted when its last hold is released. */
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

    /** A held copy of an unpurged message survives its release. */
    @Test
    fun anUnpurgedHeldCopySurvivesItsRelease() {
        val copy = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))
        holdCacheFileInUse(copy)
        purgeMessagePlaybackPlaintext(root, setOf("other"))
        releaseCacheFileInUse(copy)

        assertTrue(copy.exists())
    }

    /** A purge rejects a publication that already has a temp file. */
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

    /** A purge rejects a publication still loading, before any temp file exists. */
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

    /** A purge leaves other messages' permits on the same stripe valid. */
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

    /** A hash purge rejects a loading writer of that attachment only. */
    @Test
    fun aHashPurgeFencesAWriterWithNoFileYetAndKeepsOtherAttachments() {
        val key = AttachmentCachePublication.attachmentKey("def", 0, 1uL)
        val finalFile = File(video, playbackPlaintextFileName("def", 0, 1uL, "mp4", HASH_A))
        val earlier = requireNotNull(AttachmentCachePublication.capturePermit(key, HASH_A))
        val otherKey = AttachmentCachePublication.attachmentKey("ghi", 0, 1uL)
        val otherFile = File(video, playbackPlaintextFileName("ghi", 0, 1uL, "mp4", HASH_B))
        val otherPermit = requireNotNull(AttachmentCachePublication.capturePermit(otherKey, HASH_B))

        purgeMessagePlaybackPlaintext(root, emptySet(), setOf(HASH_A.uppercase()))

        assertFalse(AttachmentCachePublication.publishWithPermit(key, finalFile, byteArrayOf(1, 2, 3), earlier))
        assertFalse(finalFile.exists())
        assertTrue(AttachmentCachePublication.publishWithPermit(otherKey, otherFile, byteArrayOf(1), otherPermit))
        val later = requireNotNull(AttachmentCachePublication.capturePermit(key, HASH_A))
        assertTrue(AttachmentCachePublication.publishWithPermit(key, finalFile, byteArrayOf(1, 2, 3), later))
    }

    /** A hash purge deletes that attachment's copy without knowing its message. */
    @Test
    fun aHashPurgeDeletesOnlyThatAttachmentsCopyWhateverItsMessage() {
        val expired = file(voice, playbackPlaintextFileName("unloaded", 0, 1uL, "m4a", HASH_A))
        val expiredTemp = file(voice, playbackPlaintextFileName("unloaded", 0, 1uL, "m4a", HASH_A) + ".cache-1-2.tmp")
        val kept = file(voice, playbackPlaintextFileName("playing", 0, 1uL, "m4a", HASH_B))
        val otherChat = file(video, playbackPlaintextFileName("elsewhere", 0, 1uL, "mp4", HASH_B))
        val legacy = file(video, playbackPlaintextFileName("legacy", 0, 1uL, "mp4"))

        val purged = purgeMessagePlaybackPlaintext(root, emptySet(), setOf(HASH_A))

        assertEquals(
            setOf(
                PlaybackPlaintextName("unloaded", 0, 1uL, HASH_A),
            ),
            purged,
        )
        assertFalse(expired.exists())
        assertFalse(expiredTemp.exists())
        assertTrue("another attachment's copy stays", kept.exists())
        assertTrue("a copy in another chat stays", otherChat.exists())
        assertTrue("a copy of an unrelated message stays", legacy.exists())
    }

    /** A hash made only of decimal digits is read as the hash, so both kinds of purge still find the copy. */
    @Test
    fun aDecimalOnlyHashParsesAsTheHash() {
        val decimalHash = "1".repeat(64)
        val name = playbackPlaintextFileName("abc", 0, 1uL, "m4a", decimalHash)

        assertEquals(PlaybackPlaintextName("abc", 0, 1uL, decimalHash), parsePlaybackPlaintextName(name))
        assertEquals(
            PlaybackPlaintextName("abc", 0, 1uL, decimalHash),
            parsePlaybackPlaintextName("$name.cache-3--7.tmp"),
        )
        val byHash = file(voice, name)
        val byId = file(video, playbackPlaintextFileName("def", 2, 9uL, "mp4", decimalHash.replace('1', '2')))

        purgeMessagePlaybackPlaintext(root, emptySet(), setOf(decimalHash))
        purgeMessagePlaybackPlaintext(root, setOf("def"))

        assertFalse("a hash purge finds the copy", byHash.exists())
        assertFalse("a message purge finds the copy", byId.exists())
    }

    /** A purge with no ids and no hashes deletes nothing. */
    @Test
    fun anEmptyRequestPurgesNothing() {
        val copy = file(voice, playbackPlaintextFileName("abc", 0, 1uL, "m4a"))

        assertEquals(emptySet<PlaybackPlaintextName>(), purgeMessagePlaybackPlaintext(root, emptySet(), emptySet()))
        assertTrue(copy.exists())
    }

    /** Ephemeral copies with randomized metadata-free filenames are purged by message id and ciphertext hash. */
    @Test
    fun purgeDeletesTrackedEphemeralCopiesByMessageIdAndCiphertextHash() {
        val voiceSlot = EphemeralPlaybackSlot(root, MediaCacheDirs.VOICE, "msg-a", 0, 1uL, HASH_A)
        val videoSlot = EphemeralPlaybackSlot(root, MediaCacheDirs.VIDEO, "msg-b", 1, 2uL, HASH_B)
        val keptSlot = EphemeralPlaybackSlot(root, MediaCacheDirs.VOICE, "msg-c", 0, 1uL)
        val voiceEntry = EphemeralPlaybackStore.beginPublication(voiceSlot).also { it.file.writeBytes(byteArrayOf(1)) }
        val videoEntry = EphemeralPlaybackStore.beginPublication(videoSlot).also { it.file.writeBytes(byteArrayOf(2)) }
        val keptEntry = EphemeralPlaybackStore.beginPublication(keptSlot).also { it.file.writeBytes(byteArrayOf(3)) }
        assertTrue(EphemeralPlaybackStore.commitPublication(voiceEntry))
        assertTrue(EphemeralPlaybackStore.commitPublication(videoEntry))
        assertTrue(EphemeralPlaybackStore.commitPublication(keptEntry))
        assertTrue(isEphemeralPlaybackFileName(voiceEntry.file.name))
        assertFalse("msg-a" in voiceEntry.file.name)
        assertFalse(HASH_A in voiceEntry.file.name)

        val purged = purgeMessagePlaybackPlaintext(root, setOf("MSG-A"), setOf(HASH_B.uppercase()))

        assertFalse(voiceEntry.file.exists())
        assertFalse(videoEntry.file.exists())
        assertTrue(keptEntry.file.exists())
        assertEquals(
            setOf(
                PlaybackPlaintextName("msg-a", 0, 1uL, HASH_A),
                PlaybackPlaintextName("msg-b", 1, 2uL, HASH_B),
            ),
            purged,
        )
        EphemeralPlaybackStore.forgetUnder(root)
    }

    /** A removed file stays marked as removed until it is gone, and its queued deletion runs only once. */
    @Test
    fun aReleasedFileStaysRetiredUntilItsQueuedDeletionRuns() {
        val queued = mutableListOf<Runnable>()
        AttachmentPlaintextCache.purgeOnReleaseExecutor = Executor(queued::add)
        val removed = file(voice, "removed.m4a")
        AttachmentPlaintextCache.protectPublicationFile(removed)
        AttachmentPlaintextCache.deleteNowOrOnRelease(removed)
        AttachmentPlaintextCache.unprotectPublicationFile(removed)
        val unheld = file(voice, "unheld.m4a")
        scheduleDeleteCacheFileNowOrOnRelease(unheld)

        listOf(removed, unheld).forEach {
            assertTrue(it.exists())
            assertTrue(AttachmentPlaintextCache.isRetired(it))
        }
        queued.forEach(Runnable::run)
        listOf(removed, unheld).forEach {
            assertFalse(it.exists())
            assertFalse(AttachmentPlaintextCache.isRetired(it))
        }

        removed.writeBytes(byteArrayOf(2))
        queued.forEach(Runnable::run)
        assertTrue("a settled deletion must not remove a new file", removed.exists())
    }

    private companion object {
        val HASH_A = "aa".repeat(32)
        val HASH_B = "bb".repeat(32)
    }

    private fun file(
        directory: File,
        name: String,
    ): File = File(directory, name).apply { writeBytes(byteArrayOf(1)) }
}
