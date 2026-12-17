package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.awaitOpenedTimelineSubscriptionsClosed
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Batch selection entries projected from a real controller's rendered rows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class SelectableMessageProjectionTest {
    /** Text that lost convergence stays available to bulk copy, while a persisted failure copies nothing. */
    @Test
    fun losingBranchTextStaysCopyableWhilePersistedFailureCopiesNothing() {
        val selections =
            project(
                timelineRecord(LOSING_BRANCH, timelineAt = 1uL, plaintext = TEXT)
                    .copy(invalidationStatus = "LosingBranch"),
                timelineRecord(PERSISTED_FAILURE, timelineAt = 2uL, plaintext = TEXT)
                    .copy(invalidationStatus = "FutureReason"),
            )

        assertEquals(TEXT, selections.getValue(LOSING_BRANCH).action.copyableText)
        assertNull(selections.getValue(PERSISTED_FAILURE).action.copyableText)
    }

    /** Text that lost convergence never forwards, while the same text on a valid row forwards that exact text. */
    @Test
    fun losingBranchTextIsBlockedFromForwardWhileValidTextForwards() {
        val invalidated =
            project(
                timelineRecord(LOSING_BRANCH, timelineAt = 1uL, plaintext = TEXT)
                    .copy(invalidationStatus = "LosingBranch"),
            ).getValue(LOSING_BRANCH).action
        val valid = project(timelineRecord(VALID, timelineAt = 1uL, plaintext = TEXT)).getValue(VALID).action

        assertNull(invalidated.forwardableText)
        assertNull(invalidated.forwardPayload)
        assertEquals(ForwardBlockedReason.Unsupported, invalidated.forwardBlockedReason)
        assertEquals(TEXT, valid.forwardableText)
        assertEquals(
            ForwardMessagePayload.Text(
                sourceGroupIdHex = ConversationTimelineTestIds.GROUP_ID,
                sourceMessageIdHex = VALID,
                text = TEXT,
            ),
            valid.forwardPayload,
        )
        assertNull(valid.forwardBlockedReason)
    }

    /** A held edit is the copy and forward text for its own message only; unedited rows keep their text. */
    @Test
    fun bulkCopyAndForwardUseTheControllersEditedText() {
        val selections =
            project(
                timelineRecord(VALID, timelineAt = 1uL, plaintext = TEXT),
                timelineRecord(UNEDITED, timelineAt = 2uL, plaintext = UNEDITED_TEXT),
                edits = mapOf(VALID to EditState(latestText = EDITED, count = 1, versions = emptyList())),
            )
        val edited = selections.getValue(VALID).action
        val unedited = selections.getValue(UNEDITED).action

        assertEquals(EDITED, edited.copyableText)
        assertEquals(EDITED, edited.forwardableText)
        assertEquals(textPayload(VALID, EDITED), edited.forwardPayload)
        assertEquals(UNEDITED_TEXT, unedited.copyableText)
        assertEquals(UNEDITED_TEXT, unedited.forwardableText)
        assertEquals(textPayload(UNEDITED, UNEDITED_TEXT), unedited.forwardPayload)
    }

    /** Projection-deleted rows are confirmed placeholders that always route to a local hide. */
    @Test
    fun projectionDeletedPlaceholdersAreRoutedToLocalHideOnly() {
        val own =
            timelineRecord(OWN_DELETED, timelineAt = 1uL)
                .copy(sender = ConversationTimelineTestIds.ACCOUNT_ID, direction = "sent", deleted = true)
        val others = timelineRecord(OTHER_DELETED, timelineAt = 2uL).copy(deleted = true)
        val selections = project(own, others)

        for (id in listOf(OWN_DELETED, OTHER_DELETED)) {
            val selection = selections.getValue(id)
            assertTrue(selection.action.deleted)
            assertFalse(selection.action.canDeleteForEveryone)
        }
        val operations =
            batchDeleteAttempts(selections.values.toList(), BatchDeleteScope.EVERYONE).map { it.operation }
        assertEquals(List(2) { BatchDeleteOperationKind.HideLocally }, operations)
        // The same rows, if live, would be deletable for everyone: the author's and an admin's.
        val live = project(timelineRecord(OTHER_DELETED, timelineAt = 2uL)).getValue(OTHER_DELETED)
        assertTrue(live.action.canDeleteForEveryone)
    }

    /** A live row selects, and a deleted row selects only while local cleanup is available. */
    @Test
    fun placeholderSelectabilityFollowsLocalCleanupAvailability() {
        val deleted = timelineRecord(OTHER_DELETED, timelineAt = 2uL).copy(deleted = true)
        val live = timelineRecord(VALID, timelineAt = 1uL)

        val withCleanup = project(live, deleted)
        assertEquals(setOf(VALID, OTHER_DELETED), withCleanup.keys)
        assertFalse(withCleanup.getValue(VALID).action.deleted)
        assertTrue(withCleanup.getValue(OTHER_DELETED).action.deleted)

        // A pending invitation cannot clean up locally, so the placeholder stays read-only.
        val readOnly = project(live, deleted, group = conversationTimelineTestGroup().copy(pendingConfirmation = true))
        assertEquals(setOf(VALID), readOnly.keys)
    }

    /** An optimistic id has no stored copy to hide, so a deleted one is never selectable. */
    @Test
    fun deletedOptimisticIdsAreNotSelectable() {
        val optimistic = "11111111-2222-3333-4444-555555555555"
        val selections = project(timelineRecord(optimistic, timelineAt = 1uL).copy(deleted = true))
        assertTrue(selections.isEmpty())
    }

    /** Everyone scope: one protocol delete for the live row and local hides for the two placeholders. */
    @Test
    fun everyoneScopeSendsOnlyTheLiveRowToTheProtocolDelete() =
        runTest {
            val selections =
                project(
                    timelineRecord(VALID, timelineAt = 1uL),
                    timelineRecord(OWN_DELETED, timelineAt = 2uL)
                        .copy(sender = ConversationTimelineTestIds.ACCOUNT_ID, direction = "sent", deleted = true),
                    timelineRecord(OTHER_DELETED, timelineAt = 3uL).copy(deleted = true),
                )
            val protocol = mutableListOf<String>()
            val hidden = mutableListOf<String>()

            val attempts = batchDeleteAttempts(orderedBatchSelections(selections.values), BatchDeleteScope.EVERYONE)
            val result =
                executeBatchDelete(
                    attempts,
                    deleteForEveryone = {
                        protocol += it.messageIdHex
                        Result.success(Unit)
                    },
                    hideLocally = {
                        hidden += it
                        Result.success(Unit)
                    },
                )

            assertEquals(3, result.outcomes.size)
            assertEquals(listOf(VALID), protocol)
            assertEquals(listOf(OWN_DELETED, OTHER_DELETED), hidden)
        }

    /** Eligibility is derived again from the current projection. */
    @Test
    fun rowDeletedAfterSelectionIsNoLongerSentToTheProtocolDelete() {
        val first = timelineRecord(VALID, timelineAt = 1uL)
        val second = timelineRecord(UNEDITED, timelineAt = 2uL)
        val before = project(first, second)
        assertEquals(
            List(2) { BatchDeleteOperationKind.DeleteForEveryone },
            batchDeleteAttempts(orderedBatchSelections(before.values), BatchDeleteScope.EVERYONE).map { it.operation },
        )

        val after = project(first, second.copy(deleted = true))
        val reconciled =
            reconcileBatchSelections(
                selected = before,
                selectableVisible = after,
                deletedMessageIds = emptySet(),
                invalidVisibleMessageIds = emptySet(),
            )
        val operations =
            batchDeleteAttempts(orderedBatchSelections(reconciled.values), BatchDeleteScope.EVERYONE)
                .associate { it.selection.action.messageId to it.operation }

        assertEquals(BatchDeleteOperationKind.DeleteForEveryone, operations.getValue(VALID))
        assertEquals(BatchDeleteOperationKind.HideLocally, operations.getValue(UNEDITED))
    }

    /**
     * A projector pass after one row changes re-projects that row and reuses every other row's entry, and the result
     * equals a full projection of the same timeline.
     */
    @Test
    fun projectorReprojectsOnlyChangedRows() {
        withController(
            timelineRecord(VALID, timelineAt = 1uL, plaintext = TEXT),
            timelineRecord(UNEDITED, timelineAt = 2uL, plaintext = UNEDITED_TEXT),
        ) { controller ->
            val projector = SelectableMessageProjector(eligibilityNowSeconds = 0uL)
            val first = projector.project(controller.timeline, controller)
            val changed =
                controller.timeline.map { item ->
                    if (item.record.messageIdHex == UNEDITED) {
                        item.copy(record = item.record.copy(plaintext = EDITED))
                    } else {
                        item
                    }
                }
            val second = projector.project(changed, controller)

            assertSame(first.getValue(VALID), second.getValue(VALID))
            assertEquals(EDITED, second.getValue(UNEDITED).action.copyableText)
            assertEquals(projectSelectableMessages(changed, controller, eligibilityNowSeconds = 0uL), second)
        }
    }

    /**
     * An edit changes a row's entry without a new row instance, so only a new projector, which the screen makes when
     * `editsByTarget` changes (pinned by `FreshSweepCoverageTest`), re-projects it.
     */
    @Test
    fun aSharedInputChangeNeedsANewProjector() {
        withController(
            timelineRecord(VALID, timelineAt = 1uL, plaintext = TEXT),
            timelineRecord(UNEDITED, timelineAt = 2uL, plaintext = UNEDITED_TEXT),
        ) { controller ->
            val timeline = controller.timeline
            val projector = SelectableMessageProjector(eligibilityNowSeconds = 0uL)
            projector.project(timeline, controller)
            controller.editsByTarget = mapOf(VALID to EditState(latestText = EDITED, count = 1, versions = emptyList()))

            val reused = projector.project(timeline, controller)
            val renewed = SelectableMessageProjector(eligibilityNowSeconds = 0uL).project(timeline, controller)

            assertEquals("the old projector reuses the row's entry", TEXT, reused.getValue(VALID).action.copyableText)
            assertEquals(EDITED, renewed.getValue(VALID).action.copyableText)
            assertEquals(projectSelectableMessages(timeline, controller, eligibilityNowSeconds = 0uL), renewed)
        }
    }

    /**
     * The selection observer drops a selected row that is still rendered but can no longer join a batch, keeps a
     * selectable one, and leaves an empty selection empty. The rendered timeline, its projection and the invalid ids
     * all come from the screen's own derivations, so a stale or empty lookup fails the test.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun selectionObserverDropsRenderedRowsThatStopBeingSelectable() {
        withController(
            timelineRecord(VALID, timelineAt = 1uL, plaintext = TEXT),
            timelineRecord(UNEDITED, timelineAt = 2uL, plaintext = UNEDITED_TEXT),
        ) { controller ->
            val before = projectSelectableMessages(controller.timeline, controller, eligibilityNowSeconds = 0uL)
            // The row is still rendered, but as a kind that cannot join a batch.
            val rendered =
                controller.timeline.map { row ->
                    if (row.record.messageIdHex != UNEDITED) return@map row
                    row.copy(record = row.record.copy(kind = NON_CHAT_KIND))
                }
            val index =
                ConversationTimelineSelectionIndex(
                    rendered,
                    lazy { projectSelectableMessages(rendered, controller, eligibilityNowSeconds = 0uL) },
                )
            assertEquals(setOf(UNEDITED), index.invalidVisibleMessageIds)
            val selected = mutableStateMapOf(VALID to before.getValue(VALID), UNEDITED to before.getValue(UNEDITED))
            val empty = mutableStateMapOf<String, BatchMessageSelection>()
            runTest {
                val observers =
                    listOf(selected, empty).map { selection ->
                        launch(UnconfinedTestDispatcher(testScheduler)) {
                            observeBatchSelectionCache(
                                controller = controller,
                                selectedMessages = selection,
                                timeline = index,
                                pendingTimelineRemovedMessageIds = emptySet(),
                                eligibilityNowSeconds = 0uL,
                                mediaCacheRevisionState = mutableLongStateOf(0L),
                            )
                        }
                    }

                assertEquals(mapOf(VALID to before.getValue(VALID)), selected.toMap())
                assertTrue(empty.isEmpty())
                observers.forEach { it.cancel() }
            }
        }
    }

    /** With nothing selected the observer reads no timeline row, so an arrival builds no selection lookup (#4944). */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anEmptySelectionLeavesTheTimelineLookupsUnbuilt() {
        withController(timelineRecord(VALID, timelineAt = 1uL, plaintext = TEXT)) { controller ->
            val timeline = CountingTimeline(controller.timeline)
            val selectable = lazy { projectSelectableMessages(timeline, controller, eligibilityNowSeconds = 0uL) }
            val index = ConversationTimelineSelectionIndex(timeline, selectable)
            runTest {
                val observer =
                    launch(UnconfinedTestDispatcher(testScheduler)) {
                        observeBatchSelectionCache(
                            controller = controller,
                            selectedMessages = mutableStateMapOf(),
                            timeline = index,
                            pendingTimelineRemovedMessageIds = emptySet(),
                            eligibilityNowSeconds = 0uL,
                            mediaCacheRevisionState = mutableLongStateOf(0L),
                        )
                    }

                assertEquals(0, timeline.reads)
                assertFalse(selectable.isInitialized())
                val visible = controller.timeline.single()
                assertTrue(visible.canJoinMessageBatch(controller))
                assertFalse(selectable.isInitialized())
                assertTrue(index.selectableMessages.containsKey(VALID))
                assertTrue(selectable.isInitialized())
                observer.cancel()
            }
        }
    }

    /** The text forward payload a message in the fixture group carries. */
    private fun textPayload(
        messageId: String,
        text: String,
    ) = ForwardMessagePayload.Text(
        sourceGroupIdHex = ConversationTimelineTestIds.GROUP_ID,
        sourceMessageIdHex = messageId,
        text = text,
    )

    /** Opens a controller on [records] with [edits] and projects its timeline as batch selection does. */
    private fun project(
        vararg records: TimelineMessageRecordFfi,
        edits: Map<String, EditState> = emptyMap(),
        group: AppGroupRecordFfi = conversationTimelineTestGroup(),
    ): Map<String, BatchMessageSelection> =
        withController(*records, edits = edits, group = group) { controller ->
            projectSelectableMessages(controller.timeline, controller, eligibilityNowSeconds = 0uL)
        }

    /** Opens a controller on [records] with [edits] applied, runs [block] once it has rendered them, then closes it. */
    private fun <T> withController(
        vararg records: TimelineMessageRecordFfi,
        edits: Map<String, EditState> = emptyMap(),
        group: AppGroupRecordFfi = conversationTimelineTestGroup(),
        block: (ConversationController) -> T,
    ): T {
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(ScriptedConversationTimelineSubscription(timelinePage(*records))),
                group = group,
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = group,
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        return try {
            awaitConversationCondition {
                controller.timeline.size == records.size &&
                    (controller.canSendMessages || (group.pendingConfirmation && controller.membersVerified))
            }
            if (edits.isNotEmpty()) controller.editsByTarget = edits
            block(controller)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    private companion object {
        const val TEXT = "hello"
        const val EDITED = "hello, edited"
        const val UNEDITED = "unedited"
        const val UNEDITED_TEXT = "left as sent"
        const val LOSING_BRANCH = "losing-branch"
        const val PERSISTED_FAILURE = "persisted-failure"
        const val VALID = "valid"

        /** A reaction: rendered in some timelines, never a chat message a batch can hold. */
        const val NON_CHAT_KIND = 7uL
        const val OWN_DELETED = "own-deleted"
        const val OTHER_DELETED = "other-deleted"
    }
}
