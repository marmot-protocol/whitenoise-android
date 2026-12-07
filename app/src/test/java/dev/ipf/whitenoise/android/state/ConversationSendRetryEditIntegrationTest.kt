package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageTagFfi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Native edit admission, settlement and draft safety through the optimistic send path (#2016). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@Suppress("LargeClass") // Scenarios share one controller fixture; split by topic from a larger suite.
internal class ConversationSendRetryEditIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun fixtureCleanupWaitsForAnOwnedIoContinuationToReturnToMain() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = appState()
            val controller = ConversationController(state, group(), initialMemberSnapshot = memberSnapshot())
            val enteredIo = CompletableDeferred<Unit>()
            val releaseIo = CompletableDeferred<Unit>()
            var returnedToMain = false
            try {
                state.mutationsScope.launch(Dispatchers.IO) {
                    withContext(NonCancellable) {
                        enteredIo.complete(Unit)
                        releaseIo.await()
                        withContext(Dispatchers.Main) { returnedToMain = true }
                    }
                }
                enteredIo.await()
                val cleanup = async { clearAndAwaitConversationTestFixture(controller) }
                runCurrent()
                assertFalse(cleanup.isCompleted)
                assertFalse(returnedToMain)
                releaseIo.complete(Unit)
                cleanup.await()
                assertTrue(returnedToMain)
            } finally {
                releaseIo.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    /** Wire edit payloads, including another author's forged target, never override the native target row. */
    @Test
    fun mismatchedAuthorEditInTimelineCannotAlterBubble() =
        runTest {
            val controller = ConversationController(appState(), group(), initialMemberSnapshot = memberSnapshot())
            try {
                val original = projectedMessage(5uL, null, null)
                applyProjection(controller, original)
                applyProjection(
                    controller,
                    original.copy(
                        messageIdHex = "forged-edit",
                        kind = 1009uL,
                        sender = "other-author",
                        plaintext = "forged revision",
                        tags = listOf(MessageTagFfi(listOf("e", CONFIRMED_MESSAGE_ID))),
                        timelineAt = 6uL,
                    ),
                )
                val target = controller.timeline.first { it.record.messageIdHex == CONFIRMED_MESSAGE_ID }
                assertEquals("hello", controller.displayedText(target.record))
                assertNull(controller.editsByTarget[CONFIRMED_MESSAGE_ID])
            } finally {
                controller.onCleared()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun confirmedProjectionUsesNativeEditsOnlyWhenItsLedgerTokenIsRetained() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                for (originalToken in listOf(null, "retained-original-token")) {
                    val nativeEdits = mutableListOf<Pair<String, String>>()
                    val wireEdits = mutableListOf<Pair<String, String>>()
                    val controller =
                        ConversationController(
                            appState = appState(),
                            initialGroup = group(),
                            initialMemberSnapshot = memberSnapshot(),
                            groupRosterReader = { _, _ -> authoritativeRoster() },
                            pendingMessageEditPublisher = { _, _, original, text, _ ->
                                nativeEdits += original to text
                                pendingLocalSend()
                            },
                            messageEditPublisher = { _, _, target, text -> wireEdits += target to text },
                        )
                    try {
                        controller.retryMembers()
                        applyProjection(controller, projectedMessage(5uL, null, null).copy(clientToken = originalToken))
                        controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
                        controller.send("confirmed revision")
                        val expectedNative = originalToken?.let { listOf(it to "confirmed revision") }.orEmpty()
                        val expectedWire =
                            if (originalToken == null) {
                                listOf(CONFIRMED_MESSAGE_ID to "confirmed revision")
                            } else {
                                emptyList()
                            }
                        assertEquals(expectedNative, nativeEdits)
                        assertEquals(expectedWire, wireEdits)
                        assertNull(controller.editingMessageId)
                    } finally {
                        clearAndAwaitConversationTestFixture(controller)
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun replacementControllerKeepsNewRevisionsInTheNativeSubmissionOrder() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalTokens = mutableListOf<String>()
            val revisionTokens = mutableListOf<String>()
            val state = appState()
            val controllers = mutableListOf<ConversationController>()
            try {
                repeat(2) { revision ->
                    val controller =
                        ConversationController(
                            appState = state,
                            initialGroup = group(),
                            initialMemberSnapshot = memberSnapshot(),
                            groupRosterReader = { _, _ -> authoritativeRoster() },
                            pendingMessageEditPublisher = { _, _, original, _, token ->
                                originalTokens += original
                                revisionTokens += token
                                pendingLocalSend()
                            },
                            messageEditPublisher = { _, _, _, _ ->
                                error("retained native original must keep ordering")
                            },
                        )
                    controllers += controller
                    try {
                        controller.retryMembers()
                        applyProjection(
                            controller,
                            projectedMessage(5uL, null, null).copy(clientToken = "retained-original-token"),
                        )
                        controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
                        controller.send("revision $revision")
                        assertNull(controller.editingMessageId)
                    } finally {
                        controller.onCleared()
                    }
                }
                assertEquals(listOf("retained-original-token", "retained-original-token"), originalTokens)
                assertEquals(2, revisionTokens.distinct().size)
            } finally {
                clearAndAwaitConversationTestFixture(*controllers.toTypedArray())
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun publishedOriginalBeforeProjectionKeepsBothRevisionsOnTheNativePath() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val revisions = mutableListOf<Triple<String, String, String>>()
            val controller =
                nativeEditControllerWithStatus(
                    originalReturn = CompletableDeferred<Unit>().also { it.complete(Unit) },
                    publisher = { _, _, original, text, token ->
                        revisions += Triple(original, text, token)
                        pendingLocalSend()
                    },
                    statusReader = { _, _, _ -> LocalSendStatusFfi.Queued("11".repeat(32)) },
                    originalSummary = successfulSendSummary(),
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val original = controller.timeline.single()
                assertEquals(MessageStatus.Sent, original.status)
                val token = original.record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("first revision")
                assertEquals(1, revisions.size)
                assertNull(controller.editingMessageId)
                controller.beginMessageEdit(token)
                controller.send("second revision")
                assertEquals(listOf(token, token), revisions.map { it.first })
                assertEquals(listOf("first revision", "second revision"), revisions.map { it.second })
                assertEquals(2, revisions.map { it.third }.distinct().size)
                assertNull(controller.editingMessageId)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun canonicalPendingTargetKeepsTheOriginalNativeClientToken() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalTokens = mutableListOf<String>()
            val controller =
                nativeEditController(CompletableDeferred<Unit>().also { it.complete(Unit) }) { _, _, original, _, _ ->
                    originalTokens += original
                    pendingLocalSend()
                }
            try {
                controller.retryMembers()
                controller.send("hello")
                val originalToken =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                applyProjection(
                    controller,
                    projectedMessage(5uL, null, null, sourceMessageIdHex = null).copy(clientToken = originalToken),
                )
                settleNativePresentation()
                controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
                controller.send("canonical pending revision")
                assertEquals(listOf(originalToken), originalTokens)
                assertNull(controller.editingMessageId)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun oneDiscardRemovesAFailedOriginalAfterItsEarlierEditWasRejected() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalStarted = CompletableDeferred<Unit>()
            val originalReturn = CompletableDeferred<Unit>()
            var statusReads = 0
            val controller =
                ConversationController(
                    appState = appState(),
                    initialGroup = group(),
                    initialMemberSnapshot = memberSnapshot(),
                    groupRosterReader = { _, _ -> authoritativeRoster() },
                    textPublisher = { _, _, _, _ ->
                        originalStarted.complete(Unit)
                        originalReturn.await()
                        throw MarmotKitException.Runtime("original was never admitted")
                    },
                    pendingMessageEditPublisher = { _, _, _, _, _ ->
                        throw MarmotKitException.Runtime("original token does not exist")
                    },
                    pendingEditStatusReader = { _, _, _ ->
                        statusReads += 1
                        LocalSendStatusFfi.Rejected
                    },
                )
            try {
                controller.retryMembers()
                val originalSend = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
                originalStarted.await()
                val originalToken =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(originalToken)
                controller.send("rejected revision")
                runCurrent()
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                originalReturn.complete(Unit)
                originalSend.await()
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                val readsBeforeDiscard = statusReads
                controller.discardFailedSend(controller.timeline.single())
                assertTrue(controller.timeline.isEmpty())
                assertEquals(readsBeforeDiscard, statusReads)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun temporaryTargetRetryReplacesAnAuthoritativelyRejectedEditToken() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val editTokens = mutableListOf<String>()
            var reads = 0
            val controller =
                nativeEditControllerWithStatus(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                    { _, _, _, _, token ->
                        editTokens += token
                        if (editTokens.size == 1) throw MarmotKitException.Runtime("definite native rejection")
                        pendingLocalSend()
                    },
                    { _, _, _ ->
                        reads += 1
                        if (reads == 1) LocalSendStatusFfi.Rejected else LocalSendStatusFfi.Queued("11".repeat(32))
                    },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                controller.beginMessageEdit(
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                controller.send("retained revision")
                settleNativePresentation()
                assertEquals(MessageStatus.Failed, controller.timeline.single().status)
                controller.retryFailedSend(controller.timeline.single())
                settleNativePresentation()
                assertEquals(2, editTokens.size)
                assertFalse(editTokens[0] == editTokens[1])
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun disposingControllerCancelsItsPendingEditStatusRead() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var completedRead = false
            val controller =
                nativeEditControllerWithStatus(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                    { _, _, _, _, _ -> pendingLocalSend(listOf("edit-id")) },
                    { _, _, _ ->
                        started.complete(Unit)
                        release.await()
                        completedRead = true
                        publishedNativeEditStatus("edit-id")
                    },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val originalToken =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(originalToken)
                controller.send("revision")
                applyNativeEditProjection(controller, originalToken, "revision", "edit-id")
                started.await()
                controller.onCleared()
                release.complete(Unit)
                settleNativePresentation()
                assertFalse(completedRead)
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            } finally {
                release.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun durableEditThroughAppStatePreservesThePreEditDraft() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val state = appState()
            var editCalls = 0
            var sendCallbacks = 0
            val controller =
                nativeEditControllerWithStatus(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                    { _, _, _, _, _ ->
                        editCalls += 1
                        pendingLocalSend()
                    },
                    { _, _, _ -> LocalSendStatusFfi.Queued("11".repeat(32)) },
                    state,
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                state.setDraft(GROUP_ID, TextFieldValue("separate unsent draft"))
                controller.beginMessageEdit(
                    controller.timeline
                        .single()
                        .record.messageIdHex,
                )
                val newMessageAccepted = state.sendConversationText(controller, "edited body") { sendCallbacks += 1 }
                settleNativePresentation()
                assertFalse(newMessageAccepted)
                assertEquals(0, sendCallbacks)
                assertEquals(1, editCalls)
                assertEquals("separate unsent draft", state.draftFor(GROUP_ID))
                assertNull(controller.editingMessageId)
                assertEquals("edited body", controller.displayedText(controller.timeline.single().record))
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    fun editPublicationBeforeAdmissionReplyDismissesTheEditor() = publicationBeforeAdmissionReply(false)

    @Test
    fun editPublicationBeforeLostAdmissionReplyDismissesTheEditor() = publicationBeforeAdmissionReply(true)

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun rapidPendingRevisionsEnterNativeAdmissionInSubmissionOrder() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val olderReply = CompletableDeferred<Unit>()
            val newerReply = CompletableDeferred<Unit>()
            val admissions = mutableListOf<String>()
            val controller =
                nativeEditController(CompletableDeferred<Unit>().also { it.complete(Unit) }) { _, _, _, text, _ ->
                    admissions += text
                    if (text == "older") olderReply.await() else newerReply.await()
                    pendingLocalSend(listOf("$text-edit-id"))
                }
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                val older = async(start = CoroutineStart.UNDISPATCHED) { controller.send("older") }
                val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer") }
                assertEquals(listOf("older"), admissions)
                assertEquals("newer", controller.displayedText(controller.timeline.single().record))
                olderReply.complete(Unit)
                older.await()
                assertNotNull(controller.editingMessageId)
                runCurrent()
                assertEquals(listOf("older", "newer"), admissions)
                newerReply.complete(Unit)
                newer.await()
                assertNull(controller.editingMessageId)
                assertEquals("newer", controller.displayedText(controller.timeline.single().record))
            } finally {
                olderReply.complete(Unit)
                newerReply.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun nativePendingEditIsDurableBeforeOriginalDeliveryAndSettlesByExactEditId() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>()
            val edits = mutableListOf<Pair<String, String>>()
            var editPublished = false
            val controller =
                nativeEditControllerWithStatus(originalReturn, { _, _, originalToken, text, _ ->
                    edits += originalToken to text
                    pendingLocalSend(listOf("edit-id"))
                }, { _, _, _ ->
                    if (editPublished) {
                        publishedNativeEditStatus("edit-id")
                    } else {
                        LocalSendStatusFfi.Queued("11".repeat(32))
                    }
                })
            try {
                controller.retryMembers()
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("revision")
                assertNull(controller.editingMessageId)
                assertEquals(listOf(token to "revision"), edits)
                assertEquals("revision", controller.displayedText(controller.timeline.single().record))
                // The canonical projection beats the original admission response.
                applyNativeEditProjection(controller, token)
                assertEquals("revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                // Admission already projects the revision, but the engine has not claimed it yet.
                applyNativeEditProjection(controller, token, "revision", "edit-id")
                settleNativePresentation()
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                originalReturn.complete(Unit)
                original.await()
                editPublished = true
                applyNativeEditProjection(controller, token, "revision", "edit-id")
                settleNativePresentation()
                assertEquals("revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Sent, controller.timeline.single().status)
                assertEquals(1, edits.size)
            } finally {
                originalReturn.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun nativeEditEventConfirmsPublicationWhileEngineOwnershipKeepsTheClockPending() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            var editToken: String? = null
            val controller =
                nativeEditControllerWithStatus(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                    { _, _, _, _, token ->
                        editToken = token
                        pendingLocalSend(listOf("edit-id"))
                    },
                    { _, _, _ -> LocalSendStatusFfi.EngineOwned("11".repeat(32)) },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val originalToken =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(originalToken)
                controller.send("revision")
                applyNativeEditProjection(controller, originalToken, "revision", "edit-id")
                settleNativePresentation()
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                applyProjection(
                    controller,
                    projectedMessage(6uL, null, null).copy(
                        messageIdHex = "edit-id",
                        clientToken = editToken,
                        kind = 1009uL,
                        plaintext = "revision",
                        tags = listOf(MessageTagFfi(listOf("e", CONFIRMED_MESSAGE_ID))),
                    ),
                )
                settleNativePresentation()
                val publishedOriginal = controller.timeline.first { it.record.kind == 9uL }
                assertEquals(MessageStatus.Sent, publishedOriginal.status)
                assertEquals("revision", controller.displayedText(publishedOriginal.record))
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun failedNativeAdmissionRetainsEditorAndRetriesTheSameRevisionToken() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>()
            val editTokens = mutableListOf<String>()
            val controller =
                nativeEditController(originalReturn, { _, _, _, _, editToken ->
                    editTokens += editToken
                    if (editTokens.size == 1) throw MarmotKitException.Runtime("acknowledgement unavailable")
                    pendingLocalSend(listOf("edit-id"))
                })
            try {
                controller.retryMembers()
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("retained revision")
                assertEquals(token, controller.editingMessageId)
                controller.send("retained revision")
                assertEquals(2, editTokens.size)
                assertEquals(editTokens[0], editTokens[1])
                assertNull(controller.editingMessageId)
                originalReturn.complete(Unit)
                original.await()
            } finally {
                originalReturn.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun lateNativeEditFailureCannotReplaceANewerSubmittedRevision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>()
            val olderEditReturn = CompletableDeferred<Unit>()
            val olderEditStarted = CompletableDeferred<Unit>()
            val controller =
                nativeEditController(originalReturn, { _, _, _, text, _ ->
                    if (text == "older") {
                        olderEditStarted.complete(Unit)
                        olderEditReturn.await()
                        throw MarmotKitException.Runtime("late old failure")
                    }
                    pendingLocalSend(listOf("newer-edit-id"))
                })
            try {
                controller.retryMembers()
                val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                val older = async { controller.send("older") }
                olderEditStarted.await()
                controller.beginMessageEdit(token)
                val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer") }
                assertEquals("newer", controller.displayedText(controller.timeline.single().record))
                olderEditReturn.complete(Unit)
                older.await()
                newer.await()
                assertEquals("newer", controller.displayedText(controller.timeline.single().record))
                assertNull(controller.editingMessageId)
                applyNativeEditProjection(controller, token)
                assertEquals("newer", controller.displayedText(controller.timeline.single().record))
                assertEquals(MessageStatus.Pending, controller.timeline.single().status)
                originalReturn.complete(Unit)
                original.await()
            } finally {
                originalReturn.complete(Unit)
                olderEditReturn.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun editAfterAcceptedPendingReturnStaysOnTheTemporaryBubbleUntilProjection() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>().also { it.complete(Unit) }
            val edits = mutableListOf<String>()
            val controller =
                nativeEditController(originalReturn) { _, _, _, text, _ ->
                    edits += text
                    pendingLocalSend(listOf("edit-id"))
                }
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("accepted pending revision")
                assertEquals("accepted pending revision", controller.displayedText(controller.timeline.single().record))
                assertNull(controller.editingMessageId)
                applyNativeEditProjection(controller, token)
                assertEquals("accepted pending revision", controller.displayedText(controller.timeline.single().record))
                assertEquals(listOf("accepted pending revision"), edits)
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun lostNativeEditAcknowledgementSettlesFromNativeStatusAfterTargetReprojects() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val originalReturn = CompletableDeferred<Unit>().also { it.complete(Unit) }
            var statusReads = 0
            val controller =
                nativeEditControllerWithStatus(
                    originalReturn,
                    { _, _, _, _, _ -> pendingLocalSend() },
                    { _, _, _ ->
                        statusReads += 1
                        publishedNativeEditStatus("edit-id")
                    },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("recovered revision")
                applyNativeEditProjection(controller, token, "recovered revision", "edit-id")
                settleNativePresentation()
                assertEquals(1, statusReads)
                assertEquals(MessageStatus.Sent, controller.timeline.single().status)
                assertEquals("recovered revision", controller.displayedText(controller.timeline.single().record))
            } finally {
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun identicalProjectionDuringNativeStatusReadRechecksWithoutAnotherSend() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val firstRead = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            var reads = 0
            val controller =
                nativeEditControllerWithStatus(
                    CompletableDeferred<Unit>().also { it.complete(Unit) },
                    { _, _, _, _, _ -> pendingLocalSend(listOf("edit-id")) },
                    { _, _, _ ->
                        reads += 1
                        if (reads == 1) {
                            firstRead.complete(Unit)
                            releaseRead.await()
                            LocalSendStatusFfi.Queued("11".repeat(32))
                        } else {
                            publishedNativeEditStatus("edit-id")
                        }
                    },
                )
            try {
                controller.retryMembers()
                controller.send("hello")
                val token =
                    controller.timeline
                        .single()
                        .record.messageIdHex
                controller.beginMessageEdit(token)
                controller.send("recovered revision")
                applyNativeEditProjection(controller, token, "recovered revision", "edit-id")
                firstRead.await()
                applyNativeEditProjection(controller, token, "recovered revision", "edit-id")
                releaseRead.complete(Unit)
                settleNativePresentation()
                assertEquals(2, reads)
                assertEquals(MessageStatus.Sent, controller.timeline.single().status)
                assertEquals("recovered revision", controller.displayedText(controller.timeline.single().record))
            } finally {
                releaseRead.complete(Unit)
                clearAndAwaitConversationTestFixture(controller)
                Dispatchers.resetMain()
            }
        }
}
