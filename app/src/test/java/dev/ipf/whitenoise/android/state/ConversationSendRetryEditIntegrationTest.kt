package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
@OptIn(ExperimentalCoroutinesApi::class)
internal class ConversationSendRetryEditIntegrationTest : ConversationSendRetryIntegrationFixture() {
    @Test
    fun fixtureCleanupWaitsForAnOwnedIoContinuationToReturnToMain() =
        runMainFixtureTest { fixture ->
            val state = appState()
            val controller =
                fixture.track(ConversationController(state, group(), initialMemberSnapshot = memberSnapshot()))
            val ioGate = SendGate()
            fixture.releaseOnCleanup(ioGate)
            var returnedToMain = false
            state.mutationsScope.launch(Dispatchers.IO) {
                withContext(NonCancellable) {
                    ioGate.pause()
                    withContext(Dispatchers.Main) { returnedToMain = true }
                }
            }
            ioGate.entered.await()
            val cleanup = async { clearAndAwaitConversationTestFixture(controller) }
            runCurrent()
            assertFalse(cleanup.isCompleted)
            assertFalse(returnedToMain)
            ioGate.open()
            cleanup.await()
            assertTrue(returnedToMain)
        }

    /** Wire edit payloads, including another author's forged target, never override the native target row. */
    @Test
    fun mismatchedAuthorEditInTimelineCannotAlterBubble() =
        runTest {
            val controller = ConversationController(appState(), group(), initialMemberSnapshot = memberSnapshot())
            try {
                applyProjection(controller, projectedMessage(5uL))
                applyProjection(
                    controller,
                    projectedEditMessage("forged-edit", "forged revision", sender = "other-author"),
                )
                val target = controller.timeline.first { it.record.messageIdHex == CONFIRMED_MESSAGE_ID }
                assertEquals("hello", controller.displayedText(target.record))
                assertNull(controller.editsByTarget[CONFIRMED_MESSAGE_ID])
            } finally {
                controller.onCleared()
            }
        }

    @Test
    fun confirmedProjectionUsesNativeEditsOnlyWhenItsLedgerTokenIsRetained() =
        runMainFixtureTest {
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
                    applyProjection(controller, projectedMessage(5uL).copy(clientToken = originalToken))
                    controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
                    controller.send("confirmed revision")
                    val expectedNative = originalToken?.let { listOf(it to "confirmed revision") }.orEmpty()
                    val expectedWire =
                        if (originalToken == null) listOf(CONFIRMED_MESSAGE_ID to "confirmed revision") else emptyList()
                    assertEquals(expectedNative, nativeEdits)
                    assertEquals(expectedWire, wireEdits)
                    assertNull(controller.editingMessageId)
                } finally {
                    clearAndAwaitConversationTestFixture(controller)
                }
            }
        }

    @Test
    fun replacementControllerKeepsNewRevisionsInTheNativeSubmissionOrder() =
        runMainFixtureTest { fixture ->
            val originalTokens = mutableListOf<String>()
            val revisionTokens = mutableListOf<String>()
            val state = appState()
            repeat(2) { revision ->
                val controller =
                    fixture.track(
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
                        ),
                    )
                try {
                    controller.retryMembers()
                    applyProjection(controller, projectedMessage(5uL).copy(clientToken = "retained-original-token"))
                    controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
                    controller.send("revision $revision")
                    assertNull(controller.editingMessageId)
                } finally {
                    controller.onCleared()
                }
            }
            assertEquals(listOf("retained-original-token", "retained-original-token"), originalTokens)
            assertEquals(2, revisionTokens.distinct().size)
        }

    @Test
    fun publishedOriginalBeforeProjectionKeepsBothRevisionsOnTheNativePath() =
        runMainFixtureTest { fixture ->
            val revisions = mutableListOf<Triple<String, String, String>>()
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, original, text, token ->
                            revisions += Triple(original, text, token)
                            pendingLocalSend()
                        },
                        originalSummary = successfulSendSummary(),
                    ),
                )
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
        }

    @Test
    fun canonicalPendingTargetKeepsTheOriginalNativeClientToken() =
        runMainFixtureTest { fixture ->
            val originalTokens = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditController { _, _, original, _, _ ->
                        originalTokens += original
                        pendingLocalSend()
                    },
                )
            controller.retryMembers()
            controller.send("hello")
            val originalToken = controller.soleTimelineMessageId
            applyProjection(
                controller,
                projectedMessage(5uL, sourceMessageIdHex = null).copy(clientToken = originalToken),
            )
            settleNativePresentation()
            controller.beginMessageEdit(CONFIRMED_MESSAGE_ID)
            controller.send("canonical pending revision")
            assertEquals(listOf(originalToken), originalTokens)
            assertNull(controller.editingMessageId)
        }

    @Test
    fun oneDiscardRemovesAFailedOriginalAfterItsEarlierEditWasRejected() =
        runMainFixtureTest { fixture ->
            val originalGate = SendGate()
            fixture.releaseOnCleanup(originalGate)
            var statusReads = 0
            val controller =
                fixture.track(
                    ConversationController(
                        appState = appState(),
                        initialGroup = group(),
                        initialMemberSnapshot = memberSnapshot(),
                        groupRosterReader = { _, _ -> authoritativeRoster() },
                        textPublisher = { _, _, _, _ ->
                            originalGate.pause()
                            throw MarmotKitException.Runtime("original was never admitted")
                        },
                        pendingMessageEditPublisher = { _, _, _, _, _ ->
                            throw MarmotKitException.Runtime("original token does not exist")
                        },
                        pendingEditStatusReader = { _, _, _ ->
                            statusReads += 1
                            LocalSendStatusFfi.Rejected
                        },
                    ),
                )
            controller.retryMembers()
            val originalSend = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
            originalGate.entered.await()
            val originalToken = controller.soleTimelineMessageId
            controller.beginMessageEdit(originalToken)
            controller.send("rejected revision")
            runCurrent()
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            originalGate.open()
            originalSend.await()
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            val readsBeforeDiscard = statusReads
            controller.discardFailedSend(controller.timeline.single())
            assertTrue(controller.timeline.isEmpty())
            assertEquals(readsBeforeDiscard, statusReads)
        }

    @Test
    fun temporaryTargetRetryReplacesAnAuthoritativelyRejectedEditToken() =
        runMainFixtureTest { fixture ->
            val editTokens = mutableListOf<String>()
            var reads = 0
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, token ->
                            editTokens += token
                            if (editTokens.size == 1) throw MarmotKitException.Runtime("definite native rejection")
                            pendingLocalSend()
                        },
                        statusReader = { _, _, _ ->
                            reads += 1
                            if (reads == 1) LocalSendStatusFfi.Rejected else queuedNativeStatus()
                        },
                    ),
                )
            controller.sendAndBeginEdit()
            controller.send("retained revision")
            settleNativePresentation()
            assertEquals(MessageStatus.Failed, controller.timeline.single().status)
            controller.retryFailedSend(controller.timeline.single())
            settleNativePresentation()
            assertEquals(2, editTokens.size)
            assertFalse(editTokens[0] == editTokens[1])
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun disposingControllerCancelsItsPendingEditStatusRead() =
        runMainFixtureTest { fixture ->
            val readGate = SendGate()
            fixture.releaseOnCleanup(readGate)
            var completedRead = false
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, _ -> pendingLocalSend(listOf("edit-id")) },
                        statusReader = { _, _, _ ->
                            readGate.pause()
                            completedRead = true
                            publishedNativeEditStatus("edit-id")
                        },
                    ),
                )
            val originalToken = controller.sendAndBeginEdit()
            controller.send("revision")
            applyNativeEditProjection(controller, originalToken, "revision", "edit-id")
            readGate.entered.await()
            controller.onCleared()
            readGate.open()
            settleNativePresentation()
            assertFalse(completedRead)
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
        }

    @Test
    fun durableEditThroughAppStatePreservesThePreEditDraft() =
        runMainFixtureTest { fixture ->
            val state = appState()
            var editCalls = 0
            var sendCallbacks = 0
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, _ ->
                            editCalls += 1
                            pendingLocalSend()
                        },
                        state = state,
                    ),
                )
            controller.retryMembers()
            controller.send("hello")
            state.setDraft(GROUP_ID, TextFieldValue("separate unsent draft"))
            controller.beginMessageEdit(controller.soleTimelineMessageId)
            val newMessageAccepted = state.sendConversationText(controller, "edited body") { sendCallbacks += 1 }
            settleNativePresentation()
            assertFalse(newMessageAccepted)
            assertEquals(0, sendCallbacks)
            assertEquals(1, editCalls)
            assertEquals("separate unsent draft", state.draftFor(GROUP_ID))
            assertNull(controller.editingMessageId)
            assertEquals("edited body", controller.soleDisplayedText())
        }

    @Test
    fun editPublicationBeforeAdmissionReplyDismissesTheEditor() = publicationBeforeAdmissionReply(false)

    @Test
    fun editPublicationBeforeLostAdmissionReplyDismissesTheEditor() = publicationBeforeAdmissionReply(true)

    @Test
    fun rapidPendingRevisionsEnterNativeAdmissionInSubmissionOrder() =
        runMainFixtureTest { fixture ->
            val olderReply = CompletableDeferred<Unit>()
            val newerReply = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(olderReply)
            fixture.releaseOnCleanup(newerReply)
            val admissions = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditController { _, _, _, text, _ ->
                        admissions += text
                        if (text == "older") olderReply.await() else newerReply.await()
                        pendingLocalSend(listOf("$text-edit-id"))
                    },
                )
            controller.sendAndBeginEdit()
            val older = async(start = CoroutineStart.UNDISPATCHED) { controller.send("older") }
            val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer") }
            assertEquals(listOf("older"), admissions)
            assertEquals("newer", controller.soleDisplayedText())
            olderReply.complete(Unit)
            older.await()
            assertNotNull(controller.editingMessageId)
            runCurrent()
            assertEquals(listOf("older", "newer"), admissions)
            newerReply.complete(Unit)
            newer.await()
            assertNull(controller.editingMessageId)
            assertEquals("newer", controller.soleDisplayedText())
        }

    @Test
    fun nativePendingEditIsDurableBeforeOriginalDeliveryAndSettlesByExactEditId() =
        runMainFixtureTest { fixture ->
            val originalReturn = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(originalReturn)
            val edits = mutableListOf<Pair<String, String>>()
            var editPublished = false
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        originalReturn = originalReturn,
                        publisher = { _, _, originalToken, text, _ ->
                            edits += originalToken to text
                            pendingLocalSend(listOf("edit-id"))
                        },
                        statusReader = { _, _, _ ->
                            if (editPublished) publishedNativeEditStatus("edit-id") else queuedNativeStatus()
                        },
                    ),
                )
            controller.retryMembers()
            val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
            val token = controller.soleTimelineMessageId
            controller.beginMessageEdit(token)
            controller.send("revision")
            assertNull(controller.editingMessageId)
            assertEquals(listOf(token to "revision"), edits)
            assertEquals("revision", controller.soleDisplayedText())
            // The canonical projection beats the original admission response.
            applyNativeEditProjection(controller, token)
            assertEquals("revision", controller.soleDisplayedText())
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
            assertEquals("revision", controller.soleDisplayedText())
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertEquals(1, edits.size)
        }

    @Test
    fun nativeEditEventConfirmsPublicationWhileEngineOwnershipKeepsTheClockPending() =
        runMainFixtureTest { fixture ->
            var editToken: String? = null
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, token ->
                            editToken = token
                            pendingLocalSend(listOf("edit-id"))
                        },
                        statusReader = { _, _, _ -> LocalSendStatusFfi.EngineOwned("11".repeat(32)) },
                    ),
                )
            val originalToken = controller.sendAndBeginEdit()
            controller.send("revision")
            applyNativeEditProjection(controller, originalToken, "revision", "edit-id")
            settleNativePresentation()
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            applyProjection(controller, projectedEditMessage("edit-id", "revision", clientToken = editToken))
            settleNativePresentation()
            val publishedOriginal = controller.timeline.first { it.record.kind == 9uL }
            assertEquals(MessageStatus.Sent, publishedOriginal.status)
            assertEquals("revision", controller.displayedText(publishedOriginal.record))
        }

    @Test
    fun failedNativeAdmissionRetainsEditorAndRetriesTheSameRevisionToken() =
        runMainFixtureTest { fixture ->
            val originalReturn = CompletableDeferred<Unit>()
            fixture.releaseOnCleanup(originalReturn)
            val editTokens = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditController(originalReturn) { _, _, _, _, editToken ->
                        editTokens += editToken
                        if (editTokens.size == 1) throw MarmotKitException.Runtime("acknowledgement unavailable")
                        pendingLocalSend(listOf("edit-id"))
                    },
                )
            controller.retryMembers()
            val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
            val token = controller.soleTimelineMessageId
            controller.beginMessageEdit(token)
            controller.send("retained revision")
            assertEquals(token, controller.editingMessageId)
            controller.send("retained revision")
            assertEquals(2, editTokens.size)
            assertEquals(editTokens[0], editTokens[1])
            assertNull(controller.editingMessageId)
            originalReturn.complete(Unit)
            original.await()
        }

    @Test
    fun lateNativeEditFailureCannotReplaceANewerSubmittedRevision() =
        runMainFixtureTest { fixture ->
            val originalReturn = CompletableDeferred<Unit>()
            val olderEditGate = SendGate()
            fixture.releaseOnCleanup(originalReturn)
            fixture.releaseOnCleanup(olderEditGate)
            val controller =
                fixture.track(
                    nativeEditController(originalReturn) { _, _, _, text, _ ->
                        if (text == "older") {
                            olderEditGate.pause()
                            throw MarmotKitException.Runtime("late old failure")
                        }
                        pendingLocalSend(listOf("newer-edit-id"))
                    },
                )
            controller.retryMembers()
            val original = async(start = CoroutineStart.UNDISPATCHED) { controller.send("hello") }
            val token = controller.soleTimelineMessageId
            controller.beginMessageEdit(token)
            val older = async { controller.send("older") }
            olderEditGate.entered.await()
            controller.beginMessageEdit(token)
            val newer = async(start = CoroutineStart.UNDISPATCHED) { controller.send("newer") }
            assertEquals("newer", controller.soleDisplayedText())
            olderEditGate.open()
            older.await()
            newer.await()
            assertEquals("newer", controller.soleDisplayedText())
            assertNull(controller.editingMessageId)
            applyNativeEditProjection(controller, token)
            assertEquals("newer", controller.soleDisplayedText())
            assertEquals(MessageStatus.Pending, controller.timeline.single().status)
            originalReturn.complete(Unit)
            original.await()
        }

    @Test
    fun editAfterAcceptedPendingReturnStaysOnTheTemporaryBubbleUntilProjection() =
        runMainFixtureTest { fixture ->
            val edits = mutableListOf<String>()
            val controller =
                fixture.track(
                    nativeEditController { _, _, _, text, _ ->
                        edits += text
                        pendingLocalSend(listOf("edit-id"))
                    },
                )
            val token = controller.sendAndBeginEdit()
            controller.send("accepted pending revision")
            assertEquals("accepted pending revision", controller.soleDisplayedText())
            assertNull(controller.editingMessageId)
            applyNativeEditProjection(controller, token)
            assertEquals("accepted pending revision", controller.soleDisplayedText())
            assertEquals(listOf("accepted pending revision"), edits)
        }

    @Test
    fun lostNativeEditAcknowledgementSettlesFromNativeStatusAfterTargetReprojects() =
        runMainFixtureTest { fixture ->
            var statusReads = 0
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, _ -> pendingLocalSend() },
                        statusReader = { _, _, _ ->
                            statusReads += 1
                            publishedNativeEditStatus("edit-id")
                        },
                    ),
                )
            val token = controller.sendAndBeginEdit()
            controller.send("recovered revision")
            applyNativeEditProjection(controller, token, "recovered revision", "edit-id")
            settleNativePresentation()
            assertEquals(1, statusReads)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertEquals("recovered revision", controller.soleDisplayedText())
        }

    @Test
    fun identicalProjectionDuringNativeStatusReadRechecksWithoutAnotherSend() =
        runMainFixtureTest { fixture ->
            val readGate = SendGate()
            fixture.releaseOnCleanup(readGate)
            var reads = 0
            val controller =
                fixture.track(
                    nativeEditControllerWithStatus(
                        publisher = { _, _, _, _, _ -> pendingLocalSend(listOf("edit-id")) },
                        statusReader = { _, _, _ ->
                            reads += 1
                            if (reads == 1) {
                                readGate.pause()
                                queuedNativeStatus()
                            } else {
                                publishedNativeEditStatus("edit-id")
                            }
                        },
                    ),
                )
            val token = controller.sendAndBeginEdit()
            controller.send("recovered revision")
            applyNativeEditProjection(controller, token, "recovered revision", "edit-id")
            readGate.entered.await()
            applyNativeEditProjection(controller, token, "recovered revision", "edit-id")
            readGate.open()
            settleNativePresentation()
            assertEquals(2, reads)
            assertEquals(MessageStatus.Sent, controller.timeline.single().status)
            assertEquals("recovered revision", controller.soleDisplayedText())
        }
}
