package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.ui.conversation.timelineAnchorKeyView
import dev.ipf.whitenoise.android.ui.conversation.timelinePresentationKeyView
import dev.ipf.whitenoise.android.ui.conversation.timelineRetentionExpiries
import dev.ipf.whitenoise.android.ui.conversation.visibleConversationTimeline
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
     * Tail-first read anchor and unread counting match across empty, head, middle, tail, and
     * missing-anchor positions.
     */
    @Test
    fun tailFirstReadAnchorAndUnreadCountingMatchAcrossPositions() {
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
     * `warmLaterPageEventCards` skips rescanning unchanged card-free rows across arrivals while
     * still re-scanning an edited message whose new plaintext introduces a Nostr event reference.
     */
    @Test
    fun laterPageEventCardWarmSkipsUnchangedRowsAndRescansEditedEventCard() =
        runBlocking {
            val plain = hydratedRecord(hexId(1), 10uL, "plain message without cards")
            val shown = linkedMapOf(plain.messageIdHex to plain)
            var currentPage = TimelinePageFfi(listOf(plain), hasMoreBefore = false, hasMoreAfter = false)
            withSeededController(listOf(plain)) { controller ->
                val presentation =
                    ConversationEventCardPresentation(
                        appState = controller.appState,
                        conversationAccountRef = controller.boundAccountRef,
                        currentScope = { controller.conversationScope },
                        latestInstalledPage = { currentPage },
                        shownRecords = { shown },
                        initialPresentationReady = { true },
                    )
                // First pass caches the plain row as card-free; second pass stays a fast no-op.
                assertSame(currentPage, presentation.warmLaterPageEventCards(currentPage))
                assertSame(currentPage, presentation.warmLaterPageEventCards(currentPage))

                // Editing the same message id to introduce a nostr event reference must bypass the cache.
                val editedWithCard =
                    timelineRecord(
                        plain.messageIdHex,
                        10uL,
                        "check nostr:nevent1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqq8p8q0q",
                    )
                val editedPage = TimelinePageFfi(listOf(editedWithCard), hasMoreBefore = false, hasMoreAfter = false)
                currentPage = editedPage
                val warmed = presentation.warmLaterPageEventCards(editedPage)
                assertEquals(plain.messageIdHex, warmed.messages.single().messageIdHex)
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

        assertSame(clean, visibleConversationTimeline(clean, mayContainHiddenRows = false))
        assertEquals(clean, visibleConversationTimeline(rows, mayContainHiddenRows = true))
        assertEquals(clean.map { it.presentationId }, timelinePresentationKeyView(clean))
        assertEquals(clean.map { it.presentationId to it.record.messageIdHex }, timelineAnchorKeyView(clean))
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
