package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The retained-upload budget: one process-wide bound shared by every retained conversation, kept by moving the least
 * recently used settled sends into private files, never by touching a send a job or MDK still owns.
 */
class RetainedUploadBudgetTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val inFlight = mutableSetOf<Pair<String, String>>()
    private val closed = mutableListOf<StagedUploadSource>()
    private val deferred = mutableListOf<SpillRequest>()
    private var spillRequests = 0
    private var maxRetained = 8

    /** Spills at once into the temporary folder, like the app's spiller without the IO hop. */
    private val immediate =
        RetainedUploadSpiller { attachments, done ->
            spillRequests++
            done(spillToStagedFiles(attachments, directory(), ROOMY, usableBytes = ROOMY))
        }

    /** Holds each spill until the test answers it. */
    private val held =
        RetainedUploadSpiller { attachments, done ->
            spillRequests++
            deferred += attachments to done
        }

    @Test
    fun processBoundHoldsAcrossConversationsBySpillingTheOldestConversationFirst() {
        val states = states(immediate)
        val bytes = (1..5).associateWith { conversation -> payload(40, conversation) }

        bytes.forEach { (conversation, payload) ->
            states.put("c$conversation", "send", upload(payload))
            assertTrue(
                "after conversation $conversation the process holds at most $PROCESS_MAX bytes in memory",
                states.inMemoryBytes((1..conversation).map { "c$it" }) <= PROCESS_MAX,
            )
        }

        assertEquals(
            listOf(0L, 0L, 0L, 40L, 40L),
            (1..5).map { states.upload("c$it", "send").inMemoryByteCount },
        )
        (1..3).forEach { conversation ->
            val spilled = states.upload("c$conversation", "send").attachments.single()
            assertArrayEquals(
                "a spilled send keeps every byte for its retry",
                bytes.getValue(conversation),
                checkNotNull(spilled.sourceFile).file.readBytes(),
            )
        }
        assertTrue("spilling closes nothing", closed.isEmpty())
    }

    @Test
    fun conversationCapSpillsItsOwnLeastRecentlyUsedSendFirst() {
        val states = states(immediate)
        states.put("a", "old", upload(payload(25, 1)))
        states.put("a", "middle", upload(payload(25, 2)))
        states.retainedMediaUploads(ACCOUNT, "a").get("old")
        states.put("a", "new", upload(payload(25, 3)))

        assertEquals(25L, states.upload("a", "old").inMemoryByteCount)
        assertEquals("the least recently used send spills", 0L, states.upload("a", "middle").inMemoryByteCount)
        assertEquals(25L, states.upload("a", "new").inMemoryByteCount)
        assertEquals(50L, states.retainedMediaUploads(ACCOUNT, "a").residentBytes())
    }

    @Test
    fun aReaderOfTheSendsItemsIsNotifiedWhenTheyMoveIntoFiles() {
        val states = states(held)
        val oldest = upload(payload(40, 1))
        states.put("a", "send", oldest)
        val reads = mutableSetOf<Any>()
        val shown = Snapshot.observe(readObserver = { reads += it }) { oldest.attachments }
        val applied = mutableListOf<Set<Any>>()
        val observer = Snapshot.registerApplyObserver { changed, _ -> applied += changed }
        try {
            states.put("b", "send", upload(payload(40, 2)))
            states.put("c", "send", upload(payload(40, 3)))
            answer(deferred.single())
            Snapshot.sendApplyNotifications()
        } finally {
            observer.dispose()
        }

        assertTrue("the send's items are snapshot state", reads.isNotEmpty())
        val notified = applied.any { changed -> reads.any(changed::contains) }
        assertTrue("adopting the spill notifies whoever read them", notified)
        assertEquals(0L, oldest.inMemoryByteCount)
        assertTrue("the reader's old list is no longer the send's", shown !== oldest.attachments)
    }

    @Test
    fun inFlightAcceptedAndJustQueuedSendsAreNeverReleasedAndASettledIntakeHoldSpills() {
        val states = states(immediate)
        inFlight += key("uploading") to "send"
        states.put("uploading", "send", upload(payload(40, 1)))
        var intakeReleases = 0
        val intakeBytes = payload(40, 2)
        states.put("intake", "send", upload(intakeBytes).also { it.retainSource { intakeReleases++ } })
        states.put("accepted", "send", upload(payload(40, 3)).also { it.acceptedPending = true })
        states.put("queued", "send", upload(payload(40, 4)))

        assertEquals("only the settled send holding intake resources spills", 1, spillRequests)
        assertEquals(
            listOf(40L, 0L, 40L, 40L),
            ALL_FOUR.map { states.upload(it, "send").inMemoryByteCount },
        )
        val intake = states.upload("intake", "send")
        assertTrue("spilling keeps the intake hold", intake.holdsSource)
        assertArrayEquals(intakeBytes, checkNotNull(intake.attachments.single().sourceFile).file.readBytes())

        inFlight.clear()
        states.prune()

        assertEquals(
            "a settled send spills once its job ends and its slot is no longer the one just queued",
            listOf(0L, 0L, 40L, 40L),
            ALL_FOUR.map { states.upload(it, "send").inMemoryByteCount },
        )
        assertEquals(0, intakeReleases)
        assertTrue("spilling closes nothing", closed.isEmpty())
    }

    @Test
    fun settledSendsHoldingIntakeResourcesStayWithinTheCapsAndAreReleasedOnce() {
        val states = states(immediate)
        var releases = 0
        listOf("a", "b", "c").forEachIndexed { index, conversation ->
            states.put(conversation, "send", upload(payload(40, index)).also { it.retainSource { releases++ } })
        }

        assertTrue("the process cap holds", states.inMemoryBytes(listOf("a", "b", "c")) <= PROCESS_MAX)
        assertEquals(listOf(0L, 40L, 40L), listOf("a", "b", "c").map { states.upload(it, "send").inMemoryByteCount })
        val spilled =
            checkNotNull(
                states
                    .upload("a", "send")
                    .attachments
                    .single()
                    .sourceFile,
            )
        assertEquals("spilling releases no intake hold", 0, releases)

        states.clearAllExcept(emptySet())

        assertEquals("the wipe releases each hold once", 3, releases)
        assertEquals("and the spilled file once", listOf(spilled), closed)
        assertFalse(spilled.file.exists())
    }

    @Test
    fun capturedRepliesHoldingIntakeResourcesAreEvictedWithinTheProcessCapAndReleasedOnce() {
        val states = states(immediate)
        var releases = 0
        listOf("a", "b", "c").forEachIndexed { index, conversation ->
            states.put(conversation, "send", reply(payload(40, index)).also { it.retainSource { releases++ } })
        }

        assertEquals("a captured reply cannot move into a file", 0, spillRequests)
        assertTrue("the process cap holds", states.inMemoryBytes(listOf("b", "c")) <= PROCESS_MAX)
        assertNull("the oldest reply is evicted", states.retainedMediaUploads(ACCOUNT, "a").get("send"))
        assertEquals(listOf(40L, 40L), listOf("b", "c").map { states.upload(it, "send").inMemoryByteCount })
        assertEquals("eviction releases its intake hold once", 1, releases)

        states.clearAllExcept(emptySet())

        assertEquals("the wipe releases each remaining hold once", 3, releases)
    }

    @Test
    fun withoutASpillerASendHoldingIntakeResourcesIsEvictedAndReleasedOnce() {
        val states = states(spiller = null)
        var releases = 0
        listOf("a", "b", "c").forEachIndexed { index, conversation ->
            states.put(conversation, "send", upload(payload(40, index)).also { it.retainSource { releases++ } })
        }

        assertNull(states.retainedMediaUploads(ACCOUNT, "a").get("send"))
        assertEquals(listOf(40L, 40L), listOf("b", "c").map { states.upload(it, "send").inMemoryByteCount })
        assertEquals(1, releases)
    }

    @Test
    fun repeatedFailuresInOneChatKeepTheirSpilledFilesWithinTheDiskCeiling() {
        val states = states(immediate, spilledMaxBytes = 80)
        val sends = (1..5).map { "send$it" }
        sends.forEachIndexed { index, send -> states.put("a", send, upload(payload(40, index))) }

        val retained = states.retainedMediaUploads(ACCOUNT, "a").entriesSnapshot().toMap()
        assertEquals("the two oldest sends spill until the files reach the ceiling", 2, spillRequests)
        assertEquals(2, directory().listFiles().orEmpty().size)
        assertEquals(listOf(0L, 0L), listOf("send1", "send2").map { checkNotNull(retained[it]).inMemoryByteCount })
        assertEquals("past the ceiling, overflow is evicted as before", setOf("send1", "send2", "send5"), retained.keys)
        assertEquals(40L, checkNotNull(retained["send5"]).inMemoryByteCount)

        states.retainedMediaUploads(ACCOUNT, "a").remove("send1")
        states.put("a", "send6", upload(payload(40, 6)))

        assertEquals("a released snapshot makes room for the next spill", 3, spillRequests)
        assertEquals(2, directory().listFiles().orEmpty().size)
    }

    @Test
    fun aRefusedSpillLetsAnotherSendMakeUpTheBytes() {
        val states = states(held)
        states.put("a", "send", upload(payload(40, 1)))
        states.put("b", "send", upload(payload(40, 2)))
        states.put("c", "send", upload(payload(40, 3)))
        assertEquals(1, deferred.size)

        inFlight += key("a") to "send"
        val refused = answer(deferred.single())

        assertEquals("the refused snapshots are closed", refused, closed)
        assertEquals("the next settled send spills in its place", 2, spillRequests)
        assertArrayEquals(
            payload(40, 2),
            deferred
                .last()
                .first
                .single()
                .inMemoryBytes,
        )
    }

    @Test
    fun withoutASpillerTheOldestSettledSendIsEvictedAndReleasedOnce() {
        val states = states(spiller = null)
        val staged = stagedSource(payload(3, 9))
        val mixed =
            RetainedMediaUpload(
                listOf(
                    PendingAttachment(payload(40, 1), "image/jpeg", "a.jpg"),
                    PendingAttachment(ByteArray(0), "video/mp4", "b.mp4", sourceFile = staged),
                ),
                caption = null,
            )
        states.put("a", "send", mixed)
        states.put("b", "send", upload(payload(40, 2)))
        states.put("c", "send", upload(payload(40, 3)))

        assertNull("the oldest send is evicted as before", states.retainedMediaUploads(ACCOUNT, "a").get("send"))
        assertEquals(listOf(staged), closed)
        assertFalse(staged.file.exists())

        states.prune()
        states.clearAllExcept(emptySet())
        assertEquals("an evicted send's files are never closed again", listOf(staged), closed)
    }

    @Test
    fun aFailedSpillFallsBackToEvictionAndLeavesNoFile() {
        val states = states(held)
        states.put("a", "send", upload(payload(40, 1)))
        states.put("b", "send", upload(payload(40, 2)))
        states.put("c", "send", upload(payload(40, 3)))
        assertEquals("one spill per overflowing send", 1, spillRequests)
        // Read from the held request: a lookup through the states would make conversation a the most recent.
        assertArrayEquals(
            "the oldest send spills first and keeps its bytes while its spill runs",
            payload(40, 1),
            deferred
                .single()
                .first
                .single()
                .inMemoryBytes,
        )

        while (deferred.isNotEmpty()) deferred.removeAt(0).second(null)

        assertEquals("every other send is tried before anything is evicted", 3, spillRequests)
        assertNull("the oldest send is evicted", states.retainedMediaUploads(ACCOUNT, "a").get("send"))
        assertEquals(listOf(40L, 40L), listOf("b", "c").map { states.upload(it, "send").inMemoryByteCount })
        assertTrue(directory().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun spillFinishingAfterTheSendStartedUploadingOrLeftIsClosedNotAdopted() {
        val states = states(held)
        val original = payload(40, 1)
        states.put("a", "send", upload(original))
        states.put("b", "send", upload(payload(40, 2)))
        states.put("b", "other", upload(payload(20, 3)))
        states.put("c", "send", upload(payload(60, 4)))
        assertEquals(2, deferred.size)

        inFlight += key("a") to "send"
        val raced = answer(deferred[0])
        states.retainedMediaUploads(ACCOUNT, "b").remove("send")
        val removed = answer(deferred[1])

        assertArrayEquals(
            "an uploading send keeps the bytes it started with",
            original,
            states
                .upload("a", "send")
                .attachments
                .single()
                .inMemoryBytes,
        )
        assertEquals(raced + removed, closed)
        assertTrue((raced + removed).none { it.file.exists() })
    }

    @Test
    fun stagedFilesAreReleasedOnceOnConversationEvictionAndOnAccountWipe() {
        maxRetained = 2
        val states = states(immediate)
        states.put("a", "send", upload(payload(70, 1)))
        states.put("b", "send", upload(payload(70, 2)))
        val first =
            checkNotNull(
                states
                    .upload("a", "send")
                    .attachments
                    .single()
                    .sourceFile,
            )
        assertTrue(first.file.exists())
        states.promote(ACCOUNT, "b")

        states.projectedMessageIds(ACCOUNT, "c")

        assertEquals("conversation eviction releases the spilled file once", listOf(first), closed)
        assertFalse(first.file.exists())

        states.put("c", "send", upload(payload(70, 3)))
        val second =
            checkNotNull(
                states
                    .upload("b", "send")
                    .attachments
                    .single()
                    .sourceFile,
            )
        states.clearAllExcept(emptySet())
        states.prune()
        states.clearAllExcept(emptySet())

        assertEquals("the account wipe releases each spilled file once", listOf(first, second), closed)
        assertFalse(second.file.exists())
        assertTrue("nothing is left in the staging directory", directory().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun spillFinishingAfterTheAccountWipeIsClosed() {
        val states = states(held)
        states.put("a", "send", upload(payload(40, 1)))
        states.put("b", "send", upload(payload(40, 2)))
        states.put("c", "send", upload(payload(40, 3)))

        states.clearAllExcept(emptySet())
        val late = answer(deferred.single())

        assertEquals(late, closed)
        assertTrue(directory().listFiles().orEmpty().isEmpty())
    }

    @Test
    fun spillWritesIdenticalBytesAndLeavesFileBackedItemsAlone() {
        val staged = stagedSource(payload(5, 7))
        val original = payload(64, 3)
        val attachments =
            listOf(
                PendingAttachment(original, "image/jpeg", "a.jpg", nativeDraftAttachmentId = "draft-a"),
                PendingAttachment(ByteArray(0), "video/mp4", "b.mp4", sourceFile = staged),
            )

        val spilled = checkNotNull(spillToStagedFiles(attachments, directory(), ROOMY, usableBytes = ROOMY))

        assertArrayEquals(original, checkNotNull(spilled[0].sourceFile).file.readBytes())
        assertNull(spilled[0].inMemoryBytes)
        assertEquals(
            "the draft's body is remembered for admission",
            original.size.toLong(),
            spilled[0].nativeDraftBody?.byteCount,
        )
        assertSame(attachments[1], spilled[1])
    }

    @Test
    fun spillThatDoesNotFitWritesNothing() {
        val attachments = listOf(PendingAttachment(payload(64, 3), "image/jpeg", "a.jpg"))

        assertNull(spillToStagedFiles(attachments, directory(), batchCiphertextBytes = 8L, usableBytes = ROOMY))
        assertNull(spillToStagedFiles(attachments, directory(), ROOMY, usableBytes = 0L))
        assertTrue(directory().listFiles().orEmpty().isEmpty())
    }

    /** Answers a held spill with real snapshots and returns the snapshots it wrote. */
    private fun answer(request: SpillRequest): List<StagedUploadSource> {
        val spilled = checkNotNull(spillToStagedFiles(request.first, directory(), ROOMY, usableBytes = ROOMY))
        request.second(spilled)
        return spilled.mapNotNull { it.sourceFile }
    }

    private fun states(
        spiller: RetainedUploadSpiller?,
        spilledMaxBytes: Long = RETAINED_UPLOADS_SPILLED_MAX_BYTES,
    ) = RetainedConversationStates(
        maxRetained = maxRetained,
        isProtected = { false },
        activeConversationKey = { null },
        closeStagedUploadSource = { source ->
            closed += source
            source.close()
        },
        uploadLimits =
            RetainedUploadLimits(
                processMaxBytes = PROCESS_MAX,
                conversationMaxBytes = CONVERSATION_MAX,
                isInFlight = { conversation, upload -> (conversation to upload) in inFlight },
                spiller = spiller,
                spilledMaxBytes = spilledMaxBytes,
            ),
    )

    private fun RetainedConversationStates.put(
        conversation: String,
        key: String,
        upload: RetainedMediaUpload,
    ) {
        retainedMediaUploads(ACCOUNT, conversation).put(key, upload)
    }

    private fun RetainedConversationStates.upload(
        conversation: String,
        key: String,
    ): RetainedMediaUpload = checkNotNull(retainedMediaUploads(ACCOUNT, conversation).get(key))

    private fun RetainedConversationStates.inMemoryBytes(conversations: List<String>): Long =
        conversations.sumOf { conversation ->
            retainedMediaUploads(ACCOUNT, conversation).entriesSnapshot().sumOf { it.second.inMemoryByteCount }
        }

    private fun directory() = File(temporary.root, "upload-sources")

    private fun stagedSource(bytes: ByteArray): StagedUploadSource {
        val file = temporary.newFile().apply { writeBytes(bytes) }
        return StagedUploadSource(file, bytes.size.toLong())
    }

    private companion object {
        const val ACCOUNT = "account"
        const val PROCESS_MAX = 100L
        const val CONVERSATION_MAX = 60L
        const val ROOMY = 1L shl 40
        val ALL_FOUR = listOf("uploading", "intake", "accepted", "queued")

        fun key(conversation: String) = RetainedConversationStates.key(ACCOUNT, conversation)

        fun payload(
            size: Int,
            seed: Int,
        ) = ByteArray(size) { (it * 31 + seed).toByte() }

        fun upload(bytes: ByteArray): RetainedMediaUpload {
            val photo = PendingAttachment(bytes, "image/jpeg", "photo.jpg")
            return RetainedMediaUpload(listOf(photo), caption = null)
        }

        /** A captured reply: its Retry admits through the native reply draft, so it never moves into a file. */
        fun reply(bytes: ByteArray): RetainedMediaUpload {
            val document = PendingAttachment(bytes, "application/pdf", "notes.pdf")
            return RetainedMediaUpload(listOf(document), caption = null, replyRevision = nativeStub())
        }

        /** Allocates a native handle without its constructor, so a reply revision can be built in a JVM test. */
        inline fun <reified T> nativeStub(): T {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
        }
    }
}

private typealias SpillRequest = Pair<List<PendingAttachment>, (List<PendingAttachment>?) -> Unit>
