package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionEmojiFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentRecordingFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Exercises publication of changed authoritative rows and its fallback to full snapshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TimelineRowReplacementTest {
    /** A recorded turn settles in its original slot without rebuilding a 50- or 200-row window. */
    @Test
    fun agentTurnSettlementReplacesExistingRowInPlace() =
        runBlocking {
            val recording = "codex_approval_allowed"
            val runningRows = AgentRecordingFixtures.load(recording, events = 6).mapNotNull { it.projected }
            val running = runningRows.single { it.agentItem?.itemType == "turn" }
            val done =
                AgentRecordingFixtures
                    .load(recording)
                    .mapNotNull { it.projected }
                    .single { it.messageIdHex == running.messageIdHex }
            val turnIndex = runningRows.indexOf(running)
            for (size in listOf(50, 200)) {
                val filler = List(size - runningRows.size) { hydratedRecord(hexId(it + 100), it.toULong(), "filler") }
                val seed = runningRows + filler
                withSeededController(seed) { controller ->
                    val before = controller.timeline as UniqueTimelineList
                    val anchors = controller.publishedTimelineAnchorKeys
                    val originalItems = controller.agentTimeline.rows.map { it.item }
                    val calls = mutableListOf<String>()
                    val previousObserver = AgentItemReader.onDecodeForTest
                    AgentItemReader.onDecodeForTest = { calls.add(it) }
                    try {
                        val page = seed.toMutableList().apply { set(turnIndex, done) }
                        controller.applyTimelinePage(
                            TimelinePageFfi(page, false, false),
                            replaceWindow = false,
                            updatePagination = true,
                        )

                        val after = controller.timeline as UniqueTimelineList
                        assertEquals(TimelinePublishMode.ROWS_REPLACED_IN_PLACE, controller.lastTimelinePublishMode)
                        assertEquals(before.lineageId, after.lineageId)
                        assertSame(anchors, controller.publishedTimelineAnchorKeys)
                        assertEquals(size, after.size)
                        assertEquals(running.agentItem, before[turnIndex].projected?.agentItem)
                        assertEquals(done.agentItem, after[turnIndex].projected?.agentItem)
                        before.indices.filter { it != turnIndex }.forEach { assertSame(before[it], after[it]) }
                        val agentRows = controller.agentTimeline.rows
                        agentRows.zip(originalItems).forEach { (row, old) ->
                            if (row.source.messageId == running.messageIdHex) {
                                assertEquals(AgentItemState.Done, row.item?.state)
                            } else {
                                assertSame(old, row.item)
                            }
                        }
                        assertEquals(listOf(running.messageIdHex), calls)
                    } finally {
                        AgentItemReader.onDecodeForTest = previousObserver
                    }
                }
            }
        }

    /** Reaction tallies and row data both see an ordinary authoritative in-place update. */
    @Test
    fun reactionUpdateReplacesRowAndRefreshesTally() =
        runBlocking {
            val message = hydratedRecord(hexId(1), 10uL, "message")
            val reaction = TimelineReactionEmojiFfi("👍", 1u, listOf("reactor"))
            val updated = message.copy(reactions = TimelineReactionSummaryFfi(listOf(reaction), emptyList()))
            withSeededController(listOf(message)) { controller ->
                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(updated), false, false),
                    replaceWindow = false,
                    updatePagination = true,
                )

                assertEquals(TimelinePublishMode.ROWS_REPLACED_IN_PLACE, controller.lastTimelinePublishMode)
                assertEquals(
                    updated.reactions,
                    controller.timeline
                        .single()
                        .projected
                        ?.reactions,
                )
                assertEquals("👍", controller.reactions[message.messageIdHex]?.single()?.emoji)
            }
        }

    /** A same-size indexed change that has yet to publish must not be stranded by the next page. */
    @Test
    fun unpublishedIndexMutationForcesFullPublication() =
        runBlocking {
            val first = hydratedRecord(hexId(1), 10uL, "first")
            val second = hydratedRecord(hexId(2), 20uL, "second")
            withSeededController(listOf(first, second)) { controller ->
                val dirty = hydratedRecord(first.messageIdHex, 10uL, "unpublished change")
                val updated = hydratedRecord(second.messageIdHex, 20uL, "native update")
                controller.upsertProjectedRecord(dirty)
                assertEquals(
                    "first",
                    controller.timeline
                        .first()
                        .record.plaintext,
                )

                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(dirty, updated), false, false),
                    replaceWindow = false,
                    updatePagination = true,
                )

                assertEquals(TimelinePublishMode.FULL, controller.lastTimelinePublishMode)
                assertEquals(
                    listOf("unpublished change", "native update"),
                    controller.timeline.map { it.record.plaintext },
                )
            }
        }

    /** An optimistic row can share an ID and row count with the authoritative publication it covers. */
    @Test
    fun removingOptimisticOverlayForcesFullPublication() =
        runBlocking {
            val first = hydratedRecord(hexId(1), 10uL, "original")
            val second = hydratedRecord(hexId(2), 20uL, "second")
            withSeededController(listOf(first, second)) { controller ->
                val row = controller.timeline.first()
                controller.optimisticMessages[row.id] =
                    row.copy(
                        record = row.record.copy(plaintext = "overlay"),
                        status = MessageStatus.Pending,
                        projected = null,
                        authoritativeOrder = null,
                    )
                controller.publishTimelineFromIndexes()
                assertEquals(listOf("overlay", "second"), controller.timeline.map { it.record.plaintext })
                controller.optimisticMessages.remove(row.id)

                val updated = hydratedRecord(second.messageIdHex, 20uL, "native update")
                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(first, updated), false, false),
                    replaceWindow = false,
                    updatePagination = true,
                )

                assertEquals(TimelinePublishMode.FULL, controller.lastTimelinePublishMode)
                assertEquals(listOf("original", "native update"), controller.timeline.map { it.record.plaintext })
            }
        }

    /** A changed identity needs new anchor keys, and a departed row still drops from the published window. */
    @Test
    fun identityChangeAndDepartureForceFullPublication() =
        runBlocking {
            val first = hydratedRecord(hexId(1), 10uL, "first")
            val second = hydratedRecord(hexId(2), 20uL, "second")
            withSeededController(listOf(first, second)) { controller ->
                controller.timelinePresentationIds[first.messageIdHex] = "confirmed-send-alias"
                val aliased = hydratedRecord(first.messageIdHex, 10uL, "alias change")
                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(aliased, second), false, false),
                    replaceWindow = false,
                    updatePagination = true,
                )
                assertEquals(TimelinePublishMode.FULL, controller.lastTimelinePublishMode)
                assertEquals(
                    "confirmed-send-alias" to first.messageIdHex,
                    controller.publishedTimelineAnchorKeys.first(),
                )

                val updated = hydratedRecord(second.messageIdHex, 20uL, "content change")
                controller.applyTimelinePage(
                    TimelinePageFfi(listOf(updated), false, false),
                    replaceWindow = false,
                    updatePagination = true,
                )
                assertEquals(TimelinePublishMode.FULL, controller.lastTimelinePublishMode)
                assertEquals(
                    listOf("msg:${second.messageIdHex}" to second.messageIdHex),
                    controller.publishedTimelineAnchorKeys,
                )
                assertEquals(
                    "content change",
                    controller.timeline
                        .single()
                        .record.plaintext,
                )
            }
        }
}

/** Produces a deterministic 64-character message ID for timeline window tests. */
internal fun hexId(index: Int): String = index.toString(16).padStart(64, '0')

/** Supplies native Markdown tokens so a test row can publish without asynchronous hydration. */
internal fun hydratedRecord(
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

/** Runs a check against a loaded controller and closes its scripted subscription. */
internal suspend fun withSeededController(
    seed: List<TimelineMessageRecordFfi>,
    clockMillis: () -> Long = System::currentTimeMillis,
    subscription: ScriptedConversationTimelineSubscription? = null,
    runtime: AppMarmotRuntime? = null,
    block: suspend (ConversationController) -> Unit,
) {
    val page = TimelinePageFfi(seed, hasMoreBefore = false, hasMoreAfter = false)
    val script = subscription ?: ScriptedConversationTimelineSubscription(snapshotPage = page)
    val scripted =
        ScriptedConversationLiveSubscriptions(
            timelineScripts = listOf(script),
            group = conversationTimelineTestGroup(),
        )
    val appState = conversationTimelineTestAppState(scripted.subscriptions, marmotRuntime = runtime)
    val controller =
        ConversationController(
            appState = appState,
            initialGroup = conversationTimelineTestGroup(),
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
            startOnConstruction = true,
            clockMillis = clockMillis,
        )
    try {
        shadowOf(Looper.getMainLooper()).idle()
        if (subscription == null) {
            controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true)
        } else {
            awaitConversationCondition { script.nextWindowCallCount >= 1 && controller.timeline.size == seed.size }
        }
        block(controller)
        shadowOf(Looper.getMainLooper()).idle()
    } finally {
        controller.onCleared()
        awaitOpenedTimelineSubscriptionsClosed(scripted)
    }
}
