package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import dev.ipf.whitenoise.android.ui.conversation.PeerKeyCoverageSourceScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** Every collector passes a real predicate, and the shared reader filters on IO before resuming Main. */
    @Test
    fun eventCollectorsFilterOffMain() {
        val binding = main("ui/devices/DeviceLinkBinding.kt")
        assertTrue("matches: (MarmotEventFfi) -> Boolean," in binding)
        assertFalse("= { true }" in binding)
        val follow = binding.functionBody("followEventsWhileStarted")
        assertTrue("nextMatchingEvent(matches = matches)" in follow)
        assertTrue("Dispatchers.IO" in main("state/EventStreamFilter.kt"))
        val callPattern = Regex("""\bfollowEventsWhileStarted\s*\(""")
        val declarationPrefix = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:\w+\.)*$""")
        val matchAll = Regex("""\{\s*(?:[A-Za-z_]\w*(?:\s*:\s*[^->\n]+)?\s*->\s*)?true\s*\}""")
        val callers = mutableListOf<String>()
        PeerKeyCoverageSourceScanner.appProductionKotlinFiles().forEach { file ->
            val code = PeerKeyCoverageSourceScanner.stripCommentsAndStrings(file.readText())
            callPattern.findAll(code).forEach { match ->
                val lineStart = code.lastIndexOf('\n', match.range.first) + 1
                if (declarationPrefix.containsMatchIn(code.substring(lineStart, match.range.first))) return@forEach
                val args =
                    code.kotlinBlockFrom(
                        openDelimiter = match.range.last,
                        description = "${file.name} followEventsWhileStarted",
                        opening = '(',
                        closing = ')',
                    )
                assertTrue("${file.name} must pass an explicit matches filter", "matches = " in args)
                assertFalse("${file.name} must not use a match-all filter", matchAll.containsMatchIn(args))
                callers += file.name
            }
        }
        assertTrue("DeviceLinkRequestHost.kt" in callers)
        assertTrue("DeviceManagementBinding.kt" in callers)
        assertTrue("DeviceLinkBinding.kt" in callers)
        assertTrue("ImportedHistory.kt" in callers)
        assertTrue("AccountHistoryNoticeBanner.kt" in callers)
        assertTrue("ExternalTreeInviteNotices.kt" in callers)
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
