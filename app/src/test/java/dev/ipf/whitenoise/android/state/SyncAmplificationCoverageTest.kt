package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate for the 500-group sync amplification fixes: the unread refresh consults MDK's attention total before
 * any chat-list scan, runtime event collectors drop unwanted events off the main thread, and the agent streams'
 * blocking native reads never run on the composition dispatcher.
 */
class SyncAmplificationCoverageTest {
    private fun main(path: String) = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$path")

    /** The Ready mirror total is read before the chat-list and roster fallback. */
    @Test
    fun unreadRefreshChecksTheMirrorBeforeTheLegacyScan() {
        val body = main("state/AppStateAccountUnread.kt").functionBody("refreshEffectiveAccountUnreadCount")
        assertTrue(body.indexOf("readyMirrorUnreadValue(") in 0 until body.indexOf("chatList("))
    }

    /** Collectors pass a predicate, and the shared reader filters on IO before resuming the caller. */
    @Test
    fun eventCollectorsFilterOffMain() {
        val follow = main("ui/devices/DeviceLinkBinding.kt").functionBody("followEventsWhileStarted")
        assertTrue("nextMatchingEvent(matches = matches)" in follow)
        assertTrue("Dispatchers.IO" in main("state/EventStreamFilter.kt"))
        listOf(
            "ui/devices/DeviceLinkBinding.kt",
            "ui/conversation/ImportedHistory.kt",
            "ui/chats/AccountHistoryNoticeBanner.kt",
            "ui/chats/ExternalTreeInviteNotices.kt",
        ).forEach { assertTrue(it, "matches = " in main(it)) }
    }

    /** Every stream next() in the agent effects is wrapped in withContext(Dispatchers.IO). */
    @Test
    fun agentStreamReadsRunOnIo() {
        val wrapped = "withContext(Dispatchers.IO) { stream.next() }"
        listOf("ui/conversation/agent/AgentSettlementEffect.kt", "ui/conversation/agent/AgentAnswerAttribution.kt")
            .forEach { path ->
                val source = main(path)
                assertEquals(path, 1, source.split("stream.next()").size - 1)
                assertTrue(path, wrapped in source)
            }
        // The settlement snapshot is read on IO too; the attribution snapshot already sits inside marmotIo.
        val settlement = main("ui/conversation/agent/AgentSettlementEffect.kt")
        assertTrue("withContext(Dispatchers.IO) { stream.snapshot() }" in settlement)
    }

    /** An identical streamed record skips the map copy; unread rows read the revision only while filtering. */
    @Test
    fun equalFoldsAndClosedFilterStayQuiet() {
        val fold = main("state/ChatsControllerProjection.kt").functionBody("foldGroup")
        assertTrue("val unchanged = fromSubscription" in fold)
        val rows = main("ui/chats/ChatListUnreadFilter.kt")
        assertTrue("if (unreadOnly) controller.forwardTargetsRevision else 0L" in rows)
    }
}
