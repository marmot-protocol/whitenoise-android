package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The collection journal holds bounded metadata only, scoped and expiring as #2576 requires. */
class AttachmentCollectionJournalTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var now = 1_000L

    /** A journal under a temporary no-backup directory with a test clock. */
    private fun journal() = AttachmentCollectionJournal(folder.root, clock = { now })

    /** A failed journal write rolls back without restore adopting the provisional record. */
    @Test
    fun admittingOperationStaysProvisionalUntilTheJournalWriteCompletes() {
        val journal = journal()
        val registry = AttachmentCollectionRegistry(journal)
        val operation = operation()
        val result =
            synchronized(journal) {
                val write = CompletableFuture.supplyAsync { registry.start(operation) }
                val provisional =
                    runBlocking {
                        withTimeout(5_000) {
                            registry.operations.first { operation.id in it }.getValue(operation.id)
                        }
                    }
                assertTrue(provisional.admitting)
                write
            }
        assertTrue(result.get(5, TimeUnit.SECONDS))
        assertEquals(operation, registry.operations.value[operation.id])
    }

    /** An operation of [count] documents whose URIs are [uriLength] characters long. */
    private fun operation(
        id: String = "op",
        account: String = "account",
        group: String = "group",
        count: Int = 3,
        uriLength: Int = 20,
    ): AttachmentCollectionOperation {
        val planned = List(count) { PlannedCollectionItem("item$it", CollectionItemKind.DOCUMENT, 1L) }
        return AttachmentCollectionOperation(
            id = id,
            accountRef = account,
            groupIdHex = group,
            items =
                planned.mapIndexed { index, item ->
                    CollectionItem(item.id, "content://p/$index/" + "x".repeat(uriLength), item.kind)
                },
            chunks = planAttachmentChunks(id, planned),
            createdAtMs = now,
            updatedAtMs = now,
        )
    }

    /** A written operation reads back paused, with ids, tokens and states intact and no attachment bytes. */
    @Test
    fun roundTripKeepsMetadataAndRestoresPaused() {
        val journal = journal()
        val written = operation().withChunkToken(operation().chunks[0].id, "token-0", now)
        assertTrue(journal.write(written))
        val read = journal.read("account", "group").single()
        assertTrue(read.paused)
        assertEquals(written.items, read.items)
        assertEquals(written.chunks, read.chunks)
        val text =
            folder.root
                .walkTopDown()
                .filter { it.isFile }
                .single()
                .readText()
        assertFalse("captions or names never reach the journal", text.contains("caption\":\""))
    }

    /** A frozen early send can resume with its caption, but never persists that prose or prints it. */
    @Test
    fun earlyCaptionStaysInMemory() {
        val words = "private photo caption"
        val send = operation().copy(sentEarly = true, liveCaption = LiveCollectionCaption(words, null))
        val encoded = encodeCollectionOperation(send, withUris = true)
        assertFalse(encoded.toString().contains(words))
        assertFalse(send.toString().contains(words))
        assertNull(decodeCollectionOperation(encoded).liveCaption)
    }

    /** The caption token, draft save times and reply target survive the journal without storing the text. */
    @Test
    fun sentCaptionRoundTripsWithoutItsText() {
        val journal = journal()
        val base = operation()
        val token = "token-0"
        val caption = CollectionSentCaption(token, draftCreatedAtMs = 7L, draftUpdatedAtMs = 9L, replyTarget = "parent")
        val written = base.withChunkToken(base.chunks[0].id, token, now).copy(sentCaption = caption)
        assertTrue(journal.write(written))
        assertEquals(caption, journal.read("account", "group").single().sentCaption)
        assertNull(decodeCollectionOperation(encodeCollectionOperation(base, withUris = true)).sentCaption)
    }

    /** Follow-up agent npub mentions survive the journal without ever storing user caption prose. */
    @Test
    fun followUpAgentMentionsRoundTripWithoutCaptionProse() {
        val journal = journal()
        val mentions =
            listOf(
                "npub1agentaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "npub1agentbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            )
        val written = operation(id = "addressed").copy(followUpAgentMentions = mentions)
        assertTrue(journal.write(written))
        val read = journal.read("account", "group").single()
        assertEquals(mentions, read.followUpAgentMentions)
        assertEquals("@${mentions[0]} @${mentions[1]}", read.followUpCaption)
        val text =
            folder.root
                .walkTopDown()
                .filter { it.isFile }
                .single()
                .readText()
        assertFalse("captions or names never reach the journal", text.contains("caption\":\""))
        assertTrue(
            decodeCollectionOperation(encodeCollectionOperation(operation(id = "plain"), withUris = true))
                .followUpAgentMentions
                .isEmpty(),
        )
    }

    /** A captured caption waits for cleanup only once MDK accepted the chunk its token names. */
    @Test
    fun sentCaptionIsPendingOnlyAfterItsTokenIsAccepted() {
        val base = operation()
        val first = base.chunks[0]
        val bound =
            base.withChunkToken(first.id, "token-0", now).copy(sentCaption = CollectionSentCaption("token-0", 7L, 9L))
        assertNull(bound.pendingSentCaption)
        assertFalse(bound.needsStoredDraftCleanup)
        assertTrue("an unresolved caption token outlives expiry", bound.mayNeedStoredDraftCleanup)
        val accepted = bound.withChunkState(first.id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
        assertEquals(bound.sentCaption, accepted.pendingSentCaption)
        assertTrue(accepted.needsStoredDraftCleanup)
        val otherToken = accepted.copy(sentCaption = CollectionSentCaption("another", 7L, 9L))
        assertNull(otherToken.pendingSentCaption)
        assertFalse(otherToken.needsStoredDraftCleanup)
    }

    /** Records are scoped: another account or conversation sees nothing. */
    @Test
    fun recordsAreScopedToAccountAndConversation() {
        val journal = journal()
        journal.write(operation())
        assertTrue(journal.read("other", "group").isEmpty())
        assertTrue(journal.read("account", "other").isEmpty())
        assertEquals(1, journal.read("account", "group").size)
    }

    /** A record untouched for more than 24 hours is deleted when read or swept. */
    @Test
    fun expiredRecordsAreDeleted() {
        val journal = journal()
        journal.write(operation())
        now += ATTACHMENT_COLLECTION_JOURNAL_TTL_MS + 1
        assertTrue(journal.read("account", "group").isEmpty())
        journal.write(operation(id = "later").copy(updatedAtMs = 0L))
        journal.sweepExpired()
        assertTrue(folder.root.walkTopDown().none { it.isFile })
    }

    /** Discard stops remaining uploads while leaving an accepted stored-draft cleanup recoverable after expiry. */
    @Test
    fun discardingAcceptedCollectionPreservesOnlyCleanup() {
        val journal = journal()
        val registry = AttachmentCollectionRegistry(journal) { now }
        val planned = operation()
        val original = CollectionStoredDraft("native", 42L, "application/example")
        val items = planned.items.map { item -> item.copy(storedDraft = original.copy(attachmentId = item.id)) }
        val accepted =
            planned
                .copy(items = items)
                .withChunkState(
                    planned.chunks.first().id,
                    CollectionChunkState.ACCEPTED,
                    CollectionItemState.PUBLISHED,
                    now,
                )
        assertTrue(registry.start(accepted))
        registry.discard(accepted.id)
        awaitAttachmentCollectionJournal()
        now += ATTACHMENT_COLLECTION_JOURNAL_TTL_MS + 1
        val coldRegistry = AttachmentCollectionRegistry(journal) { now }
        coldRegistry.sweepExpired()
        val restored = coldRegistry.journaledFor(accepted.accountRef, accepted.groupIdHex).single()
        assertEquals(CollectionOperationPhase.FINISHED, restored.phase)
        assertTrue(restored.needsStoredDraftCleanup)
        assertEquals(original.copy(attachmentId = planned.items.first().id), restored.items.first().storedDraft)
        assertTrue(restored.items.all { it.uri.isEmpty() })
    }

    /** A later unresolved token survives Discard even when an earlier accepted ID awaits native cleanup. */
    @Test
    fun discardWaitsForLaterDraftToken() {
        val journal = journal()
        val registry = AttachmentCollectionRegistry(journal) { now }
        val plan = operation(count = 2)
        val items = plan.items.map { it.copy(storedDraft = CollectionStoredDraft(it.id, 3L, "application/example")) }
        val paused =
            plan
                .copy(items = items, paused = true)
                .withChunkState(plan.chunks[0].id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
                .withChunkToken(plan.chunks[1].id, "later", now)
        assertTrue(paused.needsStoredDraftCleanup)
        assertFalse(paused.canDiscard)
        assertTrue(registry.start(paused))
        registry.discard(paused.id)
        awaitAttachmentCollectionJournal()
        val restored = journal.read(paused.accountRef, paused.groupIdHex).single()
        assertEquals("later", restored.nextChunk?.clientToken)
        assertFalse(restored.canDiscard)
    }

    /** A failed same-token retry must leave both the earlier live state and its durable record intact. */
    @Test
    fun failedRewritePreservesEarlierJournal() {
        val journal = journal()
        val registry = AttachmentCollectionRegistry(journal) { now }
        val planned = operation()
        val original = planned.withChunkToken(planned.chunks.first().id, "accepted-before-retry", now)
        assertTrue(registry.start(original))
        val file = folder.root.walkTopDown().single { it.isFile }
        assertTrue(java.io.File(file.parentFile, file.name + ".tmp").mkdir())
        assertFalse(registry.start(original.copy(updatedAtMs = now + 1)))
        assertEquals(original, registry.operations.value[original.id])
        val saved = journal.read(original.accountRef, original.groupIdHex).single()
        assertEquals("accepted-before-retry", saved.nextChunk?.clientToken)
    }

    /** An expiry cleanup that cannot rewrite the journal still returns adoptable durable metadata. */
    @Test
    fun failedExpiryRewriteKeepsRecoverableUris() {
        val journal = journal()
        val planned = operation(count = 1)
        val source = CollectionStoredDraft("native", 3L, "application/example")
        val owned = planned.items.single().copy(storedDraft = source)
        val recorded = planned.copy(items = listOf(owned)).withChunkToken(planned.chunks.single().id, "pending", now)
        assertTrue(journal.write(recorded))
        val file = folder.root.walkTopDown().single { it.isFile }
        assertTrue(java.io.File(file.parentFile, file.name + ".tmp").mkdir())
        now += ATTACHMENT_COLLECTION_JOURNAL_TTL_MS + 1
        val reopened = journal.read(recorded.accountRef, recorded.groupIdHex).single()
        assertEquals(owned.uri, reopened.items.single().uri)
        assertTrue(journal.contains(reopened))
    }

    /** A skipped pick still owns a shared native ID even when a separate occurrence was accepted. */
    @Test
    fun skippedAliasPreservesSharedOriginal() {
        val planned = operation()
        val shared = CollectionStoredDraft("shared", 10L, "application/example")
        val first = planned.items[0].copy(state = CollectionItemState.PUBLISHED, storedDraft = shared)
        val skipped = planned.items[1].copy(state = CollectionItemState.SKIPPED, storedDraft = shared)
        val sent =
            planned.items[2].copy(
                state = CollectionItemState.PUBLISHED,
                storedDraft = shared.copy(attachmentId = "sent"),
            )
        val restored =
            decodeCollectionOperation(
                encodeCollectionOperation(planned.copy(items = listOf(first, skipped, sent)), withUris = true),
            )
        assertEquals(listOf(sent.storedDraft), restored.pendingDraftFiles)
    }

    /** A record too large with URIs is kept without them, under 256 KiB; more than 100 items is refused. */
    @Test
    fun sizeAndCountCapsAreEnforced() {
        val journal = journal()
        assertTrue(journal.write(operation(count = 100, uriLength = 4_000)))
        val file = folder.root.walkTopDown().single { it.isFile }
        assertTrue(file.length() <= ATTACHMENT_COLLECTION_JOURNAL_MAX_BYTES)
        assertTrue(
            journal
                .read("account", "group")
                .single()
                .items
                .all { it.uri.isEmpty() },
        )
        assertFalse(journal.write(operation(id = "big", count = 101)))
    }

    /** Sign-out and destination invalidation delete exactly the matching records. */
    @Test
    fun accountAndConversationDeletion() {
        val journal = journal()
        journal.write(operation(id = "a"))
        journal.write(operation(id = "b", group = "other"))
        journal.write(operation(id = "c", account = "second"))
        journal.deleteConversation("account", "group")
        assertTrue(journal.read("account", "group").isEmpty())
        assertEquals(1, journal.read("account", "other").size)
        journal.deleteAccount("account")
        assertTrue(journal.read("account", "other").isEmpty())
        assertEquals(1, journal.read("second", "group").size)
    }

    /** The registry deletes a record as soon as its operation finishes or is discarded. */
    @Test
    fun registryDeletesOnTerminalSuccessAndDiscard() {
        val registry = AttachmentCollectionRegistry(journal(), clock = { now })
        val operation = operation(count = 1)
        assertTrue(registry.start(operation))
        registry.update(operation.id) {
            it.withChunkState(it.chunks[0].id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
        }
        assertNull(registry.operations.value[operation.id])
        awaitAttachmentCollectionJournal()
        assertTrue(folder.root.walkTopDown().none { it.isFile })
        val second = operation(id = "second")
        registry.start(second)
        registry.discard(second.id)
        awaitAttachmentCollectionJournal()
        assertTrue(folder.root.walkTopDown().none { it.isFile })
    }

    /** A read-only timeline releases the preparing document but retains cleanup of the accepted one. */
    @Test
    fun freezingAfterTheFirstAcceptanceReleasesTheUnqueuedSecondDocument() {
        val journal = journal()
        val registry = AttachmentCollectionRegistry(journal, clock = { now })
        val plan = operation(count = 2)
        val items = plan.items.map { it.copy(storedDraft = CollectionStoredDraft(it.id, 3L, "application/example")) }
        val first = plan.chunks.first().id
        val second = plan.chunks.last().id
        val sending =
            plan
                .copy(items = items)
                .withChunkToken(first, "accepted", now)
                .withChunkState(first, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
                .withChunkState(second, CollectionChunkState.PREPARING, CollectionItemState.PREPARING, now)
        assertTrue(registry.start(sending))

        registry.invalidateConversation(plan.accountRef, plan.groupIdHex)
        awaitAttachmentCollectionJournal()

        val remaining = registry.operations.value.getValue(plan.id)
        assertEquals(CollectionChunkState.ACCEPTED, remaining.chunks.first().state)
        assertEquals(CollectionChunkState.CANCELLED, remaining.chunks.last().state)
        assertTrue(registry.draftReleaseJournal.ownedOriginals(plan.accountRef, plan.groupIdHex).isEmpty())
        assertEquals(CollectionItemState.CANCELLED, remaining.items.last().state)
        assertEquals(listOf("item0"), remaining.pendingDraftFiles.map { it.attachmentId })
        assertEquals(remaining.chunks, journal.read(plan.accountRef, plan.groupIdHex).single().chunks)
    }

    /** Account or conversation removal during copying cannot recreate its journal after cleanup. */
    @Test
    fun destinationRemovalInvalidatesWaitingAdmissionsOnlyForThatDestination() {
        val registry = AttachmentCollectionRegistry(journal(), clock = { now })
        val leaving = registry.admissions.begin("account", "group")
        val deleting = registry.admissions.begin("second", "deleted")
        val retained = registry.admissions.begin("second", "retained")
        registry.forgetAccount("account")
        registry.invalidateConversation("second", "deleted", deleted = true)
        assertFalse(registry.start(operation(), leaving))
        assertFalse(registry.start(operation(id = "deleted", account = "second", group = "deleted"), deleting))
        assertTrue(registry.start(operation(id = "retained", account = "second", group = "retained"), retained))
        assertEquals(setOf("retained"), registry.operations.value.keys)
        assertTrue(journal().read("account", "group").isEmpty())
        assertTrue(journal().read("second", "deleted").isEmpty())
    }

    /** A second Resume of the same operation is refused until the first one ends its claim. */
    @Test
    fun resumeClaimAdmitsOneResumeAtATime() {
        assertTrue(claimCollectionResume("claim-op"))
        assertFalse(claimCollectionResume("claim-op"))
        assertTrue(claimCollectionResume("claim-other"))
        releaseCollectionResume("claim-op")
        assertTrue(claimCollectionResume("claim-op"))
        releaseCollectionResume("claim-op")
        releaseCollectionResume("claim-other")
    }

    /** A write queued before a discard can never land after it, so a discarded record stays deleted. */
    @Test
    fun discardAfterAnUpdateLeavesNoRecord() {
        val registry = AttachmentCollectionRegistry(journal(), clock = { now })
        val operation = operation(count = 3)
        assertTrue(registry.start(operation))
        repeat(20) { round ->
            registry.update(operation.id) { it.copy(updatedAtMs = round.toLong()) }
        }
        registry.discard(operation.id)
        awaitAttachmentCollectionJournal()
        assertTrue(folder.root.walkTopDown().none { it.isFile })
    }

    /** A failed terminal Cancel unlink keeps the operation and its private sources available for retry. */
    @Test
    fun failedTerminalCancelUnlinkKeepsRecoverableSources() =
        runBlocking {
            val cacheDir = folder.newFolder("cancel-cache")
            val sources = CollectionDraftSourceFiles(cacheDir)
            var failUnlink = true
            val journal =
                AttachmentCollectionJournal(
                    folder.root,
                    clock = { now },
                    draftSources = sources,
                    unlinkMetadata = { file ->
                        if (failUnlink) throw IOException("temporary metadata unlink failure")
                        Files.deleteIfExists(file.toPath())
                    },
                )
            val planned = operation(id = "failed-terminal-cancel", count = 2)
            val accepted =
                planned.withChunkState(
                    planned.chunks.first().id,
                    CollectionChunkState.ACCEPTED,
                    CollectionItemState.PUBLISHED,
                    now,
                )
            val copyName = "account_${"a".repeat(64)}_collection-${journalHash(planned.id)}-1.pdf"
            val copy = File(File(cacheDir, "shared_media").apply { mkdirs() }, copyName)
            val bytes = byteArrayOf(1, 2, 3)
            copy.writeBytes(bytes)
            val remaining = accepted.items.last().copy(uri = "$copy")
            val operation = accepted.copy(items = listOf(accepted.items.first(), remaining))
            val registry = AttachmentCollectionRegistry(journal) { now }
            assertTrue(registry.start(operation))

            assertTrue(registry.cancellations.record(operation.id).isFailure)
            assertEquals(operation, registry.operations.value[operation.id])
            assertEquals(operation.id, journal.read(operation.accountRef, operation.groupIdHex).single().id)
            assertArrayEquals(bytes, copy.readBytes())

            failUnlink = false
            assertTrue(registry.cancellations.record(operation.id).isSuccess)
            assertNull(registry.operations.value[operation.id])
            assertTrue(journal.read(operation.accountRef, operation.groupIdHex).isEmpty())
            assertFalse(copy.exists())
        }

    /** A transient I/O read failure preserves valid sources within TTL and expires them once stale. */
    @Test
    fun transientReadFailurePreservesJournalRecordAndDraftSourcesAcrossReadAndSweep() {
        now = 2L * ATTACHMENT_COLLECTION_JOURNAL_TTL_MS
        val cacheDir = folder.newFolder("cache")
        val sources = CollectionDraftSourceFiles(cacheDir)
        var failReads = false
        val journal =
            AttachmentCollectionJournal(
                folder.root,
                clock = { now },
                draftSources = sources,
                readFileBytes = { file ->
                    if (failReads) throw IOException("transient storage error")
                    file.readBytes()
                },
            )
        val planned = operation(id = "transient-op")
        val written = planned.withChunkToken(planned.chunks[0].id, "tok", now)
        assertTrue(journal.write(written))
        val journalFile = folder.root.walkTopDown().single { it.isFile && it.extension == "json" }
        assertTrue(journalFile.setLastModified(now))
        val sharedDir = File(cacheDir, "shared_media").apply { mkdirs() }
        val recognizedSourceName = "account_${"a".repeat(64)}_collection-${journalHash(written.id)}-0.bin"
        val draftSource =
            File(sharedDir, recognizedSourceName).apply {
                writeBytes(byteArrayOf(1, 2, 3))
                assertTrue(setLastModified(now - ATTACHMENT_COLLECTION_JOURNAL_TTL_MS - 1_000L))
            }

        failReads = true
        assertTrue(journal.read(written.accountRef, written.groupIdHex).isEmpty())
        journal.sweepExpired()
        assertTrue("unreadable journal record must not be deleted", journalFile.exists())
        assertTrue("unexpired unreadable journal must protect orphan-eligible draft source", draftSource.exists())

        failReads = false
        val restored = journal.read(written.accountRef, written.groupIdHex).single()
        assertEquals("tok", restored.nextChunk?.clientToken)
        assertTrue(draftSource.exists())

        failReads = true
        now += ATTACHMENT_COLLECTION_JOURNAL_TTL_MS + 1_000L
        journal.sweepExpired()
        assertFalse("persistently unreadable journal past TTL must stop protecting draft source", draftSource.exists())
    }

    /** An active early send has no composer copy to return to during a temporary freeze. */
    @Test
    fun aFrozenEarlySendPausesUntilRecoveryOrPermanentRetirement() {
        val journal = journal()
        val early = operation().copy(sentEarly = true)
        val registry = AttachmentCollectionRegistry(journal, clock = { now })
        assertTrue(registry.start(early))
        registry.invalidateConversation(early.accountRef, early.groupIdHex)
        awaitAttachmentCollectionJournal()
        val paused = registry.operations.value[early.id]
        assertTrue(requireNotNull(paused).paused)
        assertTrue(journal.contains(early))
        registry.invalidateConversation(early.accountRef, early.groupIdHex, retired = true)
        awaitAttachmentCollectionJournal()
        assertFalse(journal.contains(early))
    }

    /** With no runner after restart, only permanent retirement releases an unfinished photo's private copy. */
    @Test
    fun retirementAfterRestartDropsOnlyRecordsWithNothingLeftToSettle() {
        val cache = folder.newFolder("retired-cache")
        val sources = CollectionDraftSourceFiles(cache)
        val journal = AttachmentCollectionJournal(folder.root, clock = { now }, draftSources = sources)
        val early = operation(id = "photo").copy(sentEarly = true)
        val pending = operation(id = "queued").copy(sentEarly = true)
        val queued = pending.withChunkToken(pending.chunks.first().id, "pending", now)
        val plain = operation(id = "plain")
        val ordinary = plain.withChunkToken(plain.chunks.first().id, "ordinary", now)
        val other = operation(id = "other", group = "other-group")
        val cleanup = operation(id = "cleanup", count = 1)
        val draft = CollectionStoredDraft("accepted", 3L, "application/example")
        val stored = cleanup.items.single().copy(storedDraft = draft)
        val chunk = cleanup.chunks.single().id
        val accepted =
            cleanup
                .copy(items = listOf(stored))
                .withChunkState(chunk, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, now)
        assertTrue(accepted.needsStoredDraftCleanup)
        listOf(early, queued, ordinary, other, accepted).forEach { assertTrue(journal.write(it)) }
        val name = "account_${"a".repeat(64)}_collection-${journalHash(early.id)}-0.jpg"
        val copy = File(File(cache, "shared_media").apply { mkdirs() }, name)
        copy.writeBytes(byteArrayOf(1, 2, 3))

        val tokenCopy = File(copy.parentFile, name.replace(journalHash(early.id), journalHash(queued.id)))
        tokenCopy.writeBytes(byteArrayOf(4, 5, 6))
        val registry = AttachmentCollectionRegistry(journal, clock = { now })
        registry.invalidateConversation(early.accountRef, early.groupIdHex)
        awaitAttachmentCollectionJournal()
        assertTrue(tokenCopy.exists())
        assertTrue(copy.exists())
        assertTrue(registry.journaledFor(early.accountRef, early.groupIdHex).any { it.id == early.id })

        registry.invalidateConversation(early.accountRef, early.groupIdHex, retired = true)
        awaitAttachmentCollectionJournal()
        assertFalse(copy.exists())
        val remaining = journal.read(early.accountRef, early.groupIdHex)
        assertEquals(setOf(queued.id, ordinary.id, accepted.id), remaining.map { it.id }.toSet())
        val kept = remaining.single { it.id == queued.id }
        assertEquals("pending", kept.chunks.first().clientToken)
        assertFalse(tokenCopy.exists())
        assertTrue(kept.items.all { it.uri.isEmpty() })
        assertFalse(kept.outlivesExpiry)
        assertTrue(journal.contains(other))
    }

    /** Only the operation still holds photos Send took early, so neither its record nor its copies expire. */
    @Test
    fun anUnfinishedEarlySendOutlivesTheExpiry() {
        val cacheDir = folder.newFolder("early-cache")
        val sources = CollectionDraftSourceFiles(cacheDir)
        val journal = AttachmentCollectionJournal(folder.root, clock = { now }, draftSources = sources)
        val early = operation(id = "early-op").copy(sentEarly = true)
        assertTrue(journal.write(early))
        val name = "account_${"a".repeat(64)}_collection-${journalHash(early.id)}-0.jpg"
        val copy = File(File(cacheDir, "shared_media").apply { mkdirs() }, name)
        copy.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(copy.setLastModified(now))

        now += 30 * ATTACHMENT_COLLECTION_JOURNAL_TTL_MS
        journal.sweepExpired()
        val kept = journal.read(early.accountRef, early.groupIdHex).single()
        assertEquals(early.items.map { it.uri }, kept.items.map { it.uri })
        assertTrue(copy.exists())

        val finished = kept.skipItems(kept.items.map { it.id }.toSet(), kept.updatedAtMs)
        assertTrue(journal.write(finished))
        journal.sweepExpired()
        assertTrue(journal.read(early.accountRef, early.groupIdHex).isEmpty())
        assertFalse(copy.exists())
    }

    /** Malformed JSON records are still cleaned up on read and sweep. */
    @Test
    fun malformedJournalRecordIsRemovedOnReadAndSweep() {
        val journal = journal()
        val written = operation(id = "corrupt-op")
        assertTrue(journal.write(written))
        val file = folder.root.walkTopDown().single { it.isFile }
        file.writeText("{not-valid-json")

        assertTrue(journal.read(written.accountRef, written.groupIdHex).isEmpty())
        assertFalse(file.exists())

        assertTrue(journal.write(written))
        val second = folder.root.walkTopDown().single { it.isFile }
        second.writeText("{also-corrupt")
        journal.sweepExpired()
        assertFalse(second.exists())
    }
}
