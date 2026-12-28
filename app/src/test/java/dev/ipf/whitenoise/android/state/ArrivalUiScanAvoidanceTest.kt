package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.BatchMessageSelection
import dev.ipf.whitenoise.android.ui.conversation.ConversationBatchActionStates
import dev.ipf.whitenoise.android.ui.conversation.ConversationTimelineSelectionIndex
import dev.ipf.whitenoise.android.ui.conversation.agent.rememberSubagentBar
import dev.ipf.whitenoise.android.ui.conversation.observeBatchSelectionCache
import dev.ipf.whitenoise.android.ui.conversation.projectSelectableMessages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Guards Compose and controller UI-integration arrival scan-avoidance invariants for #4944:
 * - [observeBatchSelectionCache] exits immediately on null timeline and reconciles pending removals.
 * - `ConversationSelectionEffect.kt` captures `pendingTimelineRemovedMessageIds` once in the same selection effect.
 * - [rememberSubagentBar] avoids reading or subscribing to `controller.timeline` when waiting is empty.
 * - [emojiSourceRows] skips scans when guarded false, honors optimistic edits, and wakes `snapshotFlow` on arrival.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ArrivalUiScanAvoidanceTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * Proves [observeBatchSelectionCache] exits immediately on null timeline (never discarding a restored failed-edit
     * selection via a stale observer) and still drops selections named in pending removals when active.
     */
    @Test
    fun observeBatchSelectionCacheStopsWhenNullAndReconcilesPendingRemovals() {
        val targetId = hexId(10)
        val controller = testController()
        val failedRow = arrivalProjectedRow(10, "editing").copy(status = MessageStatus.Failed)
        val restoredRow = arrivalProjectedRow(10, "restored").copy(status = MessageStatus.Sent)
        val selectionTimelineState = mutableStateOf(selectionIndex(listOf(failedRow), controller))
        val selectedMessages = mutableStateMapOf<String, BatchMessageSelection>()
        val pendingRemovalsState = mutableStateOf(emptySet<String>())
        val actionStates = seededDirtyProbeStates()
        val mediaRevision = mutableLongStateOf(0L)
        try {
            composeRule.setContent {
                val active = selectionTimelineState.value.takeIf { selectedMessages.isNotEmpty() }
                val pendingRemovals = pendingRemovalsState.value
                LaunchedEffect(controller, selectedMessages, active, pendingRemovals) {
                    observeBatchSelectionCache(
                        controller = controller,
                        selectedMessages = selectedMessages,
                        timeline = active,
                        pendingTimelineRemovedMessageIds = pendingRemovals,
                        eligibilityNowSeconds = 0uL,
                        mediaCacheRevisionState = mediaRevision,
                        actionStates = actionStates,
                    )
                }
            }
            composeRule.waitForIdle()
            assertProbeStatesCleared(actionStates)
            val restoredList = listOf(restoredRow)
            selectionTimelineState.value = selectionIndex(restoredList, controller)
            composeRule.waitForIdle()

            val restoredSelection =
                projectSelectableMessages(restoredList, controller, eligibilityNowSeconds = 0uL).getValue(targetId)
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnUiThread { selectedMessages[targetId] = restoredSelection }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            assertTrue("restored row selection must not be discarded by a stale observer", targetId in selectedMessages)

            composeRule.mainClock.autoAdvance = true
            composeRule.runOnUiThread {
                selectionTimelineState.value = selectionIndex(emptyList(), controller)
                pendingRemovalsState.value = setOf(targetId)
            }
            composeRule.waitForIdle()
            assertFalse("pending timeline removal must drop the selection", targetId in selectedMessages)
        } finally {
            controller.onCleared()
        }
    }

    /** Proves `ConversationScreen.kt` gates selection observation and shares one immutable removal set. */
    @Test
    fun conversationScreenWiresActiveSelectionTimelineAndSharedPendingRemovals() {
        val directory =
            listOf(
                File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation"),
                File("src/main/java/dev/ipf/whitenoise/android/ui/conversation"),
            ).first(File::exists)
        val source = directory.resolve("ConversationScreen.kt").readText()
        assertTrue(
            "ConversationScreen must derive nullable activeSelectionTimeline from selectionMode",
            "val activeSelectionTimeline = selectionTimeline.takeIf { selectionMode }" in source,
        )
        assertTrue(
            "ConversationScreen must hand the nullable timeline to the selection effect",
            "        activeSelectionTimeline,\n" in
                source.substringAfter("ConversationSelectionEffect(").substringBefore("\n    )"),
        )
        val effectBlock = directory.resolve("ConversationSelectionEffect.kt").readText().substringAfter("{\n")
        assertEquals(
            "Removal retirement and selection observation must share one LaunchedEffect",
            1,
            Regex("LaunchedEffect\\(").findAll(effectBlock).count(),
        )
        val effectBody = effectBlock.substringAfter(") {")
        val capturePos =
            effectBody.indexOf("val pendingTimelineRemovals = controller.pendingTimelineRemovedMessageIds")
        val retireCall = "translator.retireRemovals(pendingTimelineRemovals, controller::acknowledgeTimelineRemovals)"
        val retirePos = effectBody.indexOf(retireCall)
        val observePos = effectBody.indexOf("observeBatchSelectionCache(")
        assertTrue(
            "Single effect body must capture pendingTimelineRemovals once, retire them, then pass them to observer",
            capturePos in 0 until retirePos &&
                retirePos < observePos &&
                "timeline = activeSelectionTimeline," in effectBody &&
                "pendingTimelineRemovedMessageIds = pendingTimelineRemovals," in effectBody,
        )
    }

    /** Proves [rememberSubagentBar] neither subscribes to nor scans `controller.timeline` when waiting is empty. */
    @Test
    fun subagentBarSkipsTimelineSubscriptionAndScanWhenWaitingIsEmpty() {
        val controller = testController()
        val rows = (1..200).map { arrivalProjectedRow(it, "m$it") }
        var compositions = 0
        try {
            controller.publishTimelineSnapshot(
                nextTimeline = rows,
                mayContainHiddenRows = false,
                mayHaveRetentionExpiries = false,
                mayContainAgentItems = false,
                mayContainAgentSettlements = false,
                mayContainEmojiSources = false,
            )
            composeRule.setContent {
                compositions += 1
                val bar = rememberSubagentBar(controller, emptyList())
                assertNull(bar.state)
                assertTrue(bar.waitingRowIds.isEmpty())
            }
            composeRule.waitForIdle()
            assertEquals(1, compositions)

            composeRule.runOnUiThread {
                controller.publishTimelineSnapshot(
                    nextTimeline = rows + arrivalProjectedRow(201, "m201"),
                    mayContainHiddenRows = false,
                    mayHaveRetentionExpiries = false,
                    mayContainAgentItems = false,
                    mayContainAgentSettlements = false,
                    mayContainEmojiSources = false,
                )
            }
            composeRule.waitForIdle()
            assertEquals(
                "subagent bar must not subscribe to controller.timeline when waiting is empty",
                1,
                compositions,
            )
        } finally {
            controller.onCleared()
        }
    }

    /** Proves [emojiSourceRows] skips scans when guarded false and honors optimistic edits. */
    @Test
    fun emojiSourceRowsSkipsScanWhenAbsentAndHonorsOptimisticEdits() {
        val controller = testController()
        val texts = ReceivedCodeTexts()
        try {
            val baseRows = (1..50).map { arrivalProjectedRow(it, "hello $it") }
            val imageEmojiRow =
                arrivalProjectedRow(
                    51,
                    "hi :customwave:",
                    media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, arrivalSampleImageReference())),
                )
            val rowsWithEmoji = baseRows + imageEmojiRow
            controller.publishTimelineSnapshot(
                nextTimeline = rowsWithEmoji,
                mayContainHiddenRows = false,
                mayHaveRetentionExpiries = false,
                mayContainAgentItems = false,
                mayContainAgentSettlements = false,
                mayContainEmojiSources = false,
            )
            controller.publishTimelineSnapshot(
                nextTimeline = rowsWithEmoji.toList(),
                mayContainHiddenRows = false,
                mayHaveRetentionExpiries = false,
                mayContainAgentItems = false,
                mayContainAgentSettlements = false,
                mayContainEmojiSources = false,
            )
            assertFalse(controller.timelineMayContainEmojiSources)
            assertTrue(
                "O(1) flag guard must short-circuit even with a matching row",
                controller.emojiSourceRows(texts).isEmpty(),
            )

            controller.optimisticEdits[imageEmojiRow.record.messageIdHex] =
                OptimisticEdit(
                    text = "hi :customwave:",
                    preEditText = "hi",
                    status = MessageStatus.Sent,
                )
            controller.publishTimelineSnapshot(
                nextTimeline = rowsWithEmoji,
                mayContainHiddenRows = false,
                mayHaveRetentionExpiries = false,
                mayContainAgentItems = false,
                mayContainAgentSettlements = false,
            )
            assertTrue(controller.timelineMayContainEmojiSources)
            assertEquals(
                listOf(imageEmojiRow.record.messageIdHex),
                controller.emojiSourceRows(texts).map { it.messageIdHex },
            )
        } finally {
            controller.onCleared()
        }
    }

    /** Proves guarded [emojiSourceRows] wakes `snapshotFlow` on arrival and fails safe on direct setters. */
    @Test
    fun emojiSourceRowsWakesSnapshotFlowAndFailsSafeOnDirectSetter() {
        val controller = testController()
        val texts = ReceivedCodeTexts()
        try {
            val baseRows = (1..50).map { arrivalProjectedRow(it, "hello $it") }
            val imageEmojiRow =
                arrivalProjectedRow(
                    51,
                    "hi :customwave:",
                    media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, arrivalSampleImageReference())),
                )
            val rowsWithEmoji = baseRows + imageEmojiRow
            val emissions = mutableListOf<List<String>>()
            publishGuardedTimeline(controller, baseRows, mayContainEmojiSources = false)
            composeRule.setContent {
                LaunchedEffect(controller) {
                    val flowTexts = ReceivedCodeTexts()
                    snapshotFlow { controller.emojiSourceRows(flowTexts) }.collect { found ->
                        emissions += found.map { it.messageIdHex }
                    }
                }
            }
            composeRule.waitForIdle()
            assertEquals(listOf(emptyList<String>()), emissions)

            composeRule.runOnUiThread {
                publishGuardedTimeline(controller, rowsWithEmoji, mayContainEmojiSources = true)
            }
            composeRule.waitForIdle()
            assertEquals(listOf(emptyList(), listOf(imageEmojiRow.record.messageIdHex)), emissions)

            // Reset to a guarded false publication before testing the direct-setter fail-safe.
            publishGuardedTimeline(controller, baseRows, mayContainEmojiSources = false)
            assertFalse(controller.timelineMayContainEmojiSources)
            assertFalse(controller.timelineMayContainAgentItems)

            val counting = ArrivalCountingTimelineList(rowsWithEmoji.drop(1))
            controller.timeline = counting
            val readsBefore = counting.elementReads
            assertTrue(controller.timelineMayContainEmojiSources)
            assertTrue(controller.timelineMayContainAgentItems)
            assertEquals(
                listOf(imageEmojiRow.record.messageIdHex),
                controller.emojiSourceRows(texts).map { it.messageIdHex },
            )
            assertEquals("direct setter bypass must scan every row", counting.size, counting.elementReads - readsBefore)
        } finally {
            controller.onCleared()
        }
    }

    /** Publishes [rows] with all scan flags cleared except [mayContainEmojiSources]. */
    private fun publishGuardedTimeline(
        controller: ConversationController,
        rows: List<TimelineMessage>,
        mayContainEmojiSources: Boolean,
    ) {
        controller.publishTimelineSnapshot(
            nextTimeline = rows,
            mayContainHiddenRows = false,
            mayHaveRetentionExpiries = false,
            mayContainAgentItems = false,
            mayContainAgentSettlements = false,
            mayContainEmojiSources = mayContainEmojiSources,
        )
    }

    /** Seeds every transient native probe field on [ConversationBatchActionStates] to prove full cleanup. */
    private fun seededDirtyProbeStates(): ConversationBatchActionStates {
        val slot = ForwardLocalAttachmentSlot(hexId(99), 0)
        return ConversationBatchActionStates().apply {
            forwardProbeInFlight.value = true
            lastKnownAvailableNativeSlots += slot
            settledNativeSlots[slot] =
                ForwardNativeSlotVerdict(
                    accountRef = "account-4944",
                    runtimeGeneration = 1,
                    revision = 1L,
                    available = true,
                    authoritative = true,
                )
            retainedOffWindowMediaByMessage[hexId(99)] =
                ForwardMessagePayload.Media(
                    sourceGroupIdHex = "bb".repeat(32),
                    sourceMessageIdHex = hexId(99),
                    caption = null,
                    attachments = emptyList(),
                )
        }
    }

    /** Asserts every transient native probe field on [actionStates] was cleared on empty selection. */
    private fun assertProbeStatesCleared(actionStates: ConversationBatchActionStates) {
        assertFalse("null timeline must clear in-flight probe flag", actionStates.forwardProbeInFlight.value)
        assertTrue(
            "null timeline must clear cached native slots",
            actionStates.lastKnownAvailableNativeSlots.isEmpty(),
        )
        assertTrue("null timeline must clear settled native slots", actionStates.settledNativeSlots.isEmpty())
        assertTrue(
            "null timeline must clear retained off-window media",
            actionStates.retainedOffWindowMediaByMessage.isEmpty(),
        )
    }

    /** Builds a lazy [ConversationTimelineSelectionIndex] over [rows] for selection-effect tests. */
    private fun selectionIndex(
        rows: List<TimelineMessage>,
        controller: ConversationController,
    ): ConversationTimelineSelectionIndex =
        ConversationTimelineSelectionIndex(
            renderedTimeline = rows,
            projection = lazy { projectSelectableMessages(rows, controller, eligibilityNowSeconds = 0uL) },
        )

    /** Creates a minimal isolated [ConversationController] for Compose scan-avoidance tests. */
    private fun testController(): ConversationController {
        val accountRef = "account-4944"
        val accountId = "aa".repeat(32)
        val groupId = "bb".repeat(32)
        val appState =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(StateBNoDrafts),
                accountIdHexResolver = { accountId },
                accounts = listOf(stateBAccount(accountRef, accountId)),
                activeAccountRef = accountRef,
            )
        val group =
            stateBGroupRecord().copy(
                groupIdHex = groupId,
                profilePresent = true,
                name = "Test",
                admins = listOf(accountId),
            )
        return ConversationController(
            appState = appState,
            initialGroup = group,
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    listOf(AppGroupMemberRecordFfi(memberIdHex = accountId, account = accountRef, local = true)),
                ),
        )
    }
}
