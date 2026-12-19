package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ConversationMessageReferencesFfi
import dev.ipf.marmotkit.ConversationReactionsFfi
import dev.ipf.marmotkit.HistoryImportProvenanceFfi
import dev.ipf.marmotkit.HistoryImportSourceFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.ui.conversation.ConversationArrivalBaseline
import dev.ipf.whitenoise.android.ui.conversation.conversationAppendedRows
import dev.ipf.whitenoise.android.ui.conversation.timelineAnchorKeys
import dev.ipf.whitenoise.android.ui.conversation.timelineContainsPresentationIdFromTail
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Complexity, immutability, eviction, and isolated-field guards for the O(delta) EXTEND timeline
 * apply pipeline (#4944).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TimelineIncrementalApplyComplexityTest {
    /**
     * [PersistentTimelineList.equals] skips shared subtrees and compares modified tail leaves
     * first so Compose state equality during tail hydration stays O(1) at 50 and 200 rows.
     */
    @Test
    fun persistentTimelineListEqualsDetectsTailChangeInConstantElementComparisons() {
        var comparisons = 0

        class CountingBox(
            val value: Int,
        ) {
            override fun equals(other: Any?): Boolean {
                comparisons += 1
                return other is CountingBox && value == other.value
            }

            override fun hashCode(): Int = value
        }

        fun measureTailReplaceComparisons(size: Int): Pair<Int, Int> {
            val base = PersistentTimelineList.from((0 until size).map { CountingBox(it) })
            val modifiedTail = base.withReplaced(size - 1, CountingBox(-1))
            val equalTailCopy = base.withReplaced(size - 1, CountingBox(size - 1))

            comparisons = 0
            assertNotEquals(base, modifiedTail)
            val mismatchCalls = comparisons

            comparisons = 0
            assertEquals(base, equalTailCopy)
            val equalLeafCalls = comparisons

            return mismatchCalls to equalLeafCalls
        }

        val (mismatch50, equal50) = measureTailReplaceComparisons(50)
        val (mismatch200, equal200) = measureTailReplaceComparisons(200)

        assertEquals("tail mismatch should stop on the last element at 50 rows", 1, mismatch50)
        assertEquals("tail mismatch should stop on the last element at 200 rows", 1, mismatch200)
        assertTrue("equal leaf comparison at 50 rows should stay bounded (<= 32), got $equal50", equal50 <= 32)
        assertTrue("equal leaf comparison at 200 rows should stay bounded (<= 32), got $equal200", equal200 <= 32)
        // Standard List.equals compatibility with ordinary ArrayList.
        val persistent = PersistentTimelineList.from(listOf("a", "b", "c"))
        assertEquals(listOf("a", "b", "c"), persistent)
        assertEquals(persistent, listOf("a", "b", "c"))
    }

    /**
     * [PersistentOverlayMap] exposes strictly read-only entries and compacts immediately when
     * overwriting a base key so superseded plaintext records are never retained in `base`.
     */
    @Test
    fun persistentOverlayMapIsStrictlyImmutableAndDropsSupersededBaseValues() {
        val originalSecret = "superseded-secret-plaintext"
        val base = PersistentOverlayMap.copyOf(mapOf("m1" to originalSecret, "m2" to "keep"))
        // Pure append stays in overlay; entries cannot be mutated through Map.Entry.
        val appended = base.withPutAll(mapOf("m3" to "new-row"))
        assertEquals(3, appended.size)
        appended.entries.forEach { entry ->
            assertFalse(
                "overlay entries must never expose MutableMap.MutableEntry",
                entry is MutableMap.MutableEntry<*, *>,
            )
        }
        // Overwriting a base key compacts immediately so `originalSecret` is no longer held in `base`.
        val overwritten = appended.withPutAll(mapOf("m1" to "redacted"))
        assertEquals("redacted", overwritten["m1"])
        assertEquals("keep", overwritten["m2"])
        assertEquals("new-row", overwritten["m3"])

        val baseField = PersistentOverlayMap::class.java.getDeclaredField("base").apply { isAccessible = true }
        val overlayField = PersistentOverlayMap::class.java.getDeclaredField("overlay").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val internalBase = baseField.get(overwritten) as Map<String, String>

        @Suppress("UNCHECKED_CAST")
        val internalOverlay = overlayField.get(overwritten) as Map<String, String>
        assertTrue("overwrite of base key must compact overlay", internalOverlay.isEmpty())
        assertFalse(
            "superseded plaintext must not linger in base map",
            internalBase.values.contains(originalSecret),
        )
    }

    /**
     * Tail-first arrival helpers (`noteRendered`, `timelineContainsPresentationIdFromTail`, and
     * `conversationAppendedRows`) inspect a constant number of tail rows at 50 and 200 rows.
     */
    @Test
    fun tailFirstArrivalAndAppendHelpersScaleIndependentlyOfTimelineSize() {
        fun measureTailOps(size: Int): Pair<Int, Int> {
            val rows =
                (1..size).map { i ->
                    projectedMessage(hydratedRecord(hexId(i), i.toULong(), "m$i"), i.toULong())
                }
            val nextRow =
                projectedMessage(
                    hydratedRecord(hexId(size + 1), (size + 1).toULong(), "tail"),
                    (size + 1).toULong(),
                )
            val prevAnchor = rows.last().presentationId

            var reads = 0
            val countingList =
                object : AbstractList<TimelineMessage>(), RandomAccess {
                    private val delegate = rows + nextRow
                    override val size: Int get() = delegate.size

                    override fun get(index: Int): TimelineMessage {
                        reads += 1
                        return delegate[index]
                    }
                }
            assertTrue(timelineContainsPresentationIdFromTail(countingList, prevAnchor))
            val containsReads = reads

            reads = 0
            val appended = conversationAppendedRows(countingList, prevAnchor) { false }
            val appendedReads = reads
            assertEquals(listOf(nextRow.record.messageIdHex), appended.map { it.messageId })

            // Verify ConversationArrivalBaseline.noteRendered stays incremental on same-lineage UniqueTimelineList.
            val unique = UniqueTimelineList.from(rows)
            val baseline = ConversationArrivalBaseline()
            baseline.markAllRendered(unique, reachesLiveTail = true)
            val extended = unique.appendAll(listOf(nextRow))
            baseline.noteRendered(extended, prevAnchor)
            val arrivals = baseline.follow(extended, prevAnchor, reachesLiveTail = true) { false }
            assertEquals(listOf(nextRow.presentationId), arrivals.map { it.presentationId })

            return containsReads to appendedReads
        }

        val (contains50, append50) = measureTailOps(50)
        val (contains200, append200) = measureTailOps(200)
        assertEquals(contains50, contains200)
        assertEquals(append50, append200)
        assertTrue("tail contains should touch only the tail delta, got $contains200", contains200 <= 2)
        assertTrue("tail append slice should touch only the tail delta, got $append200", append200 <= 3)
    }

    /**
     * Sliding past [MAX_RETAINED_TIMELINE_ROWS] evicts the oldest rows and prunes their
     * `retainedMentionsViewer` entries, read anchors, and cached index snapshot entries.
     */
    @Test
    fun slidingPastRetentionCapPrunesRetainedMentionsAndEvictedIndexEntries() =
        runBlocking {
            val total = MAX_RETAINED_TIMELINE_ROWS
            val seed = (1..total).map { i -> hydratedRecord(hexId(i), i.toULong(), "m$i") }
            val oldestId = hexId(1)
            val newestSeedId = hexId(total)
            withSeededController(seed) { controller ->
                val initialFrame = mentionFrame(oldestId, newestSeedId)
                controller.installWindowFrame(initialFrame)
                assertEquals(true, controller.window.mentionsViewer(oldestId))
                assertEquals(true, controller.window.mentionsViewer(newestSeedId))

                // Apply an extending live window covering rows 402..601 so row 1 is evicted by retention cap.
                val arrivedId = hexId(total + 1)
                val nextWindowRows =
                    ((total - 198)..(total + 1)).map { i -> hydratedRecord(hexId(i), i.toULong(), "m$i") }
                val nextPage = TimelinePageFfi(nextWindowRows, hasMoreBefore = true, hasMoreAfter = false)
                val nextFrame = mentionFrame(newestSeedId, arrivedId)
                controller.applyTimelinePage(nextPage, replaceWindow = false, updatePagination = true)
                controller.installWindowFrame(
                    frame = nextFrame,
                    previousFrame = initialFrame,
                    preparedDelta = prepareWindowFrameDelta(initialFrame, nextFrame),
                    pruneRetained = false,
                    evictedMessageIds = listOf(oldestId),
                )
                assertEquals(MAX_RETAINED_TIMELINE_ROWS, controller.timeline.size)
                assertFalse("evicted row must leave timelineRecords", controller.timelineRecords.containsKey(oldestId))
                assertNotEquals(
                    "evicted row must be pruned from retainedMentionsViewer",
                    true,
                    controller.window.mentionsViewer(oldestId),
                )
                assertEquals(true, controller.window.mentionsViewer(newestSeedId))
                assertEquals(true, controller.window.mentionsViewer(arrivedId))
                assertFalse(
                    "cached index snapshot must not retain evicted row",
                    controller.currentImmutableShownRecords().containsKey(oldestId),
                )
            }
        }

    /**
     * Changing only `importedFrom` or only `historyImportProvenance` on an overlapping row marks
     * it render-unequal and reprojects it during `EXTEND` even when content and `edit` are unchanged.
     */
    @Test
    fun isolatedImportMetadataChangesTriggerReprojectionOnExtend() {
        val baseRecord = hydratedRecord(hexId(1), 10uL, "hello")
        val onlyImportedFromChanged =
            baseRecord.copy(importedFrom = HistoryImportSourceFfi(deviceSlotIdHex = "slot-1", deviceLabel = "Mac"))
        assertFalse(
            "changing only importedFrom must not compare render-equal",
            timelineRecordsRenderEqual(baseRecord, onlyImportedFromChanged),
        )

        val onlyProvenanceChanged =
            baseRecord.copy(historyImportProvenance = HistoryImportProvenanceFfi.Device("slot-1"))
        assertFalse(
            "changing only historyImportProvenance must not compare render-equal",
            timelineRecordsRenderEqual(baseRecord, onlyProvenanceChanged),
        )

        val snapshot =
            WindowApplySnapshot(
                heldRecords = listOf(baseRecord),
                pendingProjectionIds = emptySet(),
                heldOrder = mapOf(baseRecord.messageIdHex to 1uL),
                unprojectedRecordIds = emptySet(),
            )
        val importedPrepared =
            prepareWindowApply(
                page = TimelinePageFfi(listOf(onlyImportedFromChanged), false, false),
                snapshot = snapshot,
                replaceWindow = false,
            )
        assertEquals(WindowApplyMode.EXTEND, importedPrepared.mode)
        assertEquals(
            setOf(baseRecord.messageIdHex),
            importedPrepared.rowsNeedingProjection.map { it.record.messageIdHex }.toSet(),
        )

        val provenancePrepared =
            prepareWindowApply(
                page = TimelinePageFfi(listOf(onlyProvenanceChanged), false, false),
                snapshot = snapshot,
                replaceWindow = false,
            )
        assertEquals(WindowApplyMode.EXTEND, provenancePrepared.mode)
        assertEquals(
            setOf(baseRecord.messageIdHex),
            provenancePrepared.rowsNeedingProjection.map { it.record.messageIdHex }.toSet(),
        )
    }

    /**
     * [timelineAnchorKeys] refuses the controller's published shortcut when passed a different
     * [List] instance than [ConversationController.timeline].
     */
    @Test
    fun timelineAnchorKeysRejectsStaleListInstanceEvenWhenNoHiddenRows() =
        runBlocking {
            val seed =
                listOf(
                    hydratedRecord(hexId(1), 10uL, "a"),
                    hydratedRecord(hexId(2), 20uL, "b"),
                )
            withSeededController(seed) { controller ->
                assertFalse(controller.timelineMayContainHiddenRows)
                val differentInstance = controller.timeline.asReversed().toList()
                val keys = timelineAnchorKeys(differentInstance, controller)
                assertNotSame(controller.publishedTimelineAnchorKeys, keys)
                assertEquals(
                    differentInstance.map { it.presentationId to it.record.messageIdHex },
                    keys,
                )
            }
        }

    private fun hexId(index: Int): String = index.toString(16).padStart(64, '0')

    private fun mentionFrame(vararg mentionedIds: String): ConversationWindowFrame {
        val emptyReactions = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL)
        return MarmotWindowTestFakes
            .conversationFrame("test")
            .copy(references = mentionedIds.associateWith { mentionRef(it, mentionsViewer = true, emptyReactions) })
    }

    private fun mentionRef(
        id: String,
        mentionsViewer: Boolean,
        reactions: ConversationReactionsFfi,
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

    private fun hydratedRecord(
        id: String,
        timelineAt: ULong,
        plaintext: String,
    ): TimelineMessageRecordFfi =
        timelineRecord(id, timelineAt, plaintext).copy(
            sender = "sender-1",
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
