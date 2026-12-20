package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.DeletionSourceFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReplyPreviewFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A reread reply with nested Markdown in the window keeps new arrivals on the O(delta) tail-append path (#5655). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TimelineReplyTailAppendTest {
    /** Rows reread from MDK keep their published instances while the new arrival is appended. */
    @Test
    fun rereadReplyInWindowKeepsTailAppendPath() =
        runBlocking {
            withSeededController(read()) { controller ->
                val priorRows = controller.timeline.toList()
                val arrival = timelineRecord(hexId(3), 30uL, "new")

                controller.applyTimelinePage(
                    TimelinePageFfi(read() + arrival, hasMoreBefore = false, hasMoreAfter = false),
                    replaceWindow = false,
                    updatePagination = true,
                )

                assertEquals(TimelinePublishMode.TAIL_APPEND, controller.lastTimelinePublishMode)
                assertEquals(listOf(hexId(1), hexId(2), hexId(3)), controller.timeline.map { it.record.messageIdHex })
                priorRows.forEachIndexed { index, row -> assertSame(row, controller.timeline[index]) }
            }
        }

    /** Builds the window as MDK returns it on every read: equal content in freshly allocated Markdown. */
    private fun read(): List<TimelineMessageRecordFfi> =
        listOf(
            timelineRecord(hexId(1), 10uL, "item").copy(contentTokens = stateBNestedMarkdown("item")),
            timelineRecord(hexId(2), 20uL, "reply").copy(
                replyToMessageIdHex = hexId(1),
                replyPreview = replyPreview(hexId(1), "item"),
            ),
        )

    private fun replyPreview(
        quotedId: String,
        text: String,
    ) = TimelineReplyPreviewFfi(
        messageIdHex = quotedId,
        replyToMessageIdHex = null,
        sender = ConversationTimelineTestIds.SENDER_ID,
        plaintext = text,
        contentTokens = stateBNestedMarkdown(text),
        kind = 9uL,
        sticker = null,
        mediaJson = null,
        media = emptyList(),
        deleted = false,
        deletionSource = DeletionSourceFfi.UNKNOWN,
        invalidationStatus = null,
        thread = null,
        retentionSeconds = null,
        retentionExpiresAt = null,
    )

    private fun hexId(index: Int): String = index.toString(16).padStart(64, '0')

    private suspend fun withSeededController(
        seed: List<TimelineMessageRecordFfi>,
        block: suspend (ConversationController) -> Unit,
    ) {
        val page = TimelinePageFfi(seed, hasMoreBefore = false, hasMoreAfter = false)
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(snapshotPage = page)),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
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
