package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.common.ClipboardCopier
import dev.ipf.whitenoise.android.ui.conversation.BatchForwardSnapshotEffect
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchDeleteStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchForwardHost
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchSelection
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveFallback
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import dev.ipf.whitenoise.android.ui.conversation.rememberConversationBatchSelectionUiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

/**
 * Part of the [RestoredForwardSourceCoverageTest] gate (#6383): an open batch picker checks each captured text's
 * source at Confirm. A text whose source is gone stays behind and the rest of the batch goes, while an edited source
 * still forwards the text the picker captured.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BatchForwardTextSourceGateTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val controllers = mutableListOf<ConversationController>()
    private val chatsControllers = mutableListOf<ChatsController>()

    /** Releases controllers and their temporary probe caches after each test. */
    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.appState.attachChatsController(null)
            controller.onCleared()
            cleanupForwardProbeTempDir(controller)
        }
        controllers.clear()
        chatsControllers.forEach(ChatsController::onCleared)
        chatsControllers.clear()
    }

    /** Text A is deleted while the batch picker is open with A and B, and B is edited: B goes and A doesn't. */
    @Test
    fun aTextDeletedWhileTheBatchPickerIsOpenStaysBehind() {
        val mdk = ConcurrentHashMap(mapOf(A_ID to RECORD_A, B_ID to RECORD_B))
        val batch = openBatchPicker(mdk)
        mdk[A_ID] = RECORD_A.copy(deleted = true)
        mdk[B_ID] = RECORD_B.copy(plaintext = "edited", edit = TimelineEditSummaryFfi(1uL, "ed-b", 95uL))
        composeRule.runOnIdle {
            batch.conversation.deletedMessageIds = setOf(A_ID)
            // The screen drops a deleted row that stays on screen from the selection, so B is still eligible.
            batch.selected.remove(A_ID)
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        val left =
            batch.actionStates.forwardSnapshot.value
                .orEmpty()
                .texts()
        assertEquals("the deleted text must leave the batch", listOf(TEXT_B), left)
        confirm()
        val forward = awaitForwardStarted(batch.conversation)
        assertEquals("only B may be forwarded", 1, forward.targets.single().totalMessages)
    }

    /**
     * MDK no longer holds text A while the chat still shows it. Confirm does not send A: the picker drops it under
     * the same request id, persists B alone immediately, and clears the persisted entry once Send finishes.
     */
    @Test
    fun aTextMdkNoLongerHoldsIsCaughtAtConfirm() {
        val mdk = ConcurrentHashMap(mapOf(A_ID to RECORD_A, B_ID to RECORD_B))
        val batch = openBatchPicker(mdk)
        composeRule.waitUntil(timeoutMillis = 5_000) { batch.persistedTexts() == listOf(TEXT_A, TEXT_B) }
        val initialRequestId = requireNotNull(batch.store.current?.requestId)

        mdk.remove(A_ID)
        confirm()
        composeRule.waitForIdle()
        val firstForward = batch.conversation.appState.forwarding.state.value
        assertTrue(
            "a text MDK no longer holds must not be forwarded",
            firstForward == null || firstForward.targets.single().totalMessages == 1,
        )
        if (firstForward == null) {
            composeRule.waitUntil(timeoutMillis = 5_000) {
                batch.actionStates.forwardSnapshot.value
                    ?.texts() == listOf(TEXT_B) &&
                    batch.persistedTexts() == listOf(TEXT_B)
            }
            assertEquals("reduction must keep the same request id", initialRequestId, batch.store.current?.requestId)
            assertEquals(listOf(DESTINATION), batch.store.current?.selectedGroupIds)
            confirm()
        }
        val forward = awaitForwardStarted(batch.conversation)
        assertEquals("only B may be forwarded", 1, forward.targets.single().totalMessages)
        composeRule.waitUntil(timeoutMillis = 5_000) { batch.store.current == null }
        assertNull("sending the reduced batch must clear persistence", batch.store.current)
    }

    /**
     * Closing the batch picker after Confirm drops deleted text A clears the persisted entry under the same request
     * id instead of stranding the original batch in storage.
     */
    @Test
    fun closingAfterConfirmDropsADeletedTextClearsPersistence() {
        val mdk = ConcurrentHashMap(mapOf(A_ID to RECORD_A, B_ID to RECORD_B))
        val batch = openBatchPicker(mdk)
        composeRule.waitUntil(timeoutMillis = 5_000) { batch.persistedTexts() == listOf(TEXT_A, TEXT_B) }
        val initialRequestId = requireNotNull(batch.store.current?.requestId)

        mdk.remove(A_ID)
        confirm()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            batch.actionStates.forwardSnapshot.value
                ?.texts() == listOf(TEXT_B) &&
                batch.persistedTexts() == listOf(TEXT_B)
        }
        assertEquals("reduction must keep the same request id", initialRequestId, batch.store.current?.requestId)

        val closeLabel = ApplicationProvider.getApplicationContext<Context>().getString(R.string.close)
        composeRule.onNodeWithContentDescription(closeLabel).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) { batch.store.current == null }
        assertNull("closing the reduced batch must clear persistence", batch.store.current)
    }

    /**
     * Opens the batch picker on loaded texts A and B, with MDK answering lookups from [mdk], and chooses the
     * destination.
     */
    private fun openBatchPicker(mdk: Map<String, TimelineMessageRecordFfi>): OpenBatch {
        val conversation =
            createForwardLocalProbeController(
                controllers = controllers,
                extraRecords = listOf(RECORD_A, RECORD_B),
                onOpenMessageWindow = { id -> mdk[id] },
            ) { emptyList() }
        val store = ForwardTestPendingStore.install(conversation)
        ForwardTestPendingStore.attachDestinationChats(conversation, chatsControllers, listOf(DESTINATION))
        conversation.appState.accountListLoaded = true
        composeRule.waitUntil(timeoutMillis = 5_000) {
            conversation.timeline.count { it.record.messageIdHex in setOf(A_ID, B_ID) } == 2
        }
        val selections = projectSelectableMessages(conversation.timeline, conversation, 10uL)
        val selected = mutableStateMapOf(A_ID to selections.getValue(A_ID), B_ID to selections.getValue(B_ID))
        val actionStates = ConversationBatchActionStates()
        mountBatchPicker(conversation, selected, actionStates)
        composeRule.runOnIdle {
            actionStates.forwardSnapshot.value =
                listOf(A_ID, B_ID).map { requireNotNull(selected.getValue(it).action.forwardPayload) }
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat.row.$DESTINATION").performClick()
        composeRule.waitForIdle()
        return OpenBatch(conversation, selected, actionStates, store)
    }

    /** Mounts the conversation's batch forward host together with the effect that keeps its snapshot current. */
    private fun mountBatchPicker(
        conversation: ConversationController,
        selected: SnapshotStateMap<String, BatchMessageSelection>,
        actionStates: ConversationBatchActionStates,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.setContent {
            val uiState =
                rememberConversationBatchSelectionUiState(
                    selectedMessages = selected,
                    chatId = conversation.group.groupIdHex,
                    activeAccountRef = conversation.boundAccountRef,
                    runtimeGeneration = conversation.appState.runtimeGeneration,
                    composerGate = ComposerGate.COMPOSER,
                    restrictLocalActions = false,
                    appState = conversation.appState,
                )
            val batch =
                ConversationBatchSelection(
                    selectionMode = selected.isNotEmpty(),
                    uiState = uiState,
                    selectedMessages = selected,
                    actionStates = actionStates,
                    deleteStates = remember { ConversationBatchDeleteStates() },
                    clipboard = remember { ClipboardCopier(context, {}, {}) },
                    documentSaveFallback = remember { DocumentSaveFallback { _, _, _, _ -> } },
                )
            BatchForwardSnapshotEffect(batch)
            ConversationBatchForwardHost(batch, conversation, conversation.appState)
        }
    }

    /** Chooses the destination again if the picker has none chosen, then taps Confirm. */
    private fun confirm() {
        composeRule.waitForIdle()
        if (!isConfirmEnabled()) composeRule.onNodeWithTag("chat.row.$DESTINATION").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("forward.confirm").assertIsEnabled().performClick()
    }

    /** True when the picker's Confirm button is enabled. */
    private fun isConfirmEnabled(): Boolean =
        runCatching {
            composeRule.onNodeWithTag("forward.confirm").assertIsEnabled()
            true
        }.getOrDefault(false)

    /** Waits for [conversation]'s forward to start and returns its first snapshot. */
    private fun awaitForwardStarted(conversation: ConversationController): ForwardOperationSnapshot {
        composeRule.waitUntil(timeoutMillis = 5_000) { conversation.appState.forwarding.state.value != null }
        return requireNotNull(conversation.appState.forwarding.state.value)
    }

    /** The text bodies currently persisted in this picker's store, or null when nothing is persisted. */
    private fun OpenBatch.persistedTexts(): List<String>? = store.current?.let { it.payloads.texts() }

    /** The text bodies of this list's text payloads, in order. */
    private fun List<ForwardMessagePayload>.texts() = filterIsInstance<ForwardMessagePayload.Text>().map { it.text }

    /** The open batch picker's conversation, its live selection, its action states and its pending-forward store. */
    private class OpenBatch(
        val conversation: ConversationController,
        val selected: SnapshotStateMap<String, BatchMessageSelection>,
        val actionStates: ConversationBatchActionStates,
        val store: ForwardTestPendingStore,
    )

    private companion object {
        val A_ID = "a7".repeat(32)
        val B_ID = "b7".repeat(32)
        const val TEXT_A = "first words"
        const val TEXT_B = "second words"
        const val DESTINATION = "dest-a"
        val RECORD_A = timelineRecord(A_ID, 3uL, plaintext = TEXT_A)
        val RECORD_B = timelineRecord(B_ID, 4uL, plaintext = TEXT_B)
    }
}
