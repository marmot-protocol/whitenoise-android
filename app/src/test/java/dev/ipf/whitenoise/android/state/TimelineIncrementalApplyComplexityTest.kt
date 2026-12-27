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
import dev.ipf.whitenoise.android.ui.conversation.indexOfMessageIdFromTail
import dev.ipf.whitenoise.android.ui.conversation.timelineAnchorKeys
import dev.ipf.whitenoise.android.ui.conversation.timelineContainsPresentationIdFromTail
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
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
     * [PersistentOverlayMap] exposes strictly read-only entries matching JDK [Map.Entry] equality
     * and hashing, and compacts immediately on base-key overwrite so superseded plaintext is dropped.
     */
    @Test
    fun persistentOverlayMapMatchesMapContractAndDropsSupersededBaseValues() {
        val originalSecret = "superseded-secret-plaintext"
        val base = PersistentOverlayMap.copyOf(mapOf("m1" to originalSecret, "m2" to "keep"))
        val appended = base.withPutAll(mapOf("m3" to "new-row"))
        val expectedAppended = mapOf("m1" to originalSecret, "m2" to "keep", "m3" to "new-row")
        assertEquals(expectedAppended, appended)
        assertEquals(expectedAppended.entries, appended.entries)
        assertEquals(expectedAppended.entries.hashCode(), appended.entries.hashCode())
        appended.entries.forEach { entry ->
            assertThrows(UnsupportedOperationException::class.java) {
                @Suppress("UNCHECKED_CAST")
                (entry as MutableMap.MutableEntry<String, String>).setValue("mutated")
            }
        }

        val overwritten = appended.withPutAll(mapOf("m1" to "redacted"))
        val expectedOverwritten = mapOf("m1" to "redacted", "m2" to "keep", "m3" to "new-row")
        assertEquals(expectedOverwritten, overwritten)
        assertEquals(expectedOverwritten.entries, overwritten.entries)
        assertEquals(expectedOverwritten.entries.hashCode(), overwritten.entries.hashCode())

        val baseField = PersistentOverlayMap::class.java.getDeclaredField("base").apply { isAccessible = true }
        val overlayField = PersistentOverlayMap::class.java.getDeclaredField("overlay").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val internalBase = baseField.get(overwritten) as Map<String, String>

        @Suppress("UNCHECKED_CAST")
        val internalOverlay = overlayField.get(overwritten) as Map<String, String>
        assertTrue("overwrite of base key must compact overlay", internalOverlay.isEmpty())
        assertFalse("superseded plaintext must not linger in base", internalBase.values.contains(originalSecret))
    }

    /**
     * Tail-first arrival, landing, and index helpers (`noteRendered`, `indexOfMessageIdFromTail`,
     * `timelineContainsPresentationIdFromTail`, and `conversationAppendedRows`) scale in O(delta)
     * across 50 and 200 rows.
     */
    @Test
    fun tailFirstArrivalAndAppendHelpersScaleIndependentlyOfTimelineSize() {
        fun measureTailOps(size: Int): IntArray {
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
            assertEquals(size, indexOfMessageIdFromTail(countingList, nextRow.record.messageIdHex))
            val messageIdReads = reads

            reads = 0
            val appended = conversationAppendedRows(countingList, prevAnchor) { false }
            val appendedReads = reads
            assertEquals(listOf(nextRow.record.messageIdHex), appended.map { it.messageId })

            // Verify noteRendered does not re-scan 0..lastObservedSize-1 on same-lineage appends.
            val unique = UniqueTimelineList.from(rows)
            val baseline = ConversationArrivalBaseline()
            baseline.markAllRendered(unique, reachesLiveTail = true)
            val renderedField =
                ConversationArrivalBaseline::class.java.getDeclaredField("renderedIds").apply { isAccessible = true }

            @Suppress("UNCHECKED_CAST")
            val renderedIds = renderedField.get(baseline) as MutableSet<String>
            renderedIds.clear()
            val extended = unique.appendAll(listOf(nextRow))
            baseline.noteRendered(extended, prevAnchor)
            val noteRenderedAdded = renderedIds.size

            return intArrayOf(containsReads, messageIdReads, appendedReads, noteRenderedAdded)
        }

        val m50 = measureTailOps(50)
        val m200 = measureTailOps(200)
        assertEquals(m50[0], m200[0])
        assertEquals(m50[1], m200[1])
        assertEquals(m50[2], m200[2])
        assertEquals("noteRendered must not rescan prior rows on same-lineage append", 0, m200[3])
        assertTrue("tail contains should touch only the tail delta, got ${m200[0]}", m200[0] <= 2)
        assertTrue("tail message-id lookup should touch only the tail delta, got ${m200[1]}", m200[1] <= 1)
        assertTrue("tail append slice should touch only the tail delta, got ${m200[2]}", m200[2] <= 3)
    }

    /**
     * Sliding past [MAX_RETAINED_TIMELINE_ROWS] through the real [ConversationController.applyTimelinePage]
     * commit path evicts the oldest rows and prunes their `retainedMentionsViewer`, read anchors,
     * and cached index snapshot entries.
     */
    @Test
    fun slidingPastRetentionCapPrunesRetainedMentionsReadAnchorsAndCachedIndex() =
        runBlocking {
            val total = MAX_RETAINED_TIMELINE_ROWS
            val seed = (1..total).map { i -> hydratedRecord(hexId(i), i.toULong(), "m$i") }
            val oldestId = hexId(1)
            val newestSeedId = hexId(total)
            val arrivedId = hexId(total + 1)
            val nextWindowRows =
                ((total - 198)..(total + 1)).map { i -> hydratedRecord(hexId(i), i.toULong(), "m$i") }
            val nextPage = TimelinePageFfi(nextWindowRows, hasMoreBefore = true, hasMoreAfter = false)
            withSeededController(seed) { controller ->
                // Seed oldestId in retainedMentionsViewer by advancing frame away while row 1 stays retained.
                controller.installWindowFrame(mentionFrame(oldestId, newestSeedId))
                controller.installWindowFrame(mentionFrame(newestSeedId))
                controller.readAnchoredAtSeconds[oldestId] = 100uL
                assertEquals(true, controller.window.mentionsViewer(oldestId))
                assertTrue(controller.readAnchoredAtSeconds.containsKey(oldestId))

                controller.applyTimelinePage(nextPage, replaceWindow = false, updatePagination = true)

                assertEquals(MAX_RETAINED_TIMELINE_ROWS, controller.timeline.size)
                assertFalse("evicted row must leave timelineRecords", controller.timelineRecords.containsKey(oldestId))
                assertFalse(
                    "evicted row must leave readAnchoredAtSeconds",
                    controller.readAnchoredAtSeconds.containsKey(oldestId),
                )
                assertNotEquals(
                    "evicted row must be pruned from retainedMentionsViewer",
                    true,
                    controller.window.mentionsViewer(oldestId),
                )
                assertEquals(true, controller.window.mentionsViewer(newestSeedId))
                assertFalse(
                    "cached index snapshot must not retain evicted row",
                    controller.currentImmutableShownRecords().containsKey(oldestId),
                )
                assertTrue(controller.timelineRecords.containsKey(arrivedId))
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
        assertFalse(timelineRecordsRenderEqual(baseRecord, onlyImportedFromChanged))

        val onlyProvenanceChanged =
            baseRecord.copy(historyImportProvenance = HistoryImportProvenanceFfi.Device("slot-1"))
        assertFalse(timelineRecordsRenderEqual(baseRecord, onlyProvenanceChanged))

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

    /**
     * Exact-id optimistic reconciliation preserves the confirmed message's live read anchor and
     * retention hint, while distinct temp-id reconciliation and retry settlement remove the retired
     * temporary anchors.
     */
    @Test
    fun reconcilePreservesExactIdAnchorsAndClearsTempIdAnchors() =
        runBlocking {
            val confirmedId = hexId(10)
            val tempId = "optimistic-temp-10"
            val retryTempId = "optimistic-retry-11"
            val retryConfirmedRecord = hydratedRecord(hexId(11), 30uL, "retried")
            withSeededController(listOf(hydratedRecord(hexId(1), 10uL, "seed"))) { controller ->
                controller.group = controller.group.copy(disappearingMessageSecs = 45uL)

                controller.readAnchoredAtSeconds[confirmedId] = 100uL
                controller.retentionAtSendByMessageId[confirmedId] = 30uL
                controller.retireReconciledOptimistic("msg:$confirmedId", confirmedId, confirmedId)
                assertEquals(100uL, controller.readAnchoredAtSeconds[confirmedId])
                assertEquals(30uL, controller.retentionAtSendByMessageId[confirmedId])

                controller.readAnchoredAtSeconds[tempId] = 101uL
                controller.retentionAtSendByMessageId[tempId] = 30uL
                controller.retireReconciledOptimistic("msg:$tempId", tempId, confirmedId)
                assertFalse(controller.readAnchoredAtSeconds.containsKey(tempId))
                assertFalse(controller.retentionAtSendByMessageId.containsKey(tempId))

                controller.readAnchoredAtSeconds[retryTempId] = 102uL
                controller.retentionAtSendByMessageId[retryTempId] = 45uL
                controller.settleRetryFromCommittedProjection("msg:$retryTempId", retryTempId, retryConfirmedRecord)
                assertFalse(controller.readAnchoredAtSeconds.containsKey(retryTempId))
                assertFalse(controller.retentionAtSendByMessageId.containsKey(retryTempId))
                assertEquals(45uL, controller.retentionAtSendByMessageId[retryConfirmedRecord.messageIdHex])
            }
        }

    /**
     * A window that changes no row, like the one after a read mark, publishes nothing at any size, so the anchors and
     * the first unread row behind the divider stay put. The rest of the commit still runs.
     */
    @Test
    fun unchangedWindowPublishesNothingAtAnySize() =
        runBlocking {
            for (size in listOf(50, 200, MAX_RETAINED_TIMELINE_ROWS)) {
                val rows = (1..size).map { i -> hydratedRecord(hexId(i), i.toULong(), "m$i") }
                withSeededController(rows) { controller ->
                    val shown = controller.timeline
                    val anchors = controller.publishedTimelineAnchorKeys
                    val flags = controller.publishedTimelineScanFlags
                    val firstUnread = controller.firstUnreadTimelineIndex(3)
                    var commits = 0

                    repeat(2) {
                        controller.applyTimelinePage(
                            TimelinePageFfi(rows, hasMoreBefore = true, hasMoreAfter = false),
                            replaceWindow = false,
                            updatePagination = true,
                            onCommitted = { commits += 1 },
                        )
                    }

                    assertSame("publications at $size", flags, controller.publishedTimelineScanFlags)
                    assertSame(shown, controller.timeline)
                    assertSame(anchors, controller.publishedTimelineAnchorKeys)
                    assertEquals(firstUnread, controller.firstUnreadTimelineIndex(3))
                    assertEquals(2, commits)
                    assertTrue(controller.hasMoreBefore)

                    val changed = rows.dropLast(1) + hydratedRecord(hexId(size), size.toULong(), "changed")
                    controller.applyTimelinePage(
                        TimelinePageFfi(changed, hasMoreBefore = true, hasMoreAfter = false),
                        replaceWindow = false,
                        updatePagination = true,
                    )
                    val newest = controller.timeline.last()
                    assertEquals("changed", newest.record.plaintext)
                }
            }
        }

    /** Formats a deterministic 64-hex message id. */
    private fun hexId(index: Int): String = index.toString(16).padStart(64, '0')

    /** Builds a [ConversationWindowFrame] marking [mentionedIds] as mentioning the viewer. */
    private fun mentionFrame(vararg mentionedIds: String): ConversationWindowFrame {
        val emptyReactions = ConversationReactionsFfi(0uL, 0uL, emptyList(), 0uL)
        return MarmotWindowTestFakes
            .conversationFrame("test")
            .copy(references = mentionedIds.associateWith { mentionRef(it, mentionsViewer = true, emptyReactions) })
    }

    /** Builds one [ConversationMessageReferencesFfi] entry for mention testing. */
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

    /** Builds a hydrated timeline record with pre-parsed paragraph tokens. */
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

    /** Projects a [TimelineMessageRecordFfi] into a [TimelineMessage] with [authoritativeOrder]. */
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

    /** Mounts a seeded [ConversationController] and tears down its subscriptions afterwards. */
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
