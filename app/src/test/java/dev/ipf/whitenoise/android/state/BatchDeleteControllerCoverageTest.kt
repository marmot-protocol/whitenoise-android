package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the batch-delete wiring inside the conversation screen that no behavior test drives: per-item results, the
 * retry state's owner keys, the submission guard and the cancellation path.
 */
class BatchDeleteControllerCoverageTest {
    private val source = AppStateSendLockCoverageTest()

    /**
     * Batch delete keeps each item's structured result without a snackbar per item and builds its retry state from
     * the whole batch. The controller's delete itself is owned by `ConversationDeleteForEveryoneTest`, and the local
     * hide wiring by `ConversationPlaceholderDragDeleteTest`.
     */
    @Test
    fun batchDeleteKeepsStructuredResultsForItsRetryState() {
        val conversation = source.conversationScreenSource().readText()

        assertTrue(
            "batch deletion must retain structured commit failures without emitting one snackbar per item",
            "controller.deleteMessageResult(record, presentFailure = false)" in conversation &&
                "BatchDeleteRetryState.from(result)" in conversation,
        )
    }

    @Test
    fun batchDeleteRetryStateIsScopedToConversationOwnerAndGuardsRecomposition() {
        val conversation = source.conversationScreenSource().readText().replace(Regex("\\s+"), " ")
        val mainShell = mainShellSource().readText().replace(Regex("\\s+"), " ")
        // The owner account follows the conversation, not the live active ref,
        // so a notification-routed early open keeps one owner across the
        // account-switch flip while real owner changes still reset the state.
        val ownerKeys = "controller, chat.id, conversationAccountRef, appState.runtimeGeneration"
        val cancellationStart = conversation.indexOf("catch (cancellation: CancellationException)")
        val cancellationEnd = conversation.indexOf("finally", cancellationStart)

        assertTrue(
            "failed selections, retry state, and the submission guard must reset together when their owner changes",
            "val selectedMessages = presentationState.selectedMessages" in conversation &&
                "surfaceState ?: rememberConversationSurfaceState(" in conversation &&
                "controllerIdentity = controller" in conversation &&
                "val batchDeleteStates = remember($ownerKeys) { ConversationBatchDeleteStates() }" in conversation &&
                "val batchDeleteSubmissionGuard = batchDeleteStates.submissionGuard" in conversation &&
                "var batchDeleteRetryState by batchDeleteStates.retryState" in conversation,
        )
        assertConversationSurfaceOwnership(mainShell)
        assertTrue(
            "recomposition or repeated taps must not start a second delete while the scoped attempt is active",
            "if (attempts.isEmpty() || !batchDeleteSubmissionGuard.tryStart()) return" in conversation &&
                "batchDeleteSubmissionGuard.finish()" in conversation,
        )
        assertTrue(
            "cancellation must preserve first-attempt failures, reconcile completed work, " +
                "and propagate without publishing an error",
            cancellationStart >= 0 &&
                cancellationEnd > cancellationStart &&
                "completedOutcomes" in conversation.substring(cancellationStart, cancellationEnd) &&
                "BatchDeleteRetryState.from(completedResult)" in
                conversation.substring(cancellationStart, cancellationEnd) &&
                "throw cancellation" in conversation.substring(cancellationStart, cancellationEnd) &&
                "appState.present" !in conversation.substring(cancellationStart, cancellationEnd),
        )
    }

    private fun assertConversationSurfaceOwnership(mainShell: String) {
        assertTrue("rememberConversationSurfaceState(" in mainShell)
        assertTrue("controllerIdentity = selectedConversationController" in mainShell)
        assertTrue("chatId = controllerChatId" in mainShell)
        assertTrue("accountRef = conversationAccountRef" in mainShell)
        assertTrue("chatId = openChat.id" in mainShell)
        assertTrue("accountRef = accountRef" in mainShell)
        assertTrue("runtimeGeneration = appState.runtimeGeneration" in mainShell)
        assertTrue("surfaceState = selectedConversationSurfaceState" in mainShell)
    }

    private fun mainShellSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/navigation/MainShell.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing MainShell.kt source file")
}
