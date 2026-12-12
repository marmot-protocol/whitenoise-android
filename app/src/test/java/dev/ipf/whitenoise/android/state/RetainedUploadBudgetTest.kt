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

    private val immediate =
        RetainedUploadSpiller { attachments, done ->
            spillRequests++
            done(spillToStagedFiles(attachments, directory(), ROOMY, usableBytes = ROOMY))
        }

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
            states.put("c$conversation", upload(payload))
            assertTrue(
                "after conversation $conversation the process holds at most $PROCESS_MAX bytes in memory",
                states.inMemoryBytes((1..conversation).map { "c$it" }) <= PROCESS_MAX,
            )
        }
        assertEquals(listOf(0L, 0L, 0L, 40L, 40L), states.memoryBytesOf("c1", "c2", "c3", "c4", "c5"))
        (1..3).forEach { conversation ->
            assertArrayEquals(
                "a spilled send keeps every byte for its retry",
                bytes.getValue(conversation),
                states.sourceFile("c$conversation").file.readBytes(),
            )
        }
        assertTrue("spilling closes nothing", closed.isEmpty())
    }

    @Test
    fun conversationCapSpillsItsOwnLeastRecentlyUsedSendFirst() {
        val states = states(immediate)
        states.put("a", upload(payload(25, 1)), key = "old")
        states.put("a", upload(payload(25, 2)), key = "middle")
        states.uploadOrNull("a", "old")
        states.put("a", upload(payload(25, 3)), key = "new")
        assertEquals(25L, states.upload("a", "old").inMemoryByteCount)
        assertEquals("the least recently used send spills", 0L, states.upload("a", "middle").inMemoryByteCount)
        assertEquals(25L, states.upload("a", "new").inMemoryByteCount)
        assertEquals(50L, states.retainedMediaUploads(ACCOUNT, "a").residentBytes())
    }

    @Test
    fun aReaderOfTheSendsItemsIsNotifiedWhenTheyMoveIntoFiles() {
        val states = states(held)
        val oldest = upload(payload(40, 1))
        states.put("a", oldest)
        val reads = mutableSetOf<Any>()
        val shown = Snapshot.observe(readObserver = { reads += it }) { oldest.attachments }
        val applied = mutableListOf<Set<Any>>()
        val observer = Snapshot.registerApplyObserver { changed, _ -> applied += changed }
        try {
            states.put("b", upload(payload(40, 2)))
            states.put("c", upload(payload(40, 3)))
            answer(deferred.single())
            Snapshot.sendApplyNotifications()
        } finally {
            observer.dispose()
        }
        assertTrue("the send's items are snapshot state", reads.isNotEmpty())
        assertTrue("adopting the spill notifies whoever read them", applied.any { c -> reads.any(c::contains) })
        assertEquals(0L, oldest.inMemoryByteCount)
        assertTrue("the reader's old list is no longer the send's", shown !== oldest.attachments)
    }

    @Test
    fun inFlightAcceptedAndJustQueuedSendsAreNeverReleasedAndASettledIntakeHoldSpills() {
        val states = states(immediate)
        inFlight += key("uploading") to "send"
        states.put("uploading", upload(payload(40, 1)))
        var intakeReleases = 0
        val intakeBytes = payload(40, 2)
        states.put("intake", upload(intakeBytes).also { it.retainSource { intakeReleases++ } })
        states.put("accepted", upload(payload(40, 3)).also { it.acceptedPending = true })
        states.put("queued", upload(payload(40, 4)))
        assertEquals("only the settled send holding intake resources spills", 1, spillRequests)
        assertEquals(listOf(40L, 0L, 40L, 40L), states.memoryBytesOf(*ALL_FOUR))
        assertTrue("spilling keeps the intake hold", states.upload("intake").holdsSource)
        assertArrayEquals(intakeBytes, states.sourceFile("intake").file.readBytes())
        inFlight.clear()
        states.prune()
        assertEquals(
            "a settled send spills once its job ends and its slot is no longer the one just queued",
            listOf(0L, 0L, 40L, 40L),
            states.memoryBytesOf(*ALL_FOUR),
        )
        assertEquals(0, intakeReleases)
        assertTrue("spilling closes nothing", closed.isEmpty())
    }

    @Test
    fun settledSendsHoldingIntakeResourcesStayWithinTheCapsAndAreReleasedOnce() {
        val states = states(immediate)
        var releases = 0
        states.putThree { i -> upload(payload(40, i)).also { it.retainSource { releases++ } } }
        assertTrue("the process cap holds", states.inMemoryBytes(listOf("a", "b", "c")) <= PROCESS_MAX)
        assertEquals(listOf(0L, 40L, 40L), states.memoryBytesOf("a", "b", "c"))
        val spilled = states.sourceFile("a")
        assertEquals("spilling releases no intake hold", 0, releases)
        states.clearAll()
        assertEquals("the wipe releases each hold once", 3, releases)
        assertEquals("and the spilled file once", listOf(spilled), closed)
        assertFalse(spilled.file.exists())
    }

    @Test
    fun capturedRepliesHoldingIntakeResourcesAreEvictedWithinTheProcessCapAndReleasedOnce() {
        val states = states(immediate)
        var releases = 0
        states.putThree { i -> reply(payload(40, i)).also { it.retainSource { releases++ } } }
        assertEquals("a captured reply cannot move into a file", 0, spillRequests)
        assertTrue("the process cap holds", states.inMemoryBytes(listOf("b", "c")) <= PROCESS_MAX)
        assertNull("the oldest reply is evicted", states.uploadOrNull("a"))
        assertEquals(listOf(40L, 40L), states.memoryBytesOf("b", "c"))
        assertEquals("eviction releases its intake hold once", 1, releases)
        states.clearAll()
        assertEquals("the wipe releases each remaining hold once", 3, releases)
    }

    @Test
    fun withoutASpillerASendHoldingIntakeResourcesIsEvictedAndReleasedOnce() {
        val states = states(spiller = null)
        var releases = 0
        states.putThree { i -> upload(payload(40, i)).also { it.retainSource { releases++ } } }
        assertNull(states.uploadOrNull("a"))
        assertEquals(listOf(40L, 40L), states.memoryBytesOf("b", "c"))
        assertEquals(1, releases)
    }

    @Test
    fun repeatedFailuresInOneChatKeepTheirSpilledFilesWithinTheDiskCeiling() {
        val states = states(immediate, spilledMaxBytes = 80)
        (1..5).forEachIndexed { index, n -> states.put("a", upload(payload(40, index)), key = "send$n") }
        val retained = states.retainedMediaUploads(ACCOUNT, "a").entriesSnapshot().toMap()
        assertEquals("the two oldest sends spill until the files reach the ceiling", 2, spillRequests)
        assertEquals(2, stagedFiles().size)
        assertEquals(listOf(0L, 0L), listOf("send1", "send2").map { checkNotNull(retained[it]).inMemoryByteCount })
        assertEquals("past the ceiling, overflow is evicted as before", setOf("send1", "send2", "send5"), retained.keys)
        assertEquals(40L, checkNotNull(retained["send5"]).inMemoryByteCount)
        states.retainedMediaUploads(ACCOUNT, "a").remove("send1")
        states.put("a", upload(payload(40, 6)), key = "send6")
        assertEquals("a released snapshot makes room for the next spill", 3, spillRequests)
        assertEquals(2, stagedFiles().size)
    }

    @Test
    fun aRefusedSpillLetsAnotherSendMakeUpTheBytes() {
        states(held).apply { putThree() }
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
        states.put("a", mixed)
        states.put("b", upload(payload(40, 2)))
        states.put("c", upload(payload(40, 3)))
        assertNull("the oldest send is evicted as before", states.uploadOrNull("a"))
        assertEquals(listOf(staged), closed)
        assertFalse(staged.file.exists())
        states.prune()
        states.clearAll()
        assertEquals("an evicted send's files are never closed again", listOf(staged), closed)
    }

    @Test
    fun aFailedSpillFallsBackToEvictionAndLeavesNoFile() {
        val states = states(held).apply { putThree() }
        assertEquals("one spill per overflowing send", 1, spillRequests)
        val firstSpill = deferred.single().first.single()
        assertArrayEquals(
            "the oldest send spills first and keeps its bytes while its spill runs",
            payload(40, 1),
            firstSpill.inMemoryBytes,
        )
        while (deferred.isNotEmpty()) deferred.removeAt(0).second(null)
        assertEquals("every other send is tried before anything is evicted", 3, spillRequests)
        assertNull("the oldest send is evicted", states.uploadOrNull("a"))
        assertEquals(listOf(40L, 40L), states.memoryBytesOf("b", "c"))
        assertTrue(stagedFiles().isEmpty())
    }

    @Test
    fun spillFinishingAfterTheSendStartedUploadingOrLeftIsClosedNotAdopted() {
        val states = states(held)
        val original = payload(40, 1)
        states.put("a", upload(original))
        states.put("b", upload(payload(40, 2)))
        states.put("b", upload(payload(20, 3)), key = "other")
        states.put("c", upload(payload(60, 4)))
        assertEquals(2, deferred.size)
        inFlight += key("a") to "send"
        val raced = answer(deferred[0])
        states.retainedMediaUploads(ACCOUNT, "b").remove("send")
        val removed = answer(deferred[1])
        val retained = states.upload("a").attachments.single()
        assertArrayEquals("an uploading send keeps the bytes it started with", original, retained.inMemoryBytes)
        assertEquals(raced + removed, closed)
        assertTrue((raced + removed).none { it.file.exists() })
    }

    @Test
    fun stagedFilesAreReleasedOnceOnConversationEvictionAndOnAccountWipe() {
        maxRetained = 2
        val states = states(immediate)
        states.put("a", upload(payload(70, 1)))
        states.put("b", upload(payload(70, 2)))
        val first = states.sourceFile("a")
        assertTrue(first.file.exists())
        states.promote(ACCOUNT, "b")
        states.projectedMessageIds(ACCOUNT, "c")
        assertEquals("conversation eviction releases the spilled file once", listOf(first), closed)
        assertFalse(first.file.exists())
        states.put("c", upload(payload(70, 3)))
        val second = states.sourceFile("b")
        states.clearAll()
        states.prune()
        states.clearAll()
        assertEquals("the account wipe releases each spilled file once", listOf(first, second), closed)
        assertFalse(second.file.exists())
        assertTrue("nothing is left in the staging directory", stagedFiles().isEmpty())
    }

    @Test
    fun spillFinishingAfterTheAccountWipeIsClosed() {
        val states = states(held).apply { putThree() }
        states.clearAll()
        assertEquals(answer(deferred.single()), closed)
        assertTrue(stagedFiles().isEmpty())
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
        assertTrue(stagedFiles().isEmpty())
    }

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

    private fun RetainedConversationStates.putThree() = putThree { upload(payload(40, it + 1)) }

    private fun RetainedConversationStates.putThree(make: (Int) -> RetainedMediaUpload) {
        listOf("a", "b", "c").forEachIndexed { index, c -> put(c, make(index)) }
    }

    private fun RetainedConversationStates.put(
        conversation: String,
        upload: RetainedMediaUpload,
        key: String = "send",
    ) = retainedMediaUploads(ACCOUNT, conversation).put(key, upload)

    private fun RetainedConversationStates.uploadOrNull(
        conversation: String,
        key: String = "send",
    ): RetainedMediaUpload? = retainedMediaUploads(ACCOUNT, conversation).get(key)

    private fun RetainedConversationStates.upload(
        conversation: String,
        key: String = "send",
    ): RetainedMediaUpload = checkNotNull(uploadOrNull(conversation, key))

    private fun RetainedConversationStates.sourceFile(
        conversation: String,
        key: String = "send",
    ): StagedUploadSource = checkNotNull(upload(conversation, key).attachments.single().sourceFile)

    private fun RetainedConversationStates.memoryBytesOf(vararg chats: String): List<Long> {
        val sizes = chats.map { upload(it).inMemoryByteCount }
        return sizes
    }

    private fun RetainedConversationStates.inMemoryBytes(conversations: List<String>): Long =
        conversations.sumOf { c ->
            retainedMediaUploads(ACCOUNT, c).entriesSnapshot().sumOf { it.second.inMemoryByteCount }
        }

    private fun directory() = File(temporary.root, "upload-sources")

    private fun stagedFiles() = directory().listFiles().orEmpty()

    private fun stagedSource(bytes: ByteArray): StagedUploadSource {
        val file = temporary.newFile().apply { writeBytes(bytes) }
        return StagedUploadSource(file, bytes.size.toLong())
    }

    private companion object {
        const val ACCOUNT = "account"
        const val PROCESS_MAX = 100L
        const val CONVERSATION_MAX = 60L
        const val ROOMY = 1L shl 40
        val ALL_FOUR = arrayOf("uploading", "intake", "accepted", "queued")

        fun key(conversation: String) = RetainedConversationStates.key(ACCOUNT, conversation)

        fun payload(
            size: Int,
            seed: Int,
        ) = ByteArray(size) { (it * 31 + seed).toByte() }

        fun upload(bytes: ByteArray): RetainedMediaUpload {
            val photo = PendingAttachment(bytes, "image/jpeg", "photo.jpg")
            return RetainedMediaUpload(listOf(photo), caption = null)
        }

        fun reply(bytes: ByteArray) =
            RetainedMediaUpload(
                listOf(PendingAttachment(bytes, "application/pdf", "notes.pdf")),
                caption = null,
                replyRevision = allocateMediaSendNativeStub(),
            )
    }
}

private typealias SpillRequest = Pair<List<PendingAttachment>, (List<PendingAttachment>?) -> Unit>
