package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationReactionFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.HistoryImportSourceFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.ui.conversation.reversedPresentationKeysFromAnchors
import dev.ipf.whitenoise.android.ui.conversation.timelineAnchorKeys
import dev.ipf.whitenoise.android.ui.conversation.timelineRetentionExpiries
import dev.ipf.whitenoise.android.ui.conversation.visibleConversationTimeline
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies the revision-tracked index invariants, O(delta) EXTEND commit planning, incremental
 * tail-append publication, and fallback correctness for steady-state message arrivals (#4944).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TimelineIncrementalApplyTest {
    /**
     * [TimelineItemIndex] keeps expiry-deadline counts, non-authoritative counts, unprojected-record
     * membership, and the mutation revision exact across map, collection, and record-lifecycle writes.
     */
    @Test
    fun timelineItemIndexTracksCountsUnprojectedIdsAndRevisionAcrossAllMutations() {
        val revision = TimelineIndexRevision()
        val records = linkedMapOf<String, TimelineMessageRecordFfi>()
        val index = TimelineItemIndex(revision) { it in records }

        val idA = hexId(1)
        val idB = hexId(2)
        val recA = timelineRecord(idA, 10uL, "a").copy(retentionExpiresAt = 500uL)
        val recB = timelineRecord(idB, 20uL, "b")

        records[idA] = recA
        index.onRecordPut(idA)
        assertEquals(setOf(idA), index.unprojectedRecordIds)
        val revAfterRecordPut = revision.value

        val itemA = projectedMessage(recA, authoritativeOrder = 1uL)
        index[itemA.id] = itemA
        assertTrue(revision.value > revAfterRecordPut)
        assertEquals(1, index.localExpiryDeadlineCount)
        assertEquals(0, index.nonAuthoritativeCount)
        assertTrue(index.unprojectedRecordIds.isEmpty())

        // Overwriting an existing entry with a non-authoritative, non-expiring item updates both counters.
        index[itemA.id] = itemA.copy(record = itemA.record.copy(retentionExpiresAt = null), authoritativeOrder = null)
        assertEquals(0, index.localExpiryDeadlineCount)
        assertEquals(1, index.nonAuthoritativeCount)

        // Removing via keys iterator restores unprojected tracking and decrements counters.
        val keyIt = index.keys.iterator()
        assertTrue(keyIt.hasNext())
        keyIt.next()
        keyIt.remove()
        assertEquals(0, index.nonAuthoritativeCount)
        assertEquals(setOf(idA), index.unprojectedRecordIds)

        // Record removal clears the unprojected marker.
        records.remove(idA)
        index.onRecordRemoved(idA)
        assertTrue(index.unprojectedRecordIds.isEmpty())

        // Put and remove via values collection updates counters cleanly.
        records[idB] = recB
        index.onRecordPut(idB)
        val itemB = projectedMessage(recB, authoritativeOrder = null)
        index[itemB.id] = itemB
        assertEquals(1, index.nonAuthoritativeCount)
        assertTrue(index.values.remove(itemB))
        assertEquals(0, index.nonAuthoritativeCount)
        assertEquals(setOf(idB), index.unprojectedRecordIds)

        index.onRecordsCleared()
        assertTrue(index.unprojectedRecordIds.isEmpty())
    }

    /**
     * [RevisionedLinkedHashMap] bumps its revision on direct writes and collection-view removals.
     */
    @Test
    fun revisionedLinkedHashMapBumpsRevisionOnDirectAndViewMutations() {
        val revision = TimelineIndexRevision()
        val map = RevisionedLinkedHashMap<String, ULong>(revision)
        assertEquals(0L, revision.value)

        map["a"] = 1uL
        val afterPut = revision.value
        assertTrue(afterPut > 0L)

        map.putAll(mapOf("b" to 2uL, "c" to 3uL))
        val afterPutAll = revision.value
        assertTrue(afterPutAll > afterPut)

        map.keys.retainAll(setOf("a", "b"))
        val afterRetain = revision.value
        assertTrue(afterRetain > afterPutAll)
        assertEquals(setOf("a", "b"), map.keys)

        map.clear()
        assertTrue(revision.value > afterRetain)
        assertTrue(map.isEmpty())
    }

    /**
     * On a steady-state EXTEND tail arrival, off-main preparation computes only the changed ordinal,
     * changed row, and changed sender identities, and `planCommit` honors the fast path when the
     * revision matches while falling back when a concurrent writer bumps it.
     */
    @Test
    fun prepareAndPlanCommitTrackDeltaAndFallbackOnConcurrentRevisionChange() {
        val held = (0 until 50).map { index -> hydratedRecord(hexId(index), index.toULong(), "msg-$index") }
        val heldOrder =
            held.mapIndexed { index, rec -> rec.messageIdHex to (AUTHORITATIVE_ORDER_BASE + index.toULong()) }.toMap()
        val arriving = hydratedRecord(hexId(50), 50uL, "new-tail", sender = "new-sender")
        val snapshot =
            WindowApplySnapshot(
                heldRecords = held,
                pendingProjectionIds = emptySet(),
                heldOrder = heldOrder,
                unprojectedRecordIds = emptySet(),
                indexMutationRevision = 42L,
            )
        val prepared =
            prepareWindowApply(
                page = TimelinePageFfi(held + arriving, hasMoreBefore = false, hasMoreAfter = false),
                snapshot = snapshot,
                replaceWindow = false,
            )

        assertEquals(WindowApplyMode.EXTEND, prepared.mode)
        assertEquals(setOf(arriving.messageIdHex), prepared.changedAuthoritativeOrder.keys)
        assertEquals(listOf(arriving.messageIdHex), prepared.rowsNeedingProjection.map { it.record.messageIdHex })
        assertEquals(setOf("new-sender"), prepared.profileIds)
        assertTrue(prepared.recordsNeedingMarkdownHydration.isEmpty())

        val liveRecords = held.associateBy(TimelineMessageRecordFfi::messageIdHex).toMutableMap()
        val projectedIds = held.mapTo(linkedSetOf()) { "msg:${it.messageIdHex}" }
        val fastPlan =
            prepared.planCommit(
                snapshot = snapshot,
                liveRecords = liveRecords,
                projectedItemIds = projectedIds,
                pendingProjectionIds = emptySet(),
                liveIndexMutationRevision = 42L,
            )
        assertEquals(setOf(arriving.messageIdHex), fastPlan.projectIds)
        assertTrue(fastPlan.departedIds.isEmpty())

        // Concurrent writer replaces record 10 and drops item 20 while preparation ran.
        liveRecords[hexId(10)] = held[10].copy(plaintext = "concurrent-edit")
        projectedIds.remove("msg:${hexId(20)}")
        val fallbackPlan =
            prepared.planCommit(
                snapshot = snapshot,
                liveRecords = liveRecords,
                projectedItemIds = projectedIds,
                pendingProjectionIds = emptySet(),
                liveIndexMutationRevision = 43L,
            )
        assertEquals(setOf(arriving.messageIdHex, hexId(10), hexId(20)), fallbackPlan.projectIds)
    }

    /**
     * A held record lacking a projected item at snapshot time is marked for projection off-main so
     * the matching-revision fast path still restores its display row.
     */
    @Test
    fun prepareMarksUnprojectedSnapshotRecordsForFastPathProjection() {
        val held = hydratedRecord(hexId(1), 1uL, "held")
        val snapshot =
            WindowApplySnapshot(
                heldRecords = listOf(held),
                pendingProjectionIds = emptySet(),
                heldOrder = mapOf(held.messageIdHex to AUTHORITATIVE_ORDER_BASE),
                unprojectedRecordIds = setOf(held.messageIdHex),
                indexMutationRevision = 7L,
            )
        val prepared =
            prepareWindowApply(
                page = TimelinePageFfi(listOf(held), hasMoreBefore = false, hasMoreAfter = false),
                snapshot = snapshot,
                replaceWindow = false,
            )
        val plan =
            prepared.planCommit(
                snapshot = snapshot,
                liveRecords = mapOf(held.messageIdHex to held),
                projectedItemIds = emptySet(),
                pendingProjectionIds = emptySet(),
                liveIndexMutationRevision = 7L,
            )
        assertEquals(setOf(held.messageIdHex), plan.projectIds)
    }

    /**
     * Steady-state tail arrivals append to the published timeline while preserving existing
     * [TimelineMessage] references and earlier edit aggregates, and fall back to full publication
     * when an in-place edit arrives.
     */
    @Test
    fun tailAppendPreservesExistingRowsAndFallsBackOnInPlaceUpdate() =
        runBlocking {
            val editedFirst =
                hydratedRecord(hexId(1), 10uL, "edited-body").copy(
                    edit = TimelineEditSummaryFfi(1uL, hexId(90), 15uL),
                )
            val second = hydratedRecord(hexId(2), 20uL, "second")
            val third = hydratedRecord(hexId(3), 30uL, "third")
            withSeededController(listOf(editedFirst, second)) { controller ->
                val priorFirst = controller.timeline[0]
                val priorSecond = controller.timeline[1]
                val priorEdits = controller.editsByTarget

                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(editedFirst, second, third), hasMoreBefore = false, hasMoreAfter = false),
                    replaceWindow = false,
                    updatePagination = true,
                )
                assertEquals(listOf(hexId(1), hexId(2), hexId(3)), controller.timeline.map { it.record.messageIdHex })
                assertSame(priorFirst, controller.timeline[0])
                assertSame(priorSecond, controller.timeline[1])
                assertSame(priorEdits, controller.editsByTarget)
                assertEquals(3, controller.messageById.size)

                // In-place update to an existing row must fall back to full publish and replace row 2.
                val updatedSecond = second.copy(plaintext = "second-edited")
                controller.applyTimelinePage(
                    TimelinePageFfi(
                        listOf(editedFirst, updatedSecond, third),
                        hasMoreBefore = false,
                        hasMoreAfter = false,
                    ),
                    replaceWindow = false,
                    updatePagination = true,
                )
                assertEquals("second-edited", controller.timeline[1].record.plaintext)
                assertEquals(listOf(hexId(1), hexId(2), hexId(3)), controller.timeline.map { it.record.messageIdHex })
            }
        }

    /**
     * Head-first read anchor and unread counting match across empty, head, middle, tail, and
     * missing-anchor positions while preserving first-occurrence binding.
     */
    @Test
    fun readAnchorAndUnreadCountingMatchAcrossPositions() {
        val rows =
            (0 until 10).map { index ->
                projectedMessage(
                    timelineRecord(hexId(index), index.toULong(), "row-$index").copy(direction = "received"),
                    authoritativeOrder = index.toULong(),
                )
            }
        assertEquals(0, countUnreadIncoming(rows, hexId(9)))
        assertEquals(1, countUnreadIncoming(rows, hexId(8)))
        assertEquals(5, countUnreadIncoming(rows, hexId(4)))
        assertEquals(10, countUnreadIncoming(rows, null))
        assertEquals(10, countUnreadIncoming(rows, hexId(99)))

        // Monotonic read-anchor advance never moves backward and advances when candidate is deeper.
        assertEquals(hexId(8), advanceConversationReadAnchor(rows, hexId(8), null, candidateIndex = 5))
        assertEquals(hexId(9), advanceConversationReadAnchor(rows, hexId(8), null, candidateIndex = 9))

        val initial =
            ConversationUnreadBadge().reconcile(rows, hexId(7), projectionUnread = 2, windowReachesTail = true)
        assertEquals(2, initial.count)
        assertEquals(ConversationUnreadBadge.Source.LOADED, initial.source)

        // Reading past row 8 in a non-tail window deducts exactly the rows between 7 and 8.
        val advanced = initial.reconcile(rows, hexId(8), projectionUnread = 2, windowReachesTail = false)
        assertEquals(1, advanced.count)
        assertEquals(ConversationUnreadBadge.Source.HELD, advanced.source)
    }

    /**
     * `TimelineItemIndex` intercepts `entries.setValue` and `replaceAll` so counters and revision
     * stay exact across every mutable map view.
     */
    @Test
    fun timelineItemIndexTracksEntrySetValueAndReplaceAll() {
        val revision = TimelineIndexRevision()
        val idA = hexId(1)
        val recA = timelineRecord(idA, 10uL, "a")
        val records = linkedMapOf(idA to recA)
        val index = TimelineItemIndex(revision) { it in records }
        val plain = projectedMessage(recA, authoritativeOrder = 1uL)
        val expiring = projectedMessage(recA.copy(retentionExpiresAt = 999uL), authoritativeOrder = 1uL)
        index[plain.id] = plain
        assertEquals(0, index.localExpiryDeadlineCount)

        val revBeforeSetValue = revision.value
        val entry = index.entries.first()
        entry.setValue(expiring)
        assertTrue(revision.value > revBeforeSetValue)
        assertEquals(1, index.localExpiryDeadlineCount)

        val revBeforeReplaceAll = revision.value
        index.replaceAll { _, _ -> plain }
        assertTrue(revision.value > revBeforeReplaceAll)
        assertEquals(0, index.localExpiryDeadlineCount)
    }

    /**
     * Settled `timelinePresentationIds` after a confirmed send still take the O(delta) tail-append
     * publish branch, preserve row identity, and keep zero-deadline foreground sweeps empty.
     */
    @Test
    fun settledPresentationAliasKeepsTailAppendFastPathAndZeroDeadlineSweepEmpty() =
        runBlocking {
            val first = hydratedRecord(hexId(1), 10uL, "sent-and-settled")
            val second = hydratedRecord(hexId(2), 20uL, "later-arrival")
            withSeededController(listOf(first)) { controller ->
                controller.timelinePresentationIds[first.messageIdHex] = "optimistic-alias-1"
                controller.timelineItemsById.remove("msg:${first.messageIdHex}")
                controller.upsertProjectedRecord(first)
                controller.publishTimelineFromIndexes()
                val firstRowBefore = controller.timeline.single()
                assertEquals("optimistic-alias-1", firstRowBefore.presentationId)

                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(first, second), hasMoreBefore = false, hasMoreAfter = false),
                    replaceWindow = false,
                    updatePagination = true,
                )
                assertEquals(TimelinePublishMode.TAIL_APPEND, controller.lastTimelinePublishMode)
                assertSame(firstRowBefore, controller.timeline[0])
                assertEquals(
                    listOf(
                        "optimistic-alias-1" to first.messageIdHex,
                        "msg:${second.messageIdHex}" to second.messageIdHex,
                    ),
                    controller.publishedTimelineAnchorKeys,
                )
                assertTrue(controller.foregroundSweepExpiryRows().isEmpty())
                assertFalse(controller.shouldRunForegroundSweepAfterWake(wakeSignalReceived = true))
            }
        }

    /**
     * Metadata-only edits (such as updated edit summary or import provenance with unchanged
     * plaintext) commit on `EXTEND` with exact timeline parity against a full `REPLACE`.
     */
    @Test
    fun metadataOnlyEditAndImportMetadataMatchReplaceOnExtend() =
        runBlocking {
            val base = hydratedRecord(hexId(1), 10uL, "same text")
            val importSource = HistoryImportSourceFfi("slot", "Mac")
            val edited =
                base.copy(
                    edit =
                        TimelineEditSummaryFfi(
                            latestEditMessageIdHex = hexId(99),
                            editedAt = 25uL,
                            editCount = 2uL,
                        ),
                    importedFrom = importSource,
                )
            var extendedResult: TimelineMessage? = null
            withSeededController(listOf(base)) { extendController ->
                extendController.applyTimelinePage(
                    TimelinePageFfi(listOf(edited), hasMoreBefore = false, hasMoreAfter = false),
                    replaceWindow = false,
                    updatePagination = true,
                )
                extendedResult = extendController.timeline.single()
            }
            var replacedResult: TimelineMessage? = null
            withSeededController(listOf(base)) { replaceController ->
                replaceController.applyTimelinePage(
                    TimelinePageFfi(listOf(edited), hasMoreBefore = false, hasMoreAfter = false),
                    replaceWindow = true,
                    updatePagination = true,
                )
                replacedResult = replaceController.timeline.single()
            }
            assertEquals(replacedResult?.projected?.edit, extendedResult?.projected?.edit)
            assertEquals(importSource, extendedResult?.projected?.importedFrom)
            assertEquals(replacedResult?.projected?.importedFrom, extendedResult?.projected?.importedFrom)
            assertEquals(replacedResult?.record, extendedResult?.record)
        }

    /**
     * Markdown hydration falls back to full publication whenever `upsertProjectedRecord` removes an
     * invalidated duplicate send, preventing a removed row from being republished.
     */
    @Test
    fun markdownHydrationRemovesInvalidatedDuplicateAndFallsBackToFullPublish() =
        runBlocking {
            val valid =
                timelineRecord(hexId(1), 10uL, "duplicate body").copy(
                    direction = "sent",
                    recipientConfirmed = false,
                    invalidationStatus = null,
                )
            val invalidated =
                timelineRecord(hexId(2), 20uL, "duplicate body").copy(
                    direction = "sent",
                    recipientConfirmed = false,
                    invalidationStatus = "local_publish_failed",
                )
            withSeededController(listOf(valid, invalidated)) { controller ->
                assertEquals(
                    listOf(valid.messageIdHex, invalidated.messageIdHex),
                    controller.timeline.map { it.record.messageIdHex },
                )
                val hydratedValid = hydratedRecord(valid.messageIdHex, 10uL, "duplicate body")
                controller.applyHydratedTimelineMarkdown(listOf(hydratedValid))

                assertEquals(TimelinePublishMode.FULL, controller.lastTimelinePublishMode)
                assertEquals(
                    listOf(valid.messageIdHex),
                    controller.timeline.map { it.record.messageIdHex },
                )
                assertEquals(controller.timelineOrder.size, controller.timeline.size)
            }
        }

    /**
     * Steady-state Markdown hydration replaces only the hydrated row via structural sharing,
     * preserving unchanged row instances and detached anchor keys.
     */
    @Test
    fun markdownHydrationReplacesRowInPlaceViaStructuralSharing() =
        runBlocking {
            val first = hydratedRecord(hexId(1), 10uL, "already hydrated")
            val second = timelineRecord(hexId(2), 20uL, "needs hydration")
            withSeededController(listOf(first, second)) { controller ->
                val row0Before = controller.timeline[0]
                val anchorsBefore = controller.publishedTimelineAnchorKeys
                val hydratedSecond = hydratedRecord(second.messageIdHex, 20uL, "needs hydration")

                controller.applyHydratedTimelineMarkdown(listOf(hydratedSecond))

                assertEquals(TimelinePublishMode.HYDRATED_IN_PLACE, controller.lastTimelinePublishMode)
                assertSame(row0Before, controller.timeline[0])
                assertSame(anchorsBefore, controller.publishedTimelineAnchorKeys)
                assertTrue(
                    controller.timeline[1]
                        .projected
                        ?.contentTokens
                        ?.blocks
                        ?.isNotEmpty() == true,
                )
            }
        }

    /**
     * `PersistentTimelineList` and `PersistentOverlayMap` preserve exact semantics across chunk
     * boundaries, structural replacements, and off-main overlay compaction.
     */
    @Test
    fun persistentTimelineListAndOverlayMapHandleBoundariesAndCompaction() {
        var list = PersistentTimelineList.empty<Int>()
        for (i in 0 until 1030) {
            list = list.append(i)
        }
        assertEquals(1030, list.size)
        for (i in 0 until 1030) {
            assertEquals(i, list[i])
        }
        val replaced = list.withReplaced(0, -1).withReplaced(32, -32).withReplaced(1024, -1024)
        assertEquals(-1, replaced[0])
        assertEquals(-32, replaced[32])
        assertEquals(-1024, replaced[1024])
        assertEquals(0, list[0])
        assertEquals(32, list[32])
        assertEquals(1024, list[1024])
        assertEquals((0 until 1030).toList(), PersistentTimelineList.from((0 until 1030).toList()))

        val base = (0 until 50).associate { "k$it" to it }
        var map = PersistentOverlayMap.copyOf(base)
        for (i in 50 until 76) {
            map = map.withPutAll(mapOf("k$i" to i))
        }
        assertTrue(map.needsCompaction)
        assertEquals(76, map.size)
        assertEquals(75, map["k75"])
        val compacted = map.compact()
        assertFalse(compacted.needsCompaction)
        assertEquals(76, compacted.size)
        assertEquals(map.entries.associate { it.key to it.value }, compacted.entries.associate { it.key to it.value })
    }

    /**
     * `prepareWindowFrameDelta` isolates changed reaction tallies, mention classifications, and
     * reactors off the main thread so unchanged rows are untouched on steady-state arrivals.
     */
    @Test
    fun prepareWindowFrameDeltaIsolatesChangedEntriesOnly() {
        val emptyReaction = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL)
        val likedReaction =
            ConversationReactionsFfi(
                1uL,
                1uL,
                listOf(ConversationReactionFfi("👍", 1uL, listOf("reactor-1"), false, null)),
                0uL,
            )

        fun ref(
            id: String,
            reactions: ConversationReactionsFfi,
            mentionsViewer: Boolean,
        ) = ConversationMessageReferencesFfi(
            messageIdHex = id,
            sender = "sender",
            replyAuthor = null,
            mentions = emptyList(),
            mentionsTruncated = false,
            mentionsViewer = mentionsViewer,
            replyMentions = emptyList(),
            replyMentionsTruncated = false,
            system = null,
            reactions = reactions,
        )
        val prevRefs = mapOf(hexId(1) to ref(hexId(1), emptyReaction, false))
        val nextRefs =
            mapOf(
                hexId(1) to ref(hexId(1), emptyReaction, false),
                hexId(2) to ref(hexId(2), likedReaction, true),
            )
        val delta = prepareWindowReferenceDelta(prevRefs, nextRefs)
        assertEquals(setOf(hexId(2)), delta.reactionReferenceChanges)
        assertEquals(mapOf(hexId(2) to true), delta.changedMentionsViewer)
        assertEquals(listOf("reactor-1"), delta.newReactors)
    }

    /**
     * Mutating `timelineItemsById` while publication is suppressed must not flip the scan guards
     * for the still-published `timeline` snapshot.
     */
    @Test
    fun publishedScanGuardsStayCoupledToPublishedTimelineWhileSuppressed() =
        runBlocking {
            val plain = hydratedRecord(hexId(1), 10uL, "plain")
            val hiddenEdit = hydratedRecord(hexId(2), 20uL, "edit").copy(kind = 1009uL)
            val expiring = hydratedRecord(hexId(3), 30uL, "exp").copy(retentionExpiresAt = 999_999_999_999uL)
            withSeededController(listOf(plain, hiddenEdit, expiring)) { controller ->
                assertTrue(controller.timelineMayContainHiddenRows)
                assertTrue(controller.timelineMayHaveRetentionExpiries)
                controller.coalesceTimelinePublishes {
                    controller.timelineItemsById.remove("msg:${hiddenEdit.messageIdHex}")
                    controller.timelineItemsById.remove("msg:${expiring.messageIdHex}")
                    controller.publishTimelineFromIndexes()
                    assertEquals(0, controller.timelineItemsById.maybeHiddenRowCount)
                    assertEquals(0, controller.timelineItemsById.localExpiryDeadlineCount)
                    // Still-published snapshot must keep both guards true until republish.
                    assertTrue(controller.timelineMayContainHiddenRows)
                    assertTrue(controller.timelineMayHaveRetentionExpiries)
                }
                // After suppression exits and republishes, both guards reflect the new snapshot.
                assertFalse(controller.timelineMayContainHiddenRows)
                assertFalse(controller.timelineMayHaveRetentionExpiries)
            }
        }

    /**
     * Zero-copy timeline views preserve exact list equality and random access while skipping O(N)
     * filtering and expiry scans when no hidden rows or deadlines exist.
     */
    @Test
    fun timelineViewsMatchEagerListsAndShortCircuitWhenClean() {
        val plain = projectedMessage(hydratedRecord(hexId(1), 10uL, "hello"), authoritativeOrder = 1uL)
        val expiring =
            projectedMessage(
                hydratedRecord(hexId(2), 20uL, "ephemeral").copy(retentionExpiresAt = 999uL),
                authoritativeOrder = 2uL,
            )
        val editRow =
            projectedMessage(
                hydratedRecord(hexId(3), 30uL, "edit").copy(kind = 1009uL),
                authoritativeOrder = 3uL,
            )
        val rows = listOf(plain, expiring, editRow)
        val clean = listOf(plain, expiring)

        val publishedAnchors =
            PersistentTimelineList.from(clean.map { it.presentationId to it.record.messageIdHex })

        assertSame(clean, visibleConversationTimeline(clean, mayContainHiddenRows = false))
        assertEquals(clean, visibleConversationTimeline(rows, mayContainHiddenRows = true))
        assertSame(
            publishedAnchors,
            timelineAnchorKeys(clean, publishedAnchors, mayContainHiddenRows = false),
        )
        assertEquals(
            clean.map { it.presentationId to it.record.messageIdHex },
            timelineAnchorKeys(clean, emptyList(), mayContainHiddenRows = true),
        )
        assertEquals(
            clean.asReversed().map { it.presentationId },
            reversedPresentationKeysFromAnchors(publishedAnchors),
        )
        assertEquals(emptyList<ULong>(), timelineRetentionExpiries(listOf(plain), mayHaveExpiries = false))
        assertEquals(listOf(999uL), timelineRetentionExpiries(clean, mayHaveExpiries = true))
    }

    private fun hexId(index: Int): String = index.toString(16).padStart(64, '0')

    private fun hydratedRecord(
        id: String,
        timelineAt: ULong,
        plaintext: String,
        sender: String = "sender-1",
    ): TimelineMessageRecordFfi =
        timelineRecord(id, timelineAt, plaintext).copy(
            sender = sender,
            contentTokens =
                StateRecords.markdown(
                    blocks = listOf(MarkdownBlockFfi.Paragraph(listOf(MarkdownInlineFfi.Text(plaintext)))),
                ),
        )

    private fun projectedMessage(
        record: TimelineMessageRecordFfi,
        authoritativeOrder: ULong?,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:${record.messageIdHex}",
            record = TimelineProjector.toAppMessageRecord(record),
            status = MessageStatus.Sent,
            projected = record,
            authoritativeOrder = authoritativeOrder,
        )

    private suspend fun withSeededController(
        seed: List<TimelineMessageRecordFfi>,
        block: suspend (ConversationController) -> Unit,
    ) {
        val page = TimelinePageFfi(seed, hasMoreBefore = false, hasMoreAfter = false)
        val subscription = ScriptedConversationTimelineSubscription(snapshotPage = page)
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            shadowOf(Looper.getMainLooper()).idle()
            controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true)
            block(controller)
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }
}
