package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.conversationControllerFiles
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DisappearingExpiryOrderCoverageTest {
    @Test
    fun chronologicalHelperUsesDisplayOrderingWithOptimisticFirstPrecedence() {
        val sweep = stateSource("ConversationControllerExpirySweep.kt")
        val body = sweep.functionBody("loadedTimelineMessagesInDisplayOrder")
        val optimisticIndex = body.indexOf("optimisticMessages.values")
        val projectedIndex = body.indexOf("loadedProjectedRows()")
        val rawIdDedupIndex = body.indexOf("distinctBy { it.record.messageIdHex }")
        val displayOrderIndex = body.indexOf("orderTimelineMessagesForDisplay(")
        assertTrue(
            "loadedTimelineMessagesInDisplayOrder must order rows with orderTimelineMessagesForDisplay",
            displayOrderIndex >= 0,
        )
        assertTrue(
            "loadedTimelineMessagesInDisplayOrder must include optimistic rows before projected rows",
            optimisticIndex >= 0 && projectedIndex > optimisticIndex,
        )
        assertTrue(
            "loadedTimelineMessagesInDisplayOrder must deduplicate optimistic-first by raw message id before ordering",
            rawIdDedupIndex > projectedIndex && displayOrderIndex > rawIdDedupIndex,
        )
        assertFalse(
            "loadedTimelineMessagesInDisplayOrder must never read append-only timelineOrder directly",
            "timelineOrder" in body,
        )
        assertTrue(
            "loadedProjectedRows must resolve timelineOrder membership through timelineItemsById",
            "timelineOrder.mapNotNull { timelineItemsById[it] }" in stateSource("ConversationControllerProjection.kt"),
        )
    }

    @Test
    fun expiryDeferralAndReadAnchoringUseOnlyTheChronologicalHelper() {
        val projection = stateSource("ConversationControllerProjection.kt")
        val sweep = stateSource("ConversationControllerExpirySweep.kt")
        val readState = stateSource("ConversationControllerReadState.kt")
        val controller = stateSource("ConversationController.kt")
        mapOf(
            "publishTimelineFromIndexesInternal" to projection.functionBody("publishTimelineFromIndexesInternal"),
            "foregroundSweepExpiryRows" to sweep.functionBody("foregroundSweepExpiryRows"),
            "expiryOrderFor" to sweep.functionBody("expiryOrderFor"),
            "anchorReadExpiryUpTo" to readState.functionBody("anchorReadExpiryUpTo"),
        ).forEach { (name, body) ->
            assertTrue(
                "$name must derive message order from loadedTimelineMessagesInDisplayOrder()",
                "loadedTimelineMessagesInDisplayOrder()" in body,
            )
            assertFalse("$name must never read append-only timelineOrder for positions", "timelineOrder" in body)
        }
        assertTrue(
            "expiryOrderFor must preserve first-occurrence ordering via firstMessageOrder(",
            "firstMessageOrder(" in sweep.functionBody("expiryOrderFor"),
        )
        mapOf(
            "retainedExpiryRow" to sweep.functionBody("retainedExpiryRow"),
            "currentActionTimelineItem" to controller.functionBody("currentActionTimelineItem"),
        ).forEach { (name, body) ->
            assertTrue("$name must take its row order from expiryOrderFor(", "expiryOrderFor(" in body)
            assertFalse("$name must never read append-only timelineOrder for positions", "timelineOrder" in body)
        }
    }

    @Test
    fun deferralReadsOnlyTheVisitStartReadCursor() {
        val sweep = stateSource("ConversationControllerExpirySweep.kt")
        val controller = stateSource("ConversationController.kt")
        val readState = stateSource("ConversationControllerReadState.kt")
        val localExpiryRow = sweep.functionBody("localExpiryRow")
        assertTrue(
            "localExpiryRow must defer send-time expiry from the visit-start cursor and timestamp",
            "lastReadMessageId = visitStartRead.value?.messageId" in localExpiryRow &&
                "lastReadTimelineAt = visitStartRead.value?.timelineAt" in localExpiryRow,
        )
        assertTrue(
            "localExpiryRow must end send-time deferral for a row whose read this visit anchored",
            "readAnchoredAtSeconds[record.messageIdHex] == null &&" in localExpiryRow,
        )
        assertTrue(
            "visitStartRead must start from the opening chat-list row",
            "MutableStateFlow(initialChatListRow?.let(VisitStartRead::of))" in controller,
        )
        val writes =
            conversationControllerFiles().flatMap { file ->
                file.readLines().filter { VISIT_START_WRITE.containsMatchIn(it) }.map { "${file.name}: ${it.trim()}" }
            }
        assertEquals("visitStartRead may only be set by captureVisitStartRead", 1, writes.size)
        val capture = readState.functionBody("captureVisitStartRead")
        assertTrue(
            "captureVisitStartRead must set the cursor once and wake deadline watchers and the foreground sweep",
            "if (visitStartRead.value != null) return" in capture &&
                "readAnchorRevision++" in capture &&
                "signalForegroundSweepScheduleChanged()" in capture,
        )
        assertTrue(
            "MDK's first row and its read-state answer must both offer the visit-start cursor",
            "captureVisitStartRead(row)" in controller.functionBody("applyAuthoritativeChatListRow") &&
                "captureVisitStartRead(" in readState.functionBody("initializeReadState"),
        )
        val submit = readState.functionBody("submitVisibleReadUpTo")
        val awaitIndex = submit.indexOf("visibleReadStart(account, trimmed) ?: return")
        assertTrue(
            "a visible read must wait for the visit-start cursor before any read state changes",
            awaitIndex >= 0 &&
                awaitIndex < submit.indexOf("lastReadMessageId = trimmed") &&
                awaitIndex < submit.indexOf("markTimelineMessageRead("),
        )
        val awaitVisible = readState.functionBody("visibleReadStart")
        assertTrue(
            "after the wait, a read must recheck that this account's chat is still visibly read",
            "awaitVisitStartRead(account)" in awaitVisible &&
                "conversationAccountRef == account" in awaitVisible &&
                "isConversationReadVisible(account, group.groupIdHex)" in awaitVisible,
        )
        assertTrue(
            "the visit-start wait must be bounded so a missing answer cannot hold reads forever",
            "?: withTimeoutOrNull(VISIT_START_WAIT_MILLIS) { visitStartRead.filterNotNull().first() }" in readState,
        )
    }

    @Test
    fun controllerReadsTimelineOrderOnlyForMembershipAndPreservesAppendOnlyInsert() {
        conversationControllerFiles().forEach { file ->
            assertEquals(
                "${file.name} may only resolve timelineOrder membership or mutate it via add/remove/clear",
                emptyList<String>(),
                timelineOrderViolations(file),
            )
        }
        val insertBody = stateSource("ConversationControllerProjection.kt").functionBody("insertTimelineItemId")
        assertTrue(
            "insertTimelineItemId must keep its O(1) append to timelineOrder",
            "timelineOrder.add(itemId)" in insertBody,
        )
    }

    private fun stateSource(fileName: String): String = appModuleSource(STATE_DIR + fileName)

    private fun timelineOrderViolations(file: File): List<String> =
        file
            .readLines()
            .withIndex()
            .filter { (_, line) -> hasDisallowedTimelineOrderUse(line) }
            .map { (index, line) -> "${file.name}:${index + 1}: ${line.trim()}" }

    private fun hasDisallowedTimelineOrderUse(line: String): Boolean {
        val code =
            line
                .substringBefore("//")
                .trim()
                .replace(NAMED_ARG_FORWARD, "")
                .replace(QUALIFIED_LIST_REFERENCE, "timelineOrder")
        val isComment = code.startsWith("*") || code.startsWith("/*")
        return !isComment &&
            LIST_REFERENCE.findAll(code).any { !ALLOWED_LIST_USE.containsMatchIn(code.substring(it.range.first)) }
    }

    private companion object {
        const val STATE_DIR = "src/main/java/dev/ipf/whitenoise/android/state/"
        val VISIT_START_WRITE = Regex("""\bvisitStartRead\.value\s*=(?!=)""")
        val NAMED_ARG_FORWARD = Regex("""\btimelineOrder\s*=\s*timelineOrder\b""")
        val QUALIFIED_LIST_REFERENCE = Regex("""\b(?:this|controller)\.timelineOrder\b""")
        val LIST_REFERENCE = Regex("""(?<![.\w])(?<!val )timelineOrder\b(?!\s*(?:=(?!=)|:))""")
        const val MEMBERSHIP_USE = """mapNotNull(?:To\(\w+\))?\s*\{\s*timelineItemsById\[it]\s*}"""
        val ALLOWED_LIST_USE = Regex("""^timelineOrder\.(?:(?:add|remove|clear)\(|$MEMBERSHIP_USE)""")
    }
}
