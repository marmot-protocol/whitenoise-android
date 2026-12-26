package dev.ipf.whitenoise.android.media.editor

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftAttachmentInputFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // One fixture exercises the repository's serialized mutation and generation race matrix.
class MessageDraftRepositoryTest {
    /** A real restore needs inline bytes. Subsequent text edits need only the current descriptors. */
    @Test
    fun separateTextSavesKeepInlineAttachmentsWithoutReadingTheirBodies() =
        runTest {
            val native = FileBackedDraftNative("before")
            native.holdInline("second", byteArrayOf(2))
            native.holdInline("first", byteArrayOf(1))
            val gateway = MarmotMessageDraftGateway { native.marmot }
            val drafts = repository(gateway)
            assertEquals(
                2,
                drafts
                    .draft(ACCOUNT, GROUP)
                    .getOrThrow()!!
                    .mediaAttachments.size,
            )
            native.calls.clear()
            val writer = writer(drafts)
            for (text in listOf("editing", "edited")) {
                writer.submit(ACCOUNT, GROUP, text)
                runCurrent()
                assertEquals(text, native.content)
            }
            assertEquals(0, native.calls.count { it == "messageDraftAttachmentIfRevision" })
            val retained = listOf("second", "first").map { MessageDraftAttachmentInputFfi.Retained(it) }
            assertEquals(listOf(retained, retained), native.savedInputs)
            val reopened = repository(gateway).draft(ACCOUNT, GROUP).getOrThrow()!!
            assertEquals("edited", reopened.content)
            assertEquals(listOf("second", "first"), reopened.mediaAttachments.map { it.id })
            assertEquals(listOf(2, 1), reopened.mediaAttachments.map { it.plaintext.single().toInt() })
        }

    /** A conflicting save must reselect the newer attachments before trying the text again. */
    @Test
    fun textSaveRetriesWithNewAttachmentOrderAndRevision() =
        runTest {
            val native = FileBackedDraftNative("before")
            native.holdInline("first", byteArrayOf(1))
            native.holdFile("removed", 5uL)
            native.beforeInputSave = {
                native.dropFile("removed")
                native.holdInline("new", byteArrayOf(3))
            }
            val drafts = repository(MarmotMessageDraftGateway { native.marmot })
            assertTrue(drafts.saveText(ACCOUNT, GROUP, "edited") is MessageDraftMutationResult.Success)
            assertEquals(0, native.calls.count { it == "messageDraftAttachmentIfRevision" })
            assertEquals(2, native.calls.count { it == "saveMessageDraftInputsIfRevision" })
            assertEquals(listOf("first", "new"), native.attachmentIds)
            val retained = listOf("first", "new").map { MessageDraftAttachmentInputFfi.Retained(it) }
            assertEquals(retained, native.savedInputs.single())
            assertEquals("edited", native.content)
        }

    /** A text save losing a revision race to send cleanup recovers with descriptor-only reads and zero body reads. */
    @Test
    fun textSaveLosingRevisionRaceToSendCleanupDoesNotReadInlineAttachmentBodies() =
        runTest {
            val native = FileBackedDraftNative("before")
            native.holdInline("first", byteArrayOf(1))
            native.holdInline("second", byteArrayOf(2))
            val drafts = repository(MarmotMessageDraftGateway { native.marmot })
            val textGeneration = drafts.coordinated.acceptMutation(ACCOUNT, GROUP)
            native.beforeInputSave = {
                drafts.coordinated.acceptMutation(ACCOUNT, GROUP)
                native.moveRevision()
            }
            val outcome = drafts.coordinated.saveAcceptedTextIfCurrent(ACCOUNT, GROUP, "edited", textGeneration)
            assertTrue(outcome is MessageDraftConditionalSaveResult.Applied)
            val result = (outcome as MessageDraftConditionalSaveResult.Applied).result
            assertTrue(result is MessageDraftMutationResult.Failure)
            assertTrue(
                (result as MessageDraftMutationResult.Failure).cause is MarmotKitException.MessageDraftRevisionConflict,
            )
            assertEquals(0, native.calls.count { it == "messageDraftAttachmentIfRevision" })
            assertEquals(1, native.calls.count { it == "saveMessageDraftInputsIfRevision" })
            assertEquals(2, native.calls.count { it == "selectedMessageDraft" })
        }

    /** Retrying a text merge after a revision conflict keeps attachment order and reads zero inline bodies. */
    @Test
    fun mergeTextConflictRetriesWithoutReadingInlineAttachmentBodies() =
        runTest {
            val native = FileBackedDraftNative("before")
            native.holdInline("second", byteArrayOf(2))
            native.holdInline("first", byteArrayOf(1))
            native.beforeInputSave = { native.moveRevision() }
            val drafts = repository(MarmotMessageDraftGateway { native.marmot })
            assertTrue(drafts.mergeText(ACCOUNT, GROUP, "appended") is MessageDraftMutationResult.Success)
            assertEquals(0, native.calls.count { it == "messageDraftAttachmentIfRevision" })
            assertEquals(2, native.calls.count { it == "saveMessageDraftInputsIfRevision" })
            assertEquals(listOf("second", "first"), native.attachmentIds)
            assertEquals("before\nappended", native.content)

            native.calls.clear()
            native.beforeInputSave = { native.moveRevision() }
            val receipt = MessageDraftMergeReceipt()
            val firstAttempt = drafts.coordinated.mergeAcceptedText(ACCOUNT, GROUP, "again", receipt)
            assertTrue(firstAttempt is MessageDraftMutationResult.Failure)
            val secondAttempt = drafts.coordinated.mergeAcceptedText(ACCOUNT, GROUP, "again", receipt)
            assertTrue(secondAttempt is MessageDraftMutationResult.Success)
            assertEquals(0, native.calls.count { it == "messageDraftAttachmentIfRevision" })
            assertEquals(2, native.calls.count { it == "saveMessageDraftInputsIfRevision" })
            assertEquals(listOf("second", "first"), native.attachmentIds)
            assertEquals("before\nappended\nagain", native.content)
        }

    /** A conditional delete that loses a revision race recovers with descriptor-only reads and zero body reads. */
    @Test
    fun conditionalDeleteConflictRecoveryDoesNotReadInlineAttachmentBodies() =
        runTest {
            val native = FileBackedDraftNative("before")
            native.holdInline("first", byteArrayOf(1))
            native.holdInline("second", byteArrayOf(2))
            val drafts = repository(MarmotMessageDraftGateway { native.marmot })
            val generation = drafts.coordinated.acceptMutation(ACCOUNT, GROUP)
            native.beforeClear = { native.moveRevision() }
            val outcome = drafts.coordinated.deleteIf(ACCOUNT, GROUP, generation)
            assertTrue(outcome is MessageDraftConditionalDeleteResult.Applied)
            val result = (outcome as MessageDraftConditionalDeleteResult.Applied).result
            assertTrue(result is MessageDraftMutationResult.Failure)
            assertTrue(
                (result as MessageDraftMutationResult.Failure).cause is MarmotKitException.MessageDraftRevisionConflict,
            )
            assertEquals(0, native.calls.count { it == "messageDraftAttachmentIfRevision" })
            assertEquals(1, native.calls.count { it == "clearMessageDraftIfRevision" })
            assertEquals(2, native.calls.count { it == "selectedMessageDraft" })
        }

    @Test
    fun coalescedWriterPersistsOnlyLatestTextFromKeystrokeBurst() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val writer =
                CoalescingMessageDraftWriter(
                    scope = this,
                    drafts =
                        MessageDraftRepository(
                            gateway = gateway,
                            editorSessions = EditorSessionStore(InMemoryEditorStrings()),
                            ioDispatcher = StandardTestDispatcher(testScheduler),
                        ),
                    debounceMillis = 250,
                )

            writer.submit(ACCOUNT, GROUP, "h")
            writer.submit(ACCOUNT, GROUP, "he")
            writer.submit(ACCOUNT, GROUP, "hello")
            runCurrent()
            advanceTimeBy(249)
            runCurrent()
            assertEquals(0, gateway.saveCalls)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, gateway.saveCalls)
            assertEquals("hello", gateway.current?.content)
        }

    /** Verifies a superseded save cannot publish either stale content or its stale update time. */
    @Test
    fun coalescedWriterDoesNotPublishStaleCompletionAfterNewerEditIsAccepted() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val published = mutableListOf<Pair<String, Long?>>()
            lateinit var writer: CoalescingMessageDraftWriter
            gateway.onSave = { content ->
                if (content == "first") writer.submit(ACCOUNT, GROUP, "second")
            }
            writer =
                CoalescingMessageDraftWriter(
                    scope = this,
                    drafts = repository(gateway),
                    debounceMillis = 0,
                    onResult = { _, _, content, result ->
                        val updatedAt = (result as? MessageDraftMutationResult.Success)?.draft?.updatedAtMs
                        published += content to updatedAt
                    },
                )

            writer.submit(ACCOUNT, GROUP, "first")
            runCurrent()
            writer.flush()

            assertEquals(listOf("second" to 2L), published)
            assertEquals("second", gateway.current?.content)
        }

    @Test
    fun successfulSendCleanupDoesNotDeleteTextAcceptedBeforeCleanupRuns() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val writer = writer(gateway)
            writer.submit(ACCOUNT, GROUP, "sent")
            writer.flush()
            val sentGeneration = writer.generation(ACCOUNT, GROUP)

            writer.submit(ACCOUNT, GROUP, "next draft")
            val result = writer.deleteIfCurrent(ACCOUNT, GROUP, sentGeneration)
            writer.flush()

            assertEquals(MessageDraftConditionalDeleteResult.Superseded, result)
            assertEquals("next draft", gateway.current?.content)
        }

    /**
     * A keystroke save still queued when its send completes must not write.
     *
     * The writer debounces, so the save wakes after successful-send cleanup has advanced the
     * generation and deleted the draft. Writing anyway re-created that row, and because the
     * hydration block guarding it lives only in memory, a later process restart read the sent
     * text straight back into the composer.
     */
    @Test
    fun debouncedWriteDoesNotResurrectTheDraftAfterSuccessfulSendCleanup() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val writer = debouncingWriter(gateway)

            writer.submit(ACCOUNT, GROUP, "hello")
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            runCurrent()
            assertEquals("the save must still be queued behind the debounce", 0, gateway.saveCalls)

            val cleanupGeneration =
                writer.beginSuccessfulSendCleanup(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    sentGeneration = sentGeneration,
                )
            assertNotNull("cleanup must claim the send's generation", cleanupGeneration)
            writer.deleteIfCurrent(ACCOUNT, GROUP, requireNotNull(cleanupGeneration))

            advanceTimeBy(DEBOUNCE_MILLIS + 1)
            runCurrent()
            writer.flush()

            assertEquals("the superseded save must not reach storage", 0, gateway.saveCalls)
            assertNull("the debounced save must not re-create the sent draft", gateway.current)
        }

    /** A queued save whose generation is still authoritative still writes once the debounce elapses. */
    @Test
    fun debouncedWriteStillPersistsWhenItsGenerationIsCurrent() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val writer = debouncingWriter(gateway)

            writer.submit(ACCOUNT, GROUP, "hello")
            runCurrent()
            assertEquals(0, gateway.saveCalls)

            advanceTimeBy(DEBOUNCE_MILLIS + 1)
            runCurrent()
            writer.flush()

            assertEquals(1, gateway.saveCalls)
            assertEquals("hello", gateway.current?.content)
        }

    @Test
    fun successfulSendCleanupInvalidatesAuthoritativeHydrationAlreadyInFlight() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "sent"))
            val writer = writer(gateway)
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            var cleanupGeneration: MessageDraftGeneration? = null
            gateway.onRead = {
                cleanupGeneration =
                    writer.beginSuccessfulSendCleanup(
                        accountRef = ACCOUNT,
                        groupIdHex = GROUP,
                        sentGeneration = sentGeneration,
                    )
            }

            val staleHydration = writer.loadIfCurrent(ACCOUNT, GROUP, sentGeneration)
            val deletion =
                writer.deleteIfCurrent(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    generation = requireNotNull(cleanupGeneration),
                )
            val clearedHydration =
                writer.loadIfCurrent(ACCOUNT, GROUP, requireNotNull(cleanupGeneration))

            assertNull("a read captured before acceptance must not resurrect sent text", staleHydration)
            assertTrue(deletion is MessageDraftConditionalDeleteResult.Applied)
            assertNull(gateway.current)
            assertNotNull(clearedHydration)
            assertNull(clearedHydration?.getOrThrow())
        }

    @Test
    fun optimisticSendBlocksAuthoritativeHydrationWithoutDeletingRecoveryDraft() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "sending"))
            val writer = writer(gateway)
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            var lifecycleProjectionHidden = false

            val claimed =
                writer.beginPendingSendPresentation(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    sentGeneration = sentGeneration,
                    onClaimed = { lifecycleProjectionHidden = true },
                )
            val reentryHydration = writer.loadIfCurrent(ACCOUNT, GROUP, sentGeneration)

            assertTrue(claimed)
            assertTrue(lifecycleProjectionHidden)
            assertNull("pending text must not rehydrate on conversation re-entry", reentryHydration)
            assertEquals("sending", gateway.current?.content)
            assertEquals("blocked re-entry must not cross the MDK boundary", 0, gateway.readCalls)
        }

    @Test
    fun optimisticSendPreventsInFlightHydrationFromCommittingLifecycleProjection() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "sending"))
            val writer = writer(gateway)
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            var pendingPresentationClaimed = false
            gateway.onRead = {
                pendingPresentationClaimed =
                    writer.beginPendingSendPresentation(ACCOUNT, GROUP, sentGeneration)
            }

            val inFlightHydration = writer.loadIfCurrent(ACCOUNT, GROUP, sentGeneration)
            var lifecycleProjectionCommitted = false
            inFlightHydration?.onSuccess {
                writer.runHydrationIfCurrent(ACCOUNT, GROUP, sentGeneration) {
                    lifecycleProjectionCommitted = true
                }
            }

            assertTrue(pendingPresentationClaimed)
            assertFalse(lifecycleProjectionCommitted)
            assertEquals("sending", gateway.current?.content)
            assertEquals(1, gateway.readCalls)
        }

    @Test
    fun successfulSendCleanupPreventsTheSentGenerationFromCommittingAProjection() =
        runTest {
            val writer = writer(FakeDraftGateway(draft(content = "sent")))
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            val cleanupGeneration =
                requireNotNull(writer.beginSuccessfulSendCleanup(ACCOUNT, GROUP, sentGeneration))
            var staleProjectionCommitted = false
            var cleanupProjectionCommitted = false

            val staleWasCurrent =
                writer.runIfCurrent(ACCOUNT, GROUP, sentGeneration) {
                    staleProjectionCommitted = true
                }
            val cleanupWasCurrent =
                writer.runIfCurrent(ACCOUNT, GROUP, cleanupGeneration) {
                    cleanupProjectionCommitted = true
                }

            assertFalse(staleWasCurrent)
            assertFalse(staleProjectionCommitted)
            assertTrue(cleanupWasCurrent)
            assertTrue(cleanupProjectionCommitted)
        }

    @Test
    fun newerDraftSupersedesClaimedSuccessfulSendCleanup() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "sent"))
            val writer = writer(gateway)
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            val cleanupGeneration =
                requireNotNull(writer.beginSuccessfulSendCleanup(ACCOUNT, GROUP, sentGeneration))

            writer.submit(ACCOUNT, GROUP, "next draft")
            val deletion = writer.deleteIfCurrent(ACCOUNT, GROUP, cleanupGeneration)
            writer.flush()

            assertEquals(MessageDraftConditionalDeleteResult.Superseded, deletion)
            assertEquals("next draft", gateway.current?.content)
        }

    @Test
    fun failedSuccessfulSendDeletionBlocksHydrationUntilNewTextIsAccepted() =
        runTest {
            val gateway =
                FakeDraftGateway(draft(content = "sent")).apply {
                    throwBeforeNextDelete = true
                }
            val writer = writer(gateway)
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            val cleanupGeneration =
                requireNotNull(writer.beginSuccessfulSendCleanup(ACCOUNT, GROUP, sentGeneration))

            val deletion = writer.deleteIfCurrent(ACCOUNT, GROUP, cleanupGeneration)
            val blockedHydration = writer.loadIfCurrent(ACCOUNT, GROUP, writer.generation(ACCOUNT, GROUP))

            assertTrue(deletion is MessageDraftConditionalDeleteResult.Applied)
            val deletionResult = (deletion as MessageDraftConditionalDeleteResult.Applied).result
            assertTrue(deletionResult is MessageDraftMutationResult.Failure)
            assertNull("failed cleanup must not restore accepted text", blockedHydration)
            assertEquals("sent", gateway.current?.content)

            writer.submit(ACCOUNT, GROUP, "next draft")
            writer.flush()
            val nextHydration = writer.loadIfCurrent(ACCOUNT, GROUP, writer.generation(ACCOUNT, GROUP))

            assertEquals("next draft", nextHydration?.getOrThrow()?.content)
        }

    @Test
    fun successfulSendCleanupSerializesNewTextAcceptedDuringDeleteAfterDeletion() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val writer = writer(gateway)
            writer.submit(ACCOUNT, GROUP, "sent")
            writer.flush()
            val sentGeneration = writer.generation(ACCOUNT, GROUP)
            gateway.onDelete = { writer.submit(ACCOUNT, GROUP, "next draft") }

            val result = writer.deleteIfCurrent(ACCOUNT, GROUP, sentGeneration)
            writer.flush()

            assertTrue(result is MessageDraftConditionalDeleteResult.Applied)
            assertTrue(
                (result as MessageDraftConditionalDeleteResult.Applied).result is MessageDraftMutationResult.Success,
            )
            assertEquals("next draft", gateway.current?.content)
        }

    @Test
    fun successfulSendCleanupDoesNotDeleteInboundShareAcceptedAfterSend() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val drafts = repository(gateway)
            val writer = writer(drafts)
            writer.submit(ACCOUNT, GROUP, "sent")
            writer.flush()
            val sentGeneration = writer.generation(ACCOUNT, GROUP)

            writer.mergeText(ACCOUNT, GROUP, "shared next")
            val result = writer.deleteIfCurrent(ACCOUNT, GROUP, sentGeneration)

            assertEquals(MessageDraftConditionalDeleteResult.Superseded, result)
            assertEquals("sent\nshared next", gateway.current?.content)
        }

    @Test
    fun successfulSendCleanupDoesNotDeleteAttachmentAcceptedAfterSend() =
        runTest {
            val gateway = FakeDraftGateway(null)
            val drafts = repository(gateway)
            val writer = writer(drafts)
            writer.submit(ACCOUNT, GROUP, "sent")
            writer.flush()
            val sentGeneration = writer.generation(ACCOUNT, GROUP)

            drafts.addAttachment(ACCOUNT, GROUP, attachment("next", byteArrayOf(1)))
            val result = writer.deleteIfCurrent(ACCOUNT, GROUP, sentGeneration)

            assertEquals(MessageDraftConditionalDeleteResult.Superseded, result)
            assertEquals(
                "next",
                gateway.current
                    ?.mediaAttachments
                    ?.single()
                    ?.id,
            )
        }

    @Test
    fun asynchronousHydrationIsDiscardedWhenTextIsAcceptedDuringRead() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "authoritative"))
            val writer = writer(gateway)
            val generation = writer.generation(ACCOUNT, GROUP)
            gateway.onRead = { writer.submit(ACCOUNT, GROUP, "typed while loading") }

            val result = writer.loadIfCurrent(ACCOUNT, GROUP, generation)
            writer.flush()

            assertNull(result)
            assertEquals("typed while loading", gateway.current?.content)
        }

    @Test
    fun inboundMergePreservesTextAcceptedWhileAuthoritativeMergeIsRunning() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "existing"))
            val writer = writer(gateway)
            gateway.onRead = { writer.submit(ACCOUNT, GROUP, "typed while sharing") }

            val result = writer.mergeText(ACCOUNT, GROUP, "shared")

            assertTrue(result.result is MessageDraftMutationResult.Success)
            assertEquals("typed while sharing\nshared", gateway.current?.content)
            assertEquals("typed while sharing\nshared", result.contentForHydration)
        }

    /** Verifies merge completion exposes the timestamp of the persisted update rather than creation. */
    @Test
    fun inboundMergeCompletionReportsThePersistedUpdateTime() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "existing"))
            val writer = writer(gateway)

            val completion = writer.mergeText(ACCOUNT, GROUP, "shared")

            assertEquals(gateway.current?.updatedAtMs, completion.draftedAtMs)
            assertTrue(completion.draftedAtMs != gateway.current?.createdAtMs)
        }

    @Test
    fun failedCatchUpSaveReturnsComposedTextForHydration() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "existing"))
            val writer = writer(gateway)
            gateway.onSave = { content ->
                if (content == "existing\nshared") {
                    gateway.onSave = {}
                    gateway.throwBeforeNextSave = true
                    writer.submit(ACCOUNT, GROUP, "typed while sharing")
                }
            }

            val result = writer.mergeText(ACCOUNT, GROUP, "shared")

            assertTrue(result.result is MessageDraftMutationResult.Failure)
            assertEquals("existing\nshared", gateway.current?.content)
            assertEquals("typed while sharing\nshared", result.contentForHydration)
        }

    @Test
    fun inboundShareReadFailureIsReturned() =
        runTest {
            val gateway = FakeDraftGateway(null).apply { readFailure = IllegalStateException("read failed") }
            val writer = writer(gateway)

            val result = writer.mergeText(ACCOUNT, GROUP, "shared")

            assertTrue(result.result is MessageDraftMutationResult.Failure)
            assertNull(result.contentForHydration)
        }

    @Test
    fun ambiguousDeleteFailureReturnsConfirmedAuthoritativeDeletion() =
        runTest {
            val gateway = FakeDraftGateway(draft(content = "sent")).apply { throwAfterNextDelete = true }

            val result = repository(gateway).delete(ACCOUNT, GROUP)

            assertTrue(result is MessageDraftMutationResult.Success)
            assertNull(gateway.current)
        }

    @Test
    fun replacementPreservesLatestTextReplyOrderAndOtherAttachments() =
        runTest {
            val original = attachment("target", byteArrayOf(1))
            val other = attachment("other", byteArrayOf(2))
            val replacement = attachment("target", byteArrayOf(3))
            val gateway =
                FakeDraftGateway(
                    draft(content = "latest text", replyTo = "reply", attachments = arrayOf(original, other)),
                )
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            val repository = repository(gateway, sessions)

            val result =
                repository.replaceAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = original.id,
                    expectedDigest = original.editorDigest(),
                    replacement = replacement,
                    pendingSession = session(replacement),
                )

            assertTrue(result is MessageDraftMutationResult.Success)
            assertEquals("latest text", gateway.current?.content)
            assertEquals("reply", gateway.current?.replyToMessageIdHex)
            assertEquals(listOf("target", "other"), gateway.current?.mediaAttachments?.map { it.id })
            assertEquals(
                3,
                gateway.current
                    ?.mediaAttachments
                    ?.first()
                    ?.plaintext
                    ?.single()
                    ?.toInt(),
            )
            assertEquals(1, gateway.saveCalls)
            assertTrue(
                sessions.committed(ACCOUNT, GROUP, "target", replacement.editorDigest()) != null,
            )
        }

    @Test
    fun staleBytesFailClosedWithoutSavingOrReplacingPriorSession() =
        runTest {
            val current = attachment("target", byteArrayOf(2))
            val replacement = attachment("target", byteArrayOf(3))
            val gateway = FakeDraftGateway(draft(attachments = arrayOf(current)))
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            val prior = session(current)
            sessions.savePending(prior)
            sessions.promote(ACCOUNT, GROUP, current.id, current.editorDigest())
            val repository = repository(gateway, sessions)

            val result =
                repository.replaceAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = current.id,
                    expectedDigest = attachment("target", byteArrayOf(1)).editorDigest(),
                    replacement = replacement,
                    pendingSession = session(replacement),
                )

            assertEquals(MessageDraftMutationResult.StaleAttachment, result)
            assertEquals(0, gateway.saveCalls)
            assertEquals(
                prior.sourceLeaseId,
                sessions.committed(ACCOUNT, GROUP, current.id, current.editorDigest())?.sourceLeaseId,
            )
        }

    @Test
    fun missingStableIdDoesNotReplaceAttachmentAtSameIndex() =
        runTest {
            val current = attachment("different-id", byteArrayOf(1))
            val replacement = attachment("target", byteArrayOf(2))
            val gateway = FakeDraftGateway(draft(attachments = arrayOf(current)))
            val repository = repository(gateway)

            val result =
                repository.replaceAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = replacement.id,
                    expectedDigest = current.editorDigest(),
                    replacement = replacement,
                    pendingSession = session(replacement),
                )

            assertEquals(MessageDraftMutationResult.MissingAttachment, result)
            assertEquals(0, gateway.saveCalls)
        }

    @Test
    fun ambiguousSaveFailureReReadsAndPromotesCommittedAttachment() =
        runTest {
            val original = attachment("target", byteArrayOf(1))
            val replacement = attachment("target", byteArrayOf(2))
            val gateway =
                FakeDraftGateway(draft(attachments = arrayOf(original))).apply {
                    throwAfterNextSave = true
                }
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            val repository = repository(gateway, sessions)

            val result =
                repository.replaceAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = original.id,
                    expectedDigest = original.editorDigest(),
                    replacement = replacement,
                    pendingSession = session(replacement),
                )

            assertTrue(result is MessageDraftMutationResult.Success)
            assertTrue(
                sessions.committed(ACCOUNT, GROUP, "target", replacement.editorDigest()) != null,
            )
        }

    @Test
    fun failedSaveDiscardsPendingButPreservesPriorCommittedSession() =
        runTest {
            val original = attachment("target", byteArrayOf(1))
            val replacement = attachment("target", byteArrayOf(2))
            val gateway =
                FakeDraftGateway(draft(attachments = arrayOf(original))).apply {
                    throwBeforeNextSave = true
                }
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            val originalSession = session(original)
            sessions.savePending(originalSession)
            sessions.promote(ACCOUNT, GROUP, original.id, original.editorDigest())
            val repository = repository(gateway, sessions)

            val result =
                repository.replaceAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = original.id,
                    expectedDigest = original.editorDigest(),
                    replacement = replacement,
                    pendingSession = session(replacement),
                )

            assertTrue(result is MessageDraftMutationResult.Failure)
            assertEquals(
                originalSession.sourceLeaseId,
                sessions.committed(ACCOUNT, GROUP, original.id, original.editorDigest())?.sourceLeaseId,
            )
            assertNull(sessions.committed(ACCOUNT, GROUP, replacement.id, replacement.editorDigest()))
        }

    @Test
    fun textSavePreservesHydratedAttachments() =
        runTest {
            val attachment = attachment("target", byteArrayOf(1))
            val gateway = FakeDraftGateway(draft(content = "old", attachments = arrayOf(attachment)))
            val repository = repository(gateway)

            val result = repository.saveText(ACCOUNT, GROUP, "new")

            assertTrue(result is MessageDraftMutationResult.Success)
            assertEquals("new", gateway.current?.content)
            assertEquals(
                attachment.editorDigest(),
                gateway.current
                    ?.mediaAttachments
                    ?.single()
                    ?.editorDigest(),
            )
        }

    @Test
    fun textSavePreservesReplyAndAmbiguousCommitIsConfirmed() =
        runTest {
            val gateway =
                FakeDraftGateway(draft(content = "old", replyTo = "reply")).apply {
                    throwAfterNextSave = true
                }

            val result = repository(gateway).saveText(ACCOUNT, GROUP, "latest")

            assertTrue(result is MessageDraftMutationResult.Success)
            assertEquals("latest", gateway.current?.content)
            assertEquals("reply", gateway.current?.replyToMessageIdHex)
        }

    @Test
    fun blankTextDeletesOnlyAnOtherwiseEmptyDraft() =
        runTest {
            val empty = FakeDraftGateway(draft(content = "old"))
            val withReply = FakeDraftGateway(draft(content = "old", replyTo = "reply"))

            repository(empty).saveText(ACCOUNT, GROUP, " ")
            repository(withReply).saveText(ACCOUNT, GROUP, " ")

            assertNull(empty.current)
            assertEquals("reply", withReply.current?.replyToMessageIdHex)
        }

    @Test
    fun inboundMergeUsesAuthoritativeContentAndPreservesOtherFields() =
        runTest {
            val attachment = attachment("target", byteArrayOf(1))
            val gateway = FakeDraftGateway(draft(content = "existing", replyTo = "reply", attachment))

            val result = repository(gateway).mergeText(ACCOUNT, GROUP, " incoming ")

            assertTrue(result is MessageDraftMutationResult.Success)
            assertEquals("existing\nincoming", gateway.current?.content)
            assertEquals("reply", gateway.current?.replyToMessageIdHex)
            assertEquals(
                "target",
                gateway.current
                    ?.mediaAttachments
                    ?.single()
                    ?.id,
            )
        }

    @Test
    fun removingLastAttachmentDeletesAnOtherwiseEmptyDraftAndSession() =
        runTest {
            val attachment = attachment("target", byteArrayOf(1))
            val gateway = FakeDraftGateway(draft(attachments = arrayOf(attachment)))
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            val committed = session(attachment)
            sessions.savePending(committed)
            sessions.promote(ACCOUNT, GROUP, attachment.id, attachment.editorDigest())
            val repository = repository(gateway, sessions)

            val result =
                repository.removeAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = attachment.id,
                    expectedDigest = attachment.editorDigest(),
                )

            assertTrue(result is MessageDraftMutationResult.Success)
            assertNull(gateway.current)
            assertNull(sessions.committed(ACCOUNT, GROUP, attachment.id, attachment.editorDigest()))
        }

    @Test
    fun removingLastAttachmentPreservesNonblankText() =
        runTest {
            val attachment = attachment("target", byteArrayOf(1))
            val gateway = FakeDraftGateway(draft(content = "caption", attachments = arrayOf(attachment)))
            val repository = repository(gateway)

            val result =
                repository.removeAttachment(
                    accountRef = ACCOUNT,
                    groupIdHex = GROUP,
                    attachmentId = attachment.id,
                )

            assertTrue(result is MessageDraftMutationResult.Success)
            assertEquals("caption", gateway.current?.content)
            assertTrue(
                gateway.current
                    ?.mediaAttachments
                    .orEmpty()
                    .isEmpty(),
            )
        }

    /** Startup reconciliation promotes a matching pending session and reclaims stale originals. */
    @Test
    fun startupReconciliationPromotesCommittedPendingAndReclaimsStaleSource() =
        runTest {
            val payloads = InMemoryEditorPayloads()
            val sources =
                EditorSourceStore(
                    payloads = payloads,
                    records = InMemoryEditorStrings(),
                    newId = { "lease-${payloads.values.size}" },
                )
            val keepLease = (sources.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
            val staleLease = (sources.stageBytes(byteArrayOf(2)) as EditorSourceStageResult.Success).lease
            val keep = attachment("keep", byteArrayOf(1))
            val stale = attachment("stale", byteArrayOf(2))
            val gateway = FakeDraftGateway(draft(attachments = arrayOf(keep)))
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            sessions.savePending(session(keep).copy(sourceLeaseId = keepLease.id))
            sessions.savePending(session(stale).copy(sourceLeaseId = staleLease.id))
            val repository = repository(gateway, sessions)

            val result = repository.reconcileEditorState(sources, setOf(ACCOUNT))

            assertEquals(1, result.getOrThrow())
            assertTrue(sessions.committed(ACCOUNT, GROUP, keep.id, keep.editorDigest()) != null)
            assertTrue(sources.bytes(keepLease.id) != null)
            assertNull(sources.bytes(staleLease.id))
        }

    /** Startup reconciliation sweeps an unrecorded original once no lease remains, and keeps it while a draft lives. */
    @Test
    fun reconcileEditorStateSweepsUnrecordedOriginalsWhenUnusedAndKeepsLiveOnes() =
        runTest {
            val payloads = InMemoryEditorPayloads()
            val records = InMemoryEditorStrings()
            val sources = EditorSourceStore(payloads = payloads, records = records, newId = { "live-lease" })
            val liveLease = (sources.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
            payloads.values["orphan-payload"] = byteArrayOf(9)
            val keep = attachment("keep", byteArrayOf(1))
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            assertTrue(sessions.savePending(session(keep).copy(sourceLeaseId = liveLease.id)))

            val withLiveDraft = repository(FakeDraftGateway(draft(attachments = arrayOf(keep))), sessions)
            assertEquals(0, withLiveDraft.reconcileEditorState(sources, setOf(ACCOUNT)).getOrThrow())
            assertNotNull(sources.bytes(liveLease.id))
            assertNotNull(payloads.values["orphan-payload"])

            val withoutLiveDraft = repository(FakeDraftGateway(null), sessions)
            assertEquals(1, withoutLiveDraft.reconcileEditorState(sources, setOf(ACCOUNT)).getOrThrow())
            assertNull(sources.bytes(liveLease.id))
            assertNull(payloads.values["orphan-payload"])
        }

    /** Startup reconciliation keeps encrypted originals intact when session records cannot be read. */
    @Test
    fun startupReconciliationKeepsSourcesWhenEncryptedSessionsCannotBeRead() =
        runTest {
            val payloads = InMemoryEditorPayloads()
            val sources =
                EditorSourceStore(
                    payloads = payloads,
                    records = InMemoryEditorStrings(),
                    newId = { "lease" },
                )
            val lease = (sources.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
            val sessionRecords = InMemoryEditorStrings(failReads = true)

            val result =
                repository(
                    gateway = FakeDraftGateway(null),
                    sessions = EditorSessionStore(sessionRecords),
                ).reconcileEditorState(sources, setOf(ACCOUNT))

            assertTrue(result.isFailure)
            assertTrue(sources.bytes(lease.id) != null)
        }

    /** Startup reconciliation fails closed when encrypted source records cannot be read. */
    @Test
    fun startupReconciliationFailsWhenEncryptedSourcesCannotBeRead() =
        runTest {
            val payloads = InMemoryEditorPayloads()
            val sourceRecords = InMemoryEditorStrings()
            val initialSources =
                EditorSourceStore(
                    payloads = payloads,
                    records = sourceRecords,
                    newId = { "lease" },
                )
            val lease = (initialSources.stageBytes(byteArrayOf(1)) as EditorSourceStageResult.Success).lease
            sourceRecords.failReads = true
            val unavailableSources =
                EditorSourceStore(
                    payloads = payloads,
                    records = sourceRecords,
                )

            val result =
                repository(
                    gateway = FakeDraftGateway(null),
                    sessions = EditorSessionStore(InMemoryEditorStrings()),
                ).reconcileEditorState(unavailableSources, setOf(ACCOUNT))

            assertTrue(result.isFailure)
            assertEquals(
                "Encrypted editor sources are temporarily unavailable",
                result.exceptionOrNull()?.message,
            )
            assertTrue(payloads.values.containsKey(lease.id))
        }

    @Test
    fun draftReadRethrowsCancellation() =
        runTest {
            val gateway = FakeDraftGateway(null).apply { readFailure = CancellationException("cancelled") }

            var propagated = false
            try {
                repository(gateway).draft(ACCOUNT, GROUP)
            } catch (_: CancellationException) {
                propagated = true
            }

            assertTrue(propagated)
        }

    /** Startup reconciliation propagates structured coroutine cancellation. */
    @Test
    fun editorReconciliationRethrowsCancellation() =
        runTest {
            val sessions = EditorSessionStore(InMemoryEditorStrings())
            val existing = attachment("target", byteArrayOf(1))
            assertTrue(sessions.savePending(session(existing)))
            val gateway = FakeDraftGateway(null).apply { readFailure = CancellationException("cancelled") }
            val sources =
                EditorSourceStore(
                    payloads = InMemoryEditorPayloads(),
                    records = InMemoryEditorStrings(),
                )

            var propagated = false
            try {
                repository(gateway, sessions).reconcileEditorState(sources, setOf(ACCOUNT))
            } catch (_: CancellationException) {
                propagated = true
            }

            assertTrue(propagated)
        }

    private fun repository(
        gateway: MessageDraftGateway,
        sessions: EditorSessionStore = EditorSessionStore(InMemoryEditorStrings()),
    ) = MessageDraftRepository(
        gateway = gateway,
        editorSessions = sessions,
        ioDispatcher = UnconfinedTestDispatcher(),
    )

    private fun CoroutineScope.writer(gateway: FakeDraftGateway) = writer(repository(gateway))

    /**
     * A writer that actually debounces, so a save can still be queued when a send completes.
     * The shared [writer] helper coalesces with a zero interval and closes that window before
     * the test can use it.
     */
    private fun TestScope.debouncingWriter(gateway: FakeDraftGateway) =
        CoalescingMessageDraftWriter(
            scope = this,
            drafts =
                MessageDraftRepository(
                    gateway = gateway,
                    editorSessions = EditorSessionStore(InMemoryEditorStrings()),
                    ioDispatcher = StandardTestDispatcher(testScheduler),
                ),
            debounceMillis = DEBOUNCE_MILLIS,
        )

    private fun CoroutineScope.writer(drafts: MessageDraftRepository) =
        CoalescingMessageDraftWriter(
            scope = this,
            drafts = drafts,
            debounceMillis = 0,
        )

    private fun session(attachment: MessageDraftAttachmentFfi) =
        EditorAttachmentSession(
            accountRef = ACCOUNT,
            groupIdHex = GROUP,
            attachmentId = attachment.id,
            attachmentDigest = attachment.editorDigest(),
            sourceLeaseId = "source-${attachment.plaintext.single()}",
            qualityPreference = "standard",
            recipe = PhotoEditRecipe(),
            phase = EditorSessionPhase.Pending,
            updatedAtMs = 0,
        )

    private fun attachment(
        id: String,
        bytes: ByteArray,
    ) = MessageDraftAttachmentFfi(
        id = id,
        fileName = "$id.jpg",
        mediaType = "image/jpeg",
        plaintext = bytes,
        dim = "1x1",
        thumbhash = "hash",
        durationSeconds = null,
        waveformSamples = emptyList(),
    )

    private fun draft(
        content: String = "",
        replyTo: String? = null,
        vararg attachments: MessageDraftAttachmentFfi,
    ) = MessageDraftFfi(
        groupIdHex = GROUP,
        content = content,
        replyToMessageIdHex = replyTo,
        mediaAttachments = attachments.toList(),
        createdAtMs = 1,
        updatedAtMs = 2,
    )

    companion object {
        private const val ACCOUNT = "account"
        private const val GROUP = "group"

        /** Matches the production composer debounce, so the queued-save window is the real one. */
        private const val DEBOUNCE_MILLIS = 250L
    }
}

private class FakeDraftGateway(
    var current: MessageDraftFfi?,
) : MessageDraftGateway {
    var readCalls = 0
    var saveCalls = 0
    var readFailure: Throwable? = null
    var throwBeforeNextSave = false
    var throwAfterNextSave = false
    var throwBeforeNextDelete = false
    var throwAfterNextDelete = false
    var onSave: (String) -> Unit = {}
    var onRead: () -> Unit = {}
    var onDelete: () -> Unit = {}

    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? {
        readCalls += 1
        readFailure?.let { throw it }
        val callback = onRead
        onRead = {}
        callback()
        return current
    }

    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): MessageDraftFfi {
        saveCalls += 1
        if (throwBeforeNextSave) {
            throwBeforeNextSave = false
            error("save failed before commit")
        }
        val saved =
            MessageDraftFfi(
                groupIdHex = groupIdHex,
                content = content,
                replyToMessageIdHex = replyToMessageIdHex,
                mediaAttachments = mediaAttachments,
                createdAtMs = current?.createdAtMs ?: 1,
                updatedAtMs = (current?.updatedAtMs ?: 0) + 1,
            )
        current = saved
        onSave(content)
        if (throwAfterNextSave) {
            throwAfterNextSave = false
            error("save failed after commit")
        }
        return saved
    }

    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) {
        if (throwBeforeNextDelete) {
            throwBeforeNextDelete = false
            error("delete failed before commit")
        }
        current = null
        val callback = onDelete
        onDelete = {}
        callback()
        if (throwAfterNextDelete) {
            throwAfterNextDelete = false
            error("delete failed after commit")
        }
    }

    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}
