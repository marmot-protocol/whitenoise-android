package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.TimelineProjector
import dev.ipf.whitenoise.android.ui.conversation.ConversationEntryUnreadSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ConversationLiveAutoReadCursor
import dev.ipf.whitenoise.android.ui.conversation.ConversationLivePlayback
import dev.ipf.whitenoise.android.ui.conversation.canCheckAgainstReadAnchor
import dev.ipf.whitenoise.android.ui.conversation.hasSentMessageAfterUnreadBoundary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards O(1)/O(delta) steady-state arrival invariants added for #4944:
 * - [TimelineItemIndex] maintains exact O(1) agent item, settlement, and custom-emoji candidate counters.
 * - [AgentTimelinePresentation] skips whole-timeline scans when no agent items exist and wakes when one arrives.
 * - [ConversationLiveAutoReadCursor] defers HashSet construction while disabled and releases superseded windows.
 * - [prepareWindowApply] skips `AppMessageRecordFfi` allocation on unchanged carried rows and prepares raw IDs.
 * - [canCheckAgainstReadAnchor] short-circuits without scanning when no unread boundary exists.
 */
class ArrivalMainThreadScanAvoidanceTest {
    /** Proves [TimelineItemIndex] tracks agent item and settlement counts across put, replace, remove, and clear. */
    @Test
    fun timelineItemIndexMaintainsExactAgentAndSettlementCounters() {
        val records = linkedSetOf<String>()
        val index = TimelineItemIndex(TimelineIndexRevision(), hasRecord = records::contains)
        val plain = arrivalProjectedRow(1, "hello")
        val agent = arrivalProjectedRow(2, "agent", agentItem = arrivalSampleAgentItem("turn-1"))
        val settlement = arrivalProjectedRow(3, "settled", tags = listOf(MessageTagFfi(listOf("settles", "req-1"))))
        records += listOf(plain.record.messageIdHex, agent.record.messageIdHex, settlement.record.messageIdHex)

        index[plain.id] = plain
        assertEquals(0, index.agentItemCount)
        assertEquals(0, index.agentSettlementRowCount)

        index[agent.id] = agent
        index[settlement.id] = settlement
        assertEquals(1, index.agentItemCount)
        assertEquals(2, index.agentSettlementRowCount)

        index[agent.id] = arrivalProjectedRow(2, "plain replacement")
        assertEquals(0, index.agentItemCount)
        assertEquals(1, index.agentSettlementRowCount)

        index.keys.remove(settlement.id)
        assertEquals(0, index.agentItemCount)
        assertEquals(0, index.agentSettlementRowCount)

        index[agent.id] = agent
        index.clear()
        assertEquals(0, index.agentItemCount)
        assertEquals(0, index.agentSettlementRowCount)
    }

    /** Proves [AgentTimelinePresentation] skips scans when absent and wakes when an agent item lands. */
    @Test
    fun agentTimelinePresentationSkipsScanWhenAbsentAndWakesOnAgentArrival() {
        var mayContainAgentItems = false
        val timelineState = mutableStateOf<List<TimelineMessage>>(emptyList())
        val presentation = AgentTimelinePresentation({ timelineState.value }, { mayContainAgentItems })

        val seed50 = ArrivalCountingTimelineList((1..50).map { arrivalProjectedRow(it, "m$it") })
        timelineState.value = seed50
        assertTrue(presentation.rows.isEmpty())
        assertEquals("no element reads when guard is false (N=50)", 0, seed50.elementReads)

        val seed200 = ArrivalCountingTimelineList((1..200).map { arrivalProjectedRow(it, "m$it") })
        timelineState.value = seed200
        assertTrue(presentation.rows.isEmpty())
        assertEquals("no element reads when guard is false (N=200)", 0, seed200.elementReads)

        val withAgent =
            ArrivalCountingTimelineList(
                seed200 + arrivalProjectedRow(201, "done", agentItem = arrivalSampleAgentItem("t-1")),
            )
        mayContainAgentItems = true
        timelineState.value = withAgent
        assertEquals(1, presentation.rows.size)
        val agentRow = presentation.rows.single()
        assertEquals(hexId(201), agentRow.source.messageId)
        assertTrue("must scan timeline once guard turns true", withAgent.elementReads > 0)
    }

    /** Proves [ConversationLiveAutoReadCursor] stays O(1) while disabled and anchors cleanly when enabled later. */
    @Test
    fun liveAutoReadCursorDefersHashSetWhileDisabledAndSpeaksOnlyPostEnableArrivals() {
        val base = UniqueTimelineList.from((1..200).map { arrivalProjectedRow(it, "m$it") })
        val cursor = ConversationLiveAutoReadCursor(base, attachedToLiveTail = true, readerStops = 0L)
        val cursorField =
            ConversationLiveAutoReadCursor::class
                .java
                .getDeclaredField("cursor")
                .apply { isAccessible = true }
        assertNull("cursor must stay deferred on construction for UniqueTimelineList", cursorField.get(cursor))

        val whileDisabled = base.appendAll(listOf(arrivalProjectedRow(201, "m201")))
        val disabledRows =
            cursor.arrivals(
                timeline = whileDisabled,
                attachedToLiveTail = true,
                visible = true,
                enabled = false,
                playback = ConversationLivePlayback.Idle,
            )
        assertTrue(disabledRows.isEmpty())
        assertNull("disabled arrival must not materialize HashSet cursor", cursorField.get(cursor))

        val onEnable =
            cursor.arrivals(
                timeline = whileDisabled,
                attachedToLiveTail = true,
                visible = true,
                enabled = true,
                playback = ConversationLivePlayback.Idle,
            )
        assertTrue("messages arrived while disabled must not be spoken on enable", onEnable.isEmpty())

        val afterEnable = whileDisabled.appendAll(listOf(arrivalProjectedRow(202, "m202")))
        val spoken =
            cursor.arrivals(
                timeline = afterEnable,
                attachedToLiveTail = true,
                visible = true,
                enabled = true,
                playback = ConversationLivePlayback.Idle,
            )
        assertEquals(listOf(hexId(202)), spoken.map { it.record.messageIdHex })
    }

    /**
     * Proves [ConversationLiveAutoReadCursor] releases deferred message lists when emptied, waiting on replacement, or
     * explicitly detached before suspension, while preserving both seen IDs and the detached tail timestamp.
     */
    @Test
    fun liveAutoReadCursorReleasesDeferredAnchorAndPreservesTailTimestamp() {
        val initial = UniqueTimelineList.from((1..5).map { arrivalProjectedRow(it, "m$it") })
        val disjointReplacement =
            listOf(
                arrivalProjectedRow(100, "older-disjoint", timestampSeconds = 3uL),
                arrivalProjectedRow(101, "newer-disjoint", timestampSeconds = 6uL),
            )
        val disabledCursor = ConversationLiveAutoReadCursor(initial, attachedToLiveTail = true, readerStops = 0L)
        assertTrue(disabledCursor.retainsDeferredAnchor)
        assertTrue(
            disabledCursor
                .arrivals(emptyList(), true, true, enabled = false, ConversationLivePlayback.Idle)
                .isEmpty(),
        )
        assertFalse("emptied timeline must release deferred message list", disabledCursor.retainsDeferredAnchor)
        val afterEmpty =
            disabledCursor.arrivals(disjointReplacement, true, true, enabled = true, ConversationLivePlayback.Idle)
        assertEquals(listOf(hexId(101)), afterEmpty.map { it.record.messageIdHex })

        val waitingCursor = ConversationLiveAutoReadCursor(initial, attachedToLiveTail = true, readerStops = 0L)
        assertTrue(
            waitingCursor
                .arrivals(disjointReplacement, true, visible = false, enabled = true, ConversationLivePlayback.Idle)
                .isEmpty(),
        )
        assertFalse("waiting on newer window must drop superseded list reference", waitingCursor.retainsDeferredAnchor)
        val afterWait =
            waitingCursor.arrivals(
                timeline = disjointReplacement,
                attachedToLiveTail = true,
                visible = true,
                enabled = true,
                playback = ConversationLivePlayback.Idle,
            )
        assertEquals(listOf(hexId(101)), afterWait.map { it.record.messageIdHex })

        val eagerCursor =
            ConversationLiveAutoReadCursor(initial, attachedToLiveTail = true, readerStops = 0L, deferAnchor = false)
        assertFalse("deferAnchor=false must materialize immediately before consent", eagerCursor.retainsDeferredAnchor)
        val afterEager =
            eagerCursor.arrivals(
                timeline = disjointReplacement,
                attachedToLiveTail = true,
                visible = true,
                enabled = true,
                playback = ConversationLivePlayback.Idle,
            )
        assertEquals(listOf(hexId(101)), afterEager.map { it.record.messageIdHex })

        val consentCursor = ConversationLiveAutoReadCursor(initial, attachedToLiveTail = true, readerStops = 0L)
        consentCursor.detachDeferredAnchor()
        assertFalse("explicit detach before consent suspension must drop list", consentCursor.retainsDeferredAnchor)
        val afterDetach =
            consentCursor.arrivals(
                timeline = disjointReplacement,
                attachedToLiveTail = true,
                visible = true,
                enabled = true,
                playback = ConversationLivePlayback.Idle,
            )
        assertEquals(listOf(hexId(101)), afterDetach.map { it.record.messageIdHex })
    }

    /** Proves steady-state EXTEND preparation allocates `actionRecord` only for rows that need projection. */
    @Test
    fun prepareWindowApplySkipsActionRecordAllocationForUnchangedCarriedRows() {
        val seed = (1..200).map { hydratedRecord(hexId(it), it.toULong(), "m$it") }
        val arrived = hydratedRecord(hexId(201), 201uL, "m201")
        val snapshot =
            WindowApplySnapshot(
                heldRecords = seed,
                pendingProjectionIds = emptySet(),
                heldOrder =
                    seed
                        .mapIndexed { idx, rec -> rec.messageIdHex to (AUTHORITATIVE_ORDER_BASE + idx.toULong()) }
                        .toMap(),
                unprojectedRecordIds = emptySet(),
                indexMutationRevision = 1L,
            )
        val prepared =
            prepareWindowApply(
                page = TimelinePageFfi(seed + arrived, hasMoreBefore = false, hasMoreAfter = false),
                snapshot = snapshot,
                replaceWindow = false,
                reconcileNewExtendedRecords = false,
            )
        assertEquals(WindowApplyMode.EXTEND, prepared.mode)
        assertEquals(1, prepared.rowsNeedingProjection.size)
        val unchanged = prepared.rows.filterNot(PreparedWindowRow::needsProjection)
        assertEquals(200, unchanged.size)
        assertTrue("unchanged carried rows must not allocate actionRecord", unchanged.all { it.actionRecord == null })
        val projected = prepared.rowsNeedingProjection.single()
        assertNotNull(projected.actionRecord)
        assertEquals(arrived.messageIdHex, projected.actionRecord?.messageIdHex)
    }

    /** Proves anchor check short-circuits without scanning when no unread boundary exists. */
    @Test
    fun unreadAnchorCheckSkipsScanWithoutUnreadBoundaryAndSentAfterFindsTailSend() {
        val timeline = ArrivalCountingTimelineList((1..200).map { arrivalProjectedRow(it, "m$it") })
        val readUpToDate =
            ConversationEntryUnreadSnapshot(
                count = 0,
                firstUnreadMessageId = null,
                readAnchorMessageId = hexId(200),
            )
        assertFalse(canCheckAgainstReadAnchor(readUpToDate, timeline))
        assertEquals("read-up-to-date chat must not scan timeline", 0, timeline.elementReads)

        val sentTail = hydratedRecord(hexId(201), 201uL, "reply").copy(direction = "sent")
        val withSend =
            timeline +
                TimelineMessage(
                    id = "msg:${sentTail.messageIdHex}",
                    record = TimelineProjector.toAppMessageRecord(sentTail),
                    status = MessageStatus.Sent,
                    projected = sentTail,
                    authoritativeOrder = 201uL,
                )
        assertFalse(hasSentMessageAfterUnreadBoundary(timeline, hexId(150)))
        assertTrue(hasSentMessageAfterUnreadBoundary(withSend, hexId(150)))
        assertFalse(hasSentMessageAfterUnreadBoundary(withSend, null))
    }

    /** Proves [TimelineItemIndex] ignores text-only reply tags and tracks real custom-emoji source candidates. */
    @Test
    fun timelineItemIndexTracksEmojiSourceCandidatesAcrossMutations() {
        val records = linkedSetOf<String>()
        val index = TimelineItemIndex(TimelineIndexRevision(), hasRecord = records::contains)
        val plain = arrivalProjectedRow(1, "plain text")
        val textReplyWithColon =
            arrivalProjectedRow(
                2,
                "meeting at 12:30",
                tags = listOf(MessageTagFfi(listOf("e", hexId(1), "", "reply"))),
            )
        val projectedImageEmoji =
            arrivalProjectedRow(
                3,
                "hi :customwave:",
                media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, arrivalSampleImageReference())),
            )
        val unprojectedTagEmoji =
            arrivalProjectedRow(
                4,
                "hi :customwave:",
                tags = listOf(MessageTagFfi(listOf("imeta", "m image/png"))),
            ).copy(projected = null)
        records +=
            listOf(
                plain.record.messageIdHex,
                textReplyWithColon.record.messageIdHex,
                projectedImageEmoji.record.messageIdHex,
                unprojectedTagEmoji.record.messageIdHex,
            )

        index[plain.id] = plain
        index[textReplyWithColon.id] = textReplyWithColon
        assertEquals("text-only reply with colon must not trigger emoji scans", 0, index.emojiSourceCandidateCount)

        index[projectedImageEmoji.id] = projectedImageEmoji
        assertEquals(1, index.emojiSourceCandidateCount)

        index[unprojectedTagEmoji.id] = unprojectedTagEmoji
        assertEquals(2, index.emojiSourceCandidateCount)

        index[projectedImageEmoji.id] = arrivalProjectedRow(3, "replaced without media")
        assertEquals(1, index.emojiSourceCandidateCount)

        index.keys.remove(unprojectedTagEmoji.id)
        assertEquals(0, index.emojiSourceCandidateCount)
    }

    /** Proves [ConversationPagePosition.publish] reuses off-main prepared IDs without scanning `page.messages`. */
    @Test
    fun pagePositionPublishReusesPreparedRawMessageIdsWithoutMainScan() {
        val seed = (1..50).map { hydratedRecord(hexId(it), it.toULong(), "m$it") }
        val prepared =
            prepareWindowApply(
                page = TimelinePageFfi(seed, hasMoreBefore = true, hasMoreAfter = false),
                snapshot = WindowApplySnapshot(heldRecords = emptyList(), pendingProjectionIds = emptySet()),
                replaceWindow = true,
                reconcileNewExtendedRecords = false,
            )
        assertEquals(seed.map { it.messageIdHex }, prepared.rawMessageIds)

        val position = ConversationPagePosition()
        val throwingPage =
            TimelinePageFfi(
                messages =
                    object : AbstractList<TimelineMessageRecordFfi>() {
                        override val size: Int get() = error("must not iterate page.messages when raw IDs are prepared")

                        /** Fails if [ConversationPagePosition.publish] indexes raw page records. */
                        override fun get(index: Int): TimelineMessageRecordFfi {
                            error("must not index page.messages when raw IDs are prepared")
                        }
                    },
                hasMoreBefore = true,
                hasMoreAfter = false,
            )
        assertTrue(position.publish(throwingPage, prepared.rawMessageIds))
        assertEquals(prepared.rawMessageIds, position.messageIds)
        assertTrue(position.hasMoreBefore)
        assertFalse(position.hasMoreAfter)
    }
}

/** Builds a projected [TimelineMessage] with optional agent item, media outcomes, tags, and timestamp. */
internal fun arrivalProjectedRow(
    index: Int,
    text: String,
    agentItem: AgentItemFfi? = null,
    tags: List<MessageTagFfi> = emptyList(),
    media: List<MediaAttachmentOutcomeFfi> = emptyList(),
    timestampSeconds: ULong = index.toULong(),
): TimelineMessage {
    val base = hydratedRecord(hexId(index), timestampSeconds, text)
    val record = base.copy(agentItem = agentItem, tags = tags, media = media)
    return TimelineMessage(
        id = "msg:${record.messageIdHex}",
        record = TimelineProjector.toAppMessageRecord(record),
        status = MessageStatus.Received,
        projected = record,
        authoritativeOrder = index.toULong(),
    )
}

/** Builds a minimal accepted image attachment reference for emoji-source tests. */
internal fun arrivalSampleImageReference(): MediaAttachmentReferenceFfi =
    MediaAttachmentReferenceFfi(
        locators = emptyList(),
        ciphertextSha256 = "",
        plaintextSha256 = "",
        nonceHex = "",
        fileName = "wave.png",
        mediaType = "image/png",
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = 1uL,
        dim = null,
        thumbhash = null,
    )

/** Builds a minimal [AgentItemFfi] for counter and presentation tests. */
internal fun arrivalSampleAgentItem(turn: String): AgentItemFfi =
    AgentItemFfi(
        version = 2u,
        state = AgentItemStateFfi.DONE,
        title = "task",
        harness = "codex",
        itemId = "item-$turn",
        seq = 1u,
        itemType = "task",
        fieldsJson = "{}",
        session = "s1",
        turn = turn,
        startedByMessageIdHex = null,
        settles = emptyList(),
        alerts = false,
    )

/** List wrapper counting per-element accesses to prove O(1) fast paths do not scan rows. */
internal class ArrivalCountingTimelineList(
    private val delegate: List<TimelineMessage>,
) : AbstractList<TimelineMessage>(),
    RandomAccess {
    var elementReads: Int = 0
        private set

    override val size: Int get() = delegate.size

    /** Counts one element read before delegating to the underlying list. */
    override fun get(index: Int): TimelineMessage {
        elementReads += 1
        return delegate[index]
    }
}
