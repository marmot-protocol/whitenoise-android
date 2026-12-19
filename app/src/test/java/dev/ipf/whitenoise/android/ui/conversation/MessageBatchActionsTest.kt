package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.core.ForwardAttachmentSource
import dev.ipf.whitenoise.android.core.ForwardBlockedReason
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class MessageBatchActionsTest {
    @Test
    fun forwardEligibilityRefreshesAtTheNextRetentionBoundary() {
        assertEquals(
            500L,
            forwardEligibilityRefreshDelayMillis(
                retentionExpiries = listOf(99uL, 101uL, 120uL),
                nowMillis = 100_500L,
            ),
        )
        assertNull(
            forwardEligibilityRefreshDelayMillis(
                retentionExpiries = listOf(99uL, 100uL),
                nowMillis = 100_500L,
            ),
        )
    }

    @Test
    fun submissionGuardRejectsRecompositionDoubleSubmitUntilCompletion() {
        val guard = BatchDeleteSubmissionGuard()
        assertTrue(guard.tryStart())
        assertFalse(guard.tryStart())
        guard.finish()
        assertTrue(guard.tryStart())
    }

    @Test
    fun forwardSheetClosesWhenSelectedRowsLoseTheirLastForwardableBody() {
        val selectedRowsStillPresent =
            listOf(
                BatchMessageActionItem("m1", "alice", "Alice", "caption", null, canDeleteForEveryone = false),
            )
        val afterEligibilityLost =
            batchForwardSheetOpenForBodies(
                currentlyOpen = true,
                forwardBodies = batchForwardBodies(selectedRowsStillPresent),
            )
        assertFalse(afterEligibilityLost)
        assertFalse(
            batchForwardSheetOpenForBodies(
                currentlyOpen = afterEligibilityLost,
                forwardBodies = listOf("eligible again"),
            ),
        )
    }

    /** Copy keeps send order and prefixes senders only when more than one sender has copyable text. */
    @Test
    fun copyPrefixesSendersOnlyWhenSeveralSendersHaveCopyableText() {
        listOf(
            // Multiple senders keep send order, get prefixes and skip non-text rows.
            listOf(textItem("m1", "alice", "hi", "hi"), textItem("m2", "bob"), textItem("m3", "bob", "hey", "hey")) to
                "Alice: hi\nBob: hey",
            // Other senders without copyable text do not force a prefix.
            listOf(textItem("m1", "alice", "hello", "hello"), textItem("m2", "bob")) to "hello",
            // Sender ids match case-insensitively, and copy trims while forward stays verbatim.
            listOf(textItem("m1", "alice", " first ", "first"), textItem("m2", "ALICE", "second", "second")) to
                "first\nsecond",
        ).forEach { (selected, expected) -> assertEquals(expected, batchCopyText(selected)) }
    }

    /** Any unsupported selected row disables forward; otherwise bodies stay verbatim, ordered and duplicated. */
    @Test
    fun forwardBodiesAreAllOrNothingAndPreserveVerbatimTextTimelineOrderAndDuplicates() {
        val unsupported =
            listOf(
                textItem("m1", "alice", "one", " one "),
                textItem("m2", "alice", "caption"),
                textItem("m3", "alice", "one", "one"),
            )
        assertEquals(emptyList<String>(), batchForwardBodies(unsupported))
        val supported = listOf(textItem("m1", "alice", "one", " one "), textItem("m2", "alice", "one", "one"))
        assertEquals(listOf(" one ", "one"), batchForwardBodies(supported))
    }

    @Test
    fun forwardPayloadsAcceptAttachmentOnlyAndPreserveMixedTimelineOrder() {
        val text = ForwardMessagePayload.Text("source", "text", "before")
        val media =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = "source",
                sourceMessageIdHex = "media",
                caption = "caption",
                attachments = listOf(ForwardAttachmentSource(0, mediaReference("photo.jpg"))),
            )
        val captionless =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = "source",
                sourceMessageIdHex = "file",
                caption = null,
                attachments = listOf(ForwardAttachmentSource(0, mediaReference("notes.pdf"))),
            )
        val selected =
            listOf(
                actionItem("text", forwardPayload = text),
                actionItem("media", forwardPayload = media),
                actionItem("file", forwardPayload = captionless),
            )
        assertEquals(listOf(text, media, captionless), batchForwardPayloads(selected))
        assertTrue(batchSelectionActionAvailability(selected, ComposerGate.COMPOSER).canForward)
    }

    @Test
    fun oneBlockedAttachmentDisablesTheWholeForwardBatch() {
        val media =
            ForwardMessagePayload.Media(
                sourceGroupIdHex = "source",
                sourceMessageIdHex = "media",
                caption = null,
                attachments = listOf(ForwardAttachmentSource(0, mediaReference("photo.jpg"))),
            )
        val selected =
            listOf(
                actionItem("media", forwardPayload = media),
                actionItem("pending", blockedReason = ForwardBlockedReason.PendingAttachment),
            )
        assertTrue(batchForwardPayloads(selected).isEmpty())
        assertFalse(batchSelectionActionAvailability(selected, ComposerGate.COMPOSER).canForward)
    }

    @Test
    fun explicitBlockedStateCannotFallBackToLegacyTextBody() {
        val blocked =
            BatchMessageActionItem(
                messageId = "failed",
                senderId = "alice",
                senderDisplayName = "Alice",
                copyableText = null,
                forwardableText = "must not escape",
                canDeleteForEveryone = false,
                forwardBlockedReason = ForwardBlockedReason.Unsupported,
            )
        assertTrue(batchForwardPayloads(listOf(blocked)).isEmpty())
    }

    @Test
    fun reconciliationRetainsSelectionsOutsideTheVisiblePaginationWindow() {
        val recent = selection("recent", recordedAt = 200uL, timelineOrder = 2uL)
        val older = selection("older", recordedAt = 100uL, timelineOrder = 1uL)
        val retained =
            reconcileBatchSelections(
                selected = mapOf(recent.action.messageId to recent),
                selectableVisible = mapOf(older.action.messageId to older),
                deletedMessageIds = emptySet(),
                invalidVisibleMessageIds = emptySet(),
            )
        assertEquals(setOf("recent"), retained.keys)
        assertEquals(
            listOf("older", "recent"),
            orderedBatchSelections(retained.values + older).map { it.action.messageId },
        )
    }

    @Test
    fun reconciliationKeepsAnOffscreenPlaceholderAfterItsOverlayIdIsPruned() {
        val invalidVisible = selection("invalid-visible", recordedAt = 100uL, timelineOrder = 1uL)
        val deletedOffscreen = selection("deleted-offscreen", recordedAt = 200uL, timelineOrder = 2uL)
        val retained =
            reconcileBatchSelections(
                selected =
                    mapOf(
                        invalidVisible.action.messageId to invalidVisible,
                        deletedOffscreen.action.messageId to deletedOffscreen,
                    ),
                selectableVisible = emptyMap(),
                deletedMessageIds = setOf(deletedOffscreen.action.messageId),
                invalidVisibleMessageIds = setOf(invalidVisible.action.messageId),
            )
        val placeholder = retained.getValue(deletedOffscreen.action.messageId)
        assertEquals(1, retained.size)
        assertTrue(placeholder.action.deleted)
        assertFalse(placeholder.action.canDeleteForEveryone)
        assertEquals(null, placeholder.action.copyableText)
        assertEquals(
            placeholder,
            reconcileBatchSelections(mapOf("c" to placeholder), emptyMap(), emptySet(), emptySet())["c"],
        )
    }

    @Test
    fun reconciliationRetainsOffscreenSelectionsWithoutCapEvictionBookkeeping() {
        val offscreen = selection("offscreen", recordedAt = 100uL, timelineOrder = 1uL)
        val retained =
            reconcileBatchSelections(
                selected = mapOf(offscreen.action.messageId to offscreen),
                selectableVisible = emptyMap(),
                deletedMessageIds = emptySet(),
                invalidVisibleMessageIds = emptySet(),
            )
        assertEquals(mapOf(offscreen.action.messageId to offscreen), retained)
    }

    @Test
    fun deleteBreakdownCountsForEveryoneCapableAgainstLocalOnly() {
        val selected =
            listOf(
                // Own message and an admin-moderatable other both count as
                // for-everyone; a non-moderatable other is local-only.
                BatchMessageActionItem("m1", "me", "Me", "one", "one", canDeleteForEveryone = true),
                BatchMessageActionItem("m2", "alice", "Alice", "two", "two", canDeleteForEveryone = false),
                BatchMessageActionItem("m3", "carol", "Carol", null, null, canDeleteForEveryone = true),
            )
        val breakdown = batchDeleteBreakdown(selected)
        assertEquals(BatchDeleteBreakdown(deleteForEveryone = 2, hideLocally = 1), breakdown)
        assertTrue(breakdown.canOfferDeleteForEveryone)
    }

    @Test
    fun deleteBreakdownWithNoForEveryoneCapableOffersLocalOnly() {
        val selected =
            listOf(
                BatchMessageActionItem("m1", "alice", "Alice", "one", "one", canDeleteForEveryone = false),
                BatchMessageActionItem("m2", "bob", "Bob", "two", "two", canDeleteForEveryone = false),
            )
        val breakdown = batchDeleteBreakdown(selected)
        assertEquals(BatchDeleteBreakdown(deleteForEveryone = 0, hideLocally = 2), breakdown)
        assertFalse(breakdown.canOfferDeleteForEveryone)
    }

    @Test
    fun mixedDeleteOnlySendsLiveRecordsToTheProtocolCallback() =
        runTest {
            val live = selection("live", recordedAt = 100uL, timelineOrder = 1uL, canDeleteForEveryone = true)
            val placeholder =
                selection(
                    "deleted",
                    recordedAt = 200uL,
                    timelineOrder = 2uL,
                    canDeleteForEveryone = true,
                ).asPlaceholder()
            val selections = listOf(live, placeholder)
            for (scope in BatchDeleteScope.entries) {
                val protocolDeletes = mutableListOf<String>()
                val localHides = mutableListOf<String>()
                val result =
                    executeBatchDelete(
                        batchDeleteAttempts(selections, scope),
                        deleteForEveryone = { record ->
                            protocolDeletes += record.messageIdHex
                            Result.success(Unit)
                        },
                        hideLocally = { id ->
                            localHides += id
                            Result.success(Unit)
                        },
                    )
                assertEquals(2, result.succeeded)
                if (scope == BatchDeleteScope.EVERYONE) {
                    assertEquals(listOf("live"), protocolDeletes)
                    assertEquals(listOf("deleted"), localHides)
                } else {
                    assertTrue(protocolDeletes.isEmpty())
                    assertEquals(listOf("live", "deleted"), localHides)
                }
            }
        }

    @Test
    fun executeBatchDeleteEveryoneScopeRoutesByCapabilityAndAggregatesFailures() =
        runTest {
            val selections =
                listOf(
                    selection("everyone-ok", recordedAt = 100uL, timelineOrder = 1uL, canDeleteForEveryone = true),
                    selection("other", recordedAt = 200uL, timelineOrder = 2uL),
                    selection("everyone-fail", recordedAt = 300uL, timelineOrder = 3uL, canDeleteForEveryone = true),
                )
            val protocolDeletes = mutableListOf<String>()
            val localHides = mutableListOf<String>()
            val result =
                executeBatchDelete(
                    attempts = batchDeleteAttempts(selections, BatchDeleteScope.EVERYONE),
                    deleteForEveryone = { record ->
                        protocolDeletes += record.messageIdHex
                        if (record.messageIdHex == "everyone-fail") {
                            Result.failure(SecurityException("stale capability"))
                        } else {
                            Result.success(Unit)
                        }
                    },
                    hideLocally = { messageId ->
                        localHides += messageId
                        Result.success(Unit)
                    },
                )
            assertEquals(3, result.attempted)
            assertEquals(2, result.succeeded)
            assertEquals(listOf("everyone-fail"), result.failedAttempts.map { it.selection.action.messageId })
            assertEquals(
                BatchDeleteOperationKind.DeleteForEveryone,
                result.failures
                    .single()
                    .attempt.operation,
            )
            assertEquals(BatchDeleteFailureCategory.PermissionDenied, result.failures.single().failure)
            assertEquals(listOf("everyone-ok", "everyone-fail"), protocolDeletes)
            assertEquals(listOf("other"), localHides)
        }

    @Test
    fun executeBatchDeleteLocalOnlyScopeHidesEveryMessageAndPublishesNothing() =
        runTest {
            val selections =
                listOf(
                    selection("mine", recordedAt = 100uL, timelineOrder = 1uL, canDeleteForEveryone = true),
                    selection("other", recordedAt = 200uL, timelineOrder = 2uL),
                )
            val protocolDeletes = mutableListOf<String>()
            val localHides = mutableListOf<String>()
            val result =
                executeBatchDelete(
                    attempts = batchDeleteAttempts(selections, BatchDeleteScope.LOCAL_ONLY),
                    deleteForEveryone = { record ->
                        protocolDeletes += record.messageIdHex
                        Result.success(Unit)
                    },
                    hideLocally = { messageId ->
                        localHides += messageId
                        Result.success(Unit)
                    },
                )
            assertEquals(2, result.attempted)
            assertEquals(2, result.succeeded)
            assertTrue(result.failures.isEmpty())
            assertEquals(emptyList<String>(), protocolDeletes)
            assertEquals(listOf("mine", "other"), localHides)
        }

    @Test
    fun retryStateRetainsOnlyFailuresAndRetryDoesNotRepeatSuccesses() =
        runTest {
            val selections =
                listOf(
                    selection("group-ok", 100uL, 1uL, canDeleteForEveryone = true),
                    selection("local-fail", 200uL, 2uL),
                    selection("group-fail", 300uL, 3uL, canDeleteForEveryone = true),
                )
            val first =
                executeBatchDelete(
                    attempts = batchDeleteAttempts(selections, BatchDeleteScope.EVERYONE),
                    deleteForEveryone = { record ->
                        if (record.messageIdHex == "group-ok") Result.success(Unit) else Result.failure(IOException())
                    },
                    hideLocally = { Result.failure(IllegalStateException()) },
                )
            val initialState = BatchDeleteRetryState.from(first)
            val retriedGroup = mutableListOf<String>()
            val retriedLocal = mutableListOf<String>()
            val retry =
                executeBatchDelete(
                    attempts = initialState.failedAttempts,
                    deleteForEveryone = { record ->
                        retriedGroup += record.messageIdHex
                        Result.success(Unit)
                    },
                    hideLocally = { messageId ->
                        retriedLocal += messageId
                        Result.success(Unit)
                    },
                )
            val finalState = initialState.afterRetry(retry)
            assertEquals(listOf("group-fail"), retriedGroup)
            assertEquals(listOf("local-fail"), retriedLocal)
            assertEquals(3, finalState.succeeded)
            assertTrue(finalState.failures.isEmpty())
        }

    @Test
    fun totalFailureRetainsEveryAttemptAndReportsKinds() =
        runTest {
            val selections =
                listOf(
                    selection("group", 100uL, 1uL, canDeleteForEveryone = true),
                    selection("local", 200uL, 2uL),
                )
            val result =
                executeBatchDelete(
                    attempts = batchDeleteAttempts(selections, BatchDeleteScope.EVERYONE),
                    deleteForEveryone = { Result.failure(SecurityException()) },
                    hideLocally = { Result.failure(IOException()) },
                )
            val state = BatchDeleteRetryState.from(result)
            assertEquals(0, state.succeeded)
            assertEquals(2, state.failedAttempts.size)
            assertEquals(1, state.failedGroupDeletes)
            assertEquals(1, state.failedLocalHides)
        }

    /** A delete that fails after the chat becomes restricted must not reopen selection. */
    @Test
    fun failedBatchDeleteRestoresSelectionOnlyWhileLocalActionsAreAllowed() =
        runTest {
            val failed = selection("local", 100uL, 1uL)
            val result =
                executeBatchDelete(
                    attempts = batchDeleteAttempts(listOf(failed), BatchDeleteScope.LOCAL_ONLY),
                    deleteForEveryone = { error("Only local deletion is expected") },
                    hideLocally = { Result.failure(IOException()) },
                )
            val retryState = BatchDeleteRetryState.from(result)
            val selected = mutableMapOf("previous" to selection("previous", 200uL, 2uL))

            restoreBatchDeleteSelection(selected, retryState, restrictLocalActions = true)
            assertTrue(selected.isEmpty())

            restoreBatchDeleteSelection(selected, retryState, restrictLocalActions = false)
            assertEquals(mapOf("local" to failed), selected)
        }

    /** A cancelled batch reconciles completed deletes and retains only actual failures for retry. */
    @Test
    fun cancellationEscapesWithoutBecomingAFailureOutcome() =
        runTest {
            val completed = mutableListOf<BatchDeleteOperationOutcome>()
            val selections =
                listOf(
                    selection("committed", 100uL, 1uL),
                    selection("failed", 200uL, 2uL),
                    selection("cancel", 300uL, 3uL),
                )
            val cancellation = CancellationException("screen left")
            try {
                executeBatchDelete(
                    attempts = batchDeleteAttempts(selections, BatchDeleteScope.LOCAL_ONLY),
                    deleteForEveryone = { Result.success(Unit) },
                    hideLocally = { messageId ->
                        when (messageId) {
                            "committed" -> Result.success(Unit)
                            "failed" -> Result.failure(IOException())
                            else -> Result.failure(cancellation)
                        }
                    },
                    onOutcome = completed::add,
                )
                fail("Expected cancellation")
            } catch (failure: CancellationException) {
                assertSame(cancellation, failure)
                assertEquals(listOf("committed", "failed"), completed.map { it.attempt.selection.action.messageId })
                val selected = selections.associateByTo(mutableMapOf()) { it.action.messageId }
                val retry =
                    reconcileCancelledBatchDelete(selected, completed, null, restrictLocalActions = false)
                assertEquals(setOf("failed", "cancel"), selected.keys)
                assertEquals(listOf("failed"), retry?.failedAttempts?.map { it.selection.action.messageId })
                assertNull(reconcileCancelledBatchDelete(selected, completed, retry, restrictLocalActions = true))
            }
        }

    @Test
    fun diagnosticReportIsBoundedAndContainsNoMessageDataOrRawFailure() =
        runTest {
            val fullId = "ab".repeat(32)
            val selection = selection(fullId, 100uL, 1uL, canDeleteForEveryone = true)
            val result =
                executeBatchDelete(
                    attempts = batchDeleteAttempts(listOf(selection), BatchDeleteScope.EVERYONE),
                    deleteForEveryone = { Result.failure(IOException("secret body https://user:pass@example.com")) },
                    hideLocally = { Result.success(Unit) },
                )
            val report = batchDeleteDiagnosticReport(BatchDeleteRetryState.from(result))
            assertTrue(report.length <= 600)
            assertTrue("operation=MESSAGE_BATCH_DELETE" in report)
            assertTrue("DELETE_FOR_EVERYONE.CONNECTIVITY=1" in report)
            assertFalse(fullId in report)
            assertFalse("secret body" in report)
            assertFalse("user:pass" in report)
            assertFalse("IOException" in report)
        }

    private fun textItem(
        id: String,
        senderId: String,
        copy: String? = null,
        forward: String? = null,
    ) = BatchMessageActionItem(
        id,
        senderId,
        senderId.lowercase().replaceFirstChar(Char::uppercase),
        copy,
        forward,
        canDeleteForEveryone = false,
    )

    private fun actionItem(
        id: String,
        forwardPayload: ForwardMessagePayload? = null,
        blockedReason: ForwardBlockedReason? = null,
    ) = BatchMessageActionItem(
        messageId = id,
        senderId = "alice",
        senderDisplayName = "Alice",
        copyableText = null,
        forwardableText = null,
        canDeleteForEveryone = false,
        forwardPayload = forwardPayload,
        forwardBlockedReason = blockedReason,
    )

    private fun mediaReference(fileName: String) =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$fileName")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = fileName,
            mediaType = "application/octet-stream",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 7uL,
            dim = null,
            thumbhash = null,
        )

    private fun selection(
        id: String,
        recordedAt: ULong,
        timelineOrder: ULong,
        canDeleteForEveryone: Boolean = false,
    ): BatchMessageSelection = testBatchSelection(id, recordedAt, timelineOrder, canDeleteForEveryone)
}
