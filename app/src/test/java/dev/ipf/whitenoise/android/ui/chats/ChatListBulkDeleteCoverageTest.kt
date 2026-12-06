package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.kotlinFunctionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression for issue #1169: bulk Delete local must wipe device data only and
 * never call MLS leave for still-member groups.
 */
class ChatListBulkDeleteCoverageTest {
    /**
     * Bulk delete confirmation wipes locally, never leaves first or gates sole admins, and keeps its recovery guards.
     */
    @Test
    fun bulkDeleteConfirmUsesPureLocalWipePath() {
        val confirmBlock = localDeleteConfirmationSource()
        assertTrue(
            "bulk delete confirm must call the pure local wipe helper",
            "deleteGroupLocalFromChatList" in confirmBlock,
        )
        assertFalse(
            "bulk delete confirm must not route through leave-first chat-list delete",
            "deleteGroupFromChatList" in confirmBlock,
        )
        assertFalse(
            "bulk local delete must not gate sole admins or route them through transfer-and-leave",
            "soleAdminTransferCandidates" in confirmBlock ||
                "transferAdminThenDeleteFromChatList" in confirmBlock,
        )
        assertDeleteRecoveryWiring(confirmBlock)
    }

    private fun assertDeleteRecoveryWiring(confirmBlock: String) {
        assertTrue(
            "bulk deletion must stop when the original account/runtime changes",
            "deleteLocalChatsBatch" in confirmBlock,
        )
        assertTrue(
            "bulk confirmation must reject a stale origin",
            "if (!isCurrent()) return@ChatDeleteConfirmationDialog" in confirmBlock,
        )
        assertTrue(
            "bulk results must not notify a replacement account",
            "if (isCurrent() && result.deleted" in confirmBlock,
        )
        assertTrue("stopped batches must report the full total", "result.deleted < result.total" in confirmBlock)
        assertTrue(
            "the dialog must use its original captured owner",
            "request.isCurrent(appState, controller)" in confirmBlock,
        )
        assertTrue(
            "stopped batches must retain the exact failure diagnostic",
            "onFailure = { failure = it }" in confirmBlock,
        )
        assertTrue("the whole batch must share one readiness budget", "observer = observer" in confirmBlock)
        assertTrue(
            "stopped batches must not use a success banner",
            "presentStoppedLocalChatDeleteBatch" in confirmBlock &&
                "notice = appState.localDeleteBatchRetryNotice(" in confirmBlock.replace(Regex("\\s+"), " ") &&
                "requireNativeEligibility = request.requireNativeEligibility" in confirmBlock,
        )
        assertTrue(
            "deferred cleanup must not also show a usual success banner",
            "result.deleted > 0 && !cleanupDeferred" in confirmBlock,
        )
    }

    /**
     * The local wipe never reads membership or leaves, and runs under its captured binding with its account, epoch,
     * session and failure fences. Delegation, the recovering cleanup, the optimistic row and its restore are owned by
     * `LocalGroupDeleteControllerTest` and `LocalGroupDeleteAbandonmentTest`.
     */
    @Test
    fun localWipeNeverLeavesAndKeepsItsBindingFences() {
        val departure = File(controllersSource().parentFile, "ChatsControllerDeparture.kt").readText()
        val removal =
            departure.requiredSection(
                "internal suspend fun ChatsController.runLocalChatListRemoval(",
                "internal suspend fun ChatsController.prepareChatListDeparture(",
            )
        val body = removal.kotlinFunctionBody("runLocalChatListRemoval")
        val binding = departure.kotlinFunctionBody("captureDepartureBinding")
        val session = departure.kotlinFunctionBody("departureSessionAvailable")
        assertFalse(
            "local chat-list wipe must not consult membership or leave the group",
            "leaveGroup" in body || "groupMembers" in body,
        )
        assertTrue(
            "local wipe must use its captured binding and reject retained-account reactivation",
            "captureDepartureBinding()?.let" in removal &&
                "binding.isCurrent() && appState.retainedAccountReactivationRef == null" in body,
        )
        assertTrue(
            "the captured binding must fence the controller account and bind epoch",
            "accountRef == account && isActiveBindEpoch(epoch)" in binding &&
                "departureSessionAvailable(account, runtime)" in binding,
        )
        assertTrue(
            "the captured session must fence account, runtime, sign-out and wipe changes",
            "appState.activeAccountRef == account && appState.runtimeGeneration == runtime" in session &&
                "!appState.signOutInProgress && !appState.wipeInProgress" in session,
        )
        assertTrue(
            "local wipe must report only a current terminal failure",
            "if (isCurrent() && observer.presentsFailure)" in body,
        )
    }

    /** The screen keeps native eligibility, captured origin and concurrent deletion separate. */
    @Test
    fun departureWiringRetainsItsEligibilityAndOriginGuards() {
        val source = chatsScreenSource().readText()
        val row = File(chatsScreenSource().parentFile, "ChatListRowContent.kt").readText()
        val menu = row.requiredSection("onLeaveAndDelete =", "onDismiss =")
        assertTrue("!item.isDm()" in menu)
        assertTrue("!item.group.leaveRequestPending" in menu)
        assertTrue("item.projection?.leaveRequestPending != true" in menu)
        val departure = source.requiredSection("pendingLeaveAndDelete?.let", "ChatListLocalDeleteConfirmation(")
        assertTrue("ChatDepartureBatchDialog(" in departure)
        assertTrue("request.targets.none { it.groupId in leavingAndDeleting }" in departure)
        assertTrue("leavingAndDeleting.add(target.groupId)" in departure)
        assertTrue("leavingAndDeleting.remove(target.groupId)" in departure)
        val localDelete = localDeleteConfirmationSource()
        assertTrue("if (pendingRequest.value !== request) return@ChatDeleteConfirmationDialog" in localDelete)
        assertTrue("request.groupIds.any { it in busyChats }" in localDelete)
        assertTrue("busyChats = leavingAndDeleting" in source)
    }

    private fun localDeleteConfirmationSource(): String =
        appModuleSource("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatListLocalDeleteConfirmation.kt")

    private fun chatsScreenSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatsScreen.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/chats/ChatsScreen.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing ChatsScreen.kt source file")

    private fun controllersSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/ChatsController.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/ChatsController.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing ChatsController.kt source file")

    private fun String.requiredSection(
        start: String,
        end: String,
    ): String {
        val startIndex = indexOf(start)
        require(startIndex >= 0) { "Missing section start: $start" }
        val endIndex = indexOf(end, startIndex + start.length)
        require(endIndex >= 0) { "Missing section end: $end" }
        return substring(startIndex, endIndex)
    }
}
