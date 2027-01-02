package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.whitenoise.android.media.editor.InMemoryMessageDraftGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pauses sends at the same boundaries where account changes and editor writes can interleave. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
internal class RetainedDictationAdmissionTest : ComposerExpansionDestructiveLifecycleFixture() {
    /** An unsaved edit can supersede the UI while the earlier source is still selected by MDK. */
    @Test
    fun failedNewerSaveStillJournalsTheSelectedSource() =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway()
            val fixture = mountedFixture(gateway = gateway)
            val state = fixture.appState
            var recorded = false
            fixture.calls.onTokenSendAttempt = {
                val token = fixture.calls.sendTokens.single()
                val journal = state.attachmentCollections.operations.value["tagged-caption-$token"]
                recorded = journal?.sentCaption?.draftUpdatedAtMs == gateway.current?.updatedAtMs
            }
            val shown = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val earlier = launch { state.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) { release.await() } }
            val request = retained(state).copy(onPendingShown = { shown.complete(Unit) })
            val send = async { state.sendDictationTranscriptIfOriginUnchanged(request) }
            withTimeout(WAIT_MS) { shown.await() }
            gateway.failSave = true
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
            state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals("spoken", gateway.current?.content)
            release.complete(Unit)
            earlier.join()
            assertTrue(send.await())
            assertTrue("MDK admission requires a journal for the original save", recorded)
            assertEquals("newer", state.draftFor(ACCOUNT_REF, GROUP_ID))
        }

    /** Once handed over, the queued send owns its words, never the next draft or its deletion. */
    @Test
    fun queuedSendDoesNotBorrowOrClearTheNextDraft() =
        runWithMainLoop {
            for (edit in listOf("follow-up", "", "spoken")) {
                val gateway = InMemoryMessageDraftGateway()
                val fixture = mountedFixture(gateway = gateway)
                val state = fixture.appState
                val shown = CompletableDeferred<Unit>()
                val send =
                    state.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) {
                        val request = retained(state).copy(onPendingShown = { shown.complete(Unit) })
                        val result = async { state.sendDictationTranscriptIfOriginUnchanged(request) }
                        withTimeout(WAIT_MS) { shown.await() }
                        // The handover already hid the original. Type before clearing or retyping it.
                        state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("next"))
                        state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
                        state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(edit))
                        state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
                        result
                    }
                val newer = gateway.current
                assertEquals(edit, newer?.content.orEmpty())
                assertTrue("already handed over before edit '$edit'", send.await())
                assertEquals(1, fixture.calls.tokenSend.get())
                assertEquals(edit, state.draftFor(ACCOUNT_REF, GROUP_ID).orEmpty())
                assertEquals(newer, gateway.current)
                assertFalse(state.hasTaggedReceipt(fixture.calls.sendTokens.single()))
            }
        }

    /** A failed native read cannot prove that a newer save displaced the old one. */
    @Test
    fun unreadableSaveStopsAdmissionAndKeepsTheNewEdit() =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway()
            val fixture = mountedFixture(gateway = gateway)
            val state = fixture.appState
            val shown = CompletableDeferred<Unit>()
            val send =
                state.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) {
                    val request = retained(state).copy(onPendingShown = { shown.complete(Unit) })
                    val result = async { state.sendDictationTranscriptIfOriginUnchanged(request) }
                    withTimeout(WAIT_MS) { shown.await() }
                    state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("newer"))
                    state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
                    fixture.calls.onSelectedDraftRead = { error("save unavailable") }
                    result
                }
            assertFalse(send.await())
            assertEquals(0, fixture.calls.tokenSend.get())
            assertEquals("newer", state.draftFor(ACCOUNT_REF, GROUP_ID))
            assertEquals("newer", gateway.current?.content)
        }

    /** A retry can outlive its editor. The original receipt and the visible text must both settle. */
    @Test
    fun retrySettlesTheOriginalTokenAcrossASwitch() =
        runWithMainLoop {
            var first = true
            val gateway = InMemoryMessageDraftGateway()
            val fixture =
                mountedFixture(
                    gateway = gateway,
                    sendResult = {
                        if (first) throw MarmotKitException.Publish("refused")
                        successfulSendSummary()
                    },
                )
            val state = fixture.appState
            assertFalse(state.sendDictationTranscriptIfOriginUnchanged(retained(state)))
            first = false
            val chat = fixture.conversationController
            val failed = chat.optimisticMessages.values.single()
            val token = fixture.calls.sendTokens.single()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            fixture.calls.onTokenSendAttempt = {
                started.complete(Unit)
                check(release.await(WAIT_MS, TimeUnit.MILLISECONDS))
            }
            val retry = launch { chat.retryFailedSend(failed) }
            try {
                withTimeout(WAIT_MS) { started.await() }
                state.switchMediaSessionForTest("other")
                val entry = checkNotNull(state.attachmentCollections.operations.value["tagged-caption-$token"])
                assertEquals(token, entry.sentCaption?.clientToken)
                assertEquals("spoken", gateway.current?.content)
                assertEquals("spoken", state.draftFor(ACCOUNT_REF, GROUP_ID))
            } finally {
                release.countDown()
            }
            retry.join()
            state.switchMediaSessionForTest(ACCOUNT_REF)
            assertEquals(listOf(token, token), fixture.calls.sendTokens)
            withTimeout(WAIT_MS) {
                while (gateway.current != null) delay(1L)
                while (!state.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty()) delay(1L)
            }
            assertTrue(state.draftFor(ACCOUNT_REF, GROUP_ID).isNullOrEmpty())
        }

    private enum class Change(
        val allowed: Boolean,
    ) {
        SIGNED_OUT(false),
        RUNTIME_RETIRED(false),
        WIPING(false),
        SWITCHED(true),
        WIPING_OTHER(true),
    }

    /** Change the send owner after journaling and before the group commit lock admits the call. */
    @Test
    fun commitLockRechecksTheOriginalAccountAndRuntime() =
        runWithMainLoop {
            for (change in Change.entries) {
                val fixture = mountedFixture()
                val state = fixture.appState
                val release = CompletableDeferred<Unit>()
                val held = launch { state.withGroupCommitLock(ACCOUNT_REF, GROUP_ID) { release.await() } }
                val send = async { state.sendDictationTranscriptIfOriginUnchanged(retained(state)) }
                withTimeout(WAIT_MS) {
                    val operations = state.attachmentCollections.operations
                    while (operations.value.isEmpty()) delay(1L)
                }
                changeOwner(change, state) {
                    release.complete(Unit)
                    held.join()
                    val admitted =
                        try {
                            send.await()
                        } catch (_: CancellationException) {
                            false
                        }
                    assertEquals(change.name, change.allowed, admitted)
                }
                assertEquals(change.name, if (change.allowed) 1 else 0, fixture.calls.tokenSend.get())
            }
        }

    /** Model the inventory and runtime transitions independently of the temporary wipe guard. */
    private suspend fun changeOwner(
        change: Change,
        state: WhiteNoiseAppState,
        resume: suspend () -> Unit,
    ) {
        val teardown = state.accountSession.teardownSuppression
        when (change) {
            Change.WIPING -> return teardown.suppressing(ACCOUNT_REF, resume)
            Change.WIPING_OTHER -> return teardown.suppressing("other", resume)
            Change.SWITCHED -> state.switchMediaSessionForTest("other")
            Change.SIGNED_OUT -> {
                val field = WhiteNoiseAppState::class.java.getDeclaredField("accountInventory")
                field.isAccessible = true
                val inventory = field.get(state) as AccountInventory
                inventory.accounts = listOf(account().copy(signedOut = true))
            }
            Change.RUNTIME_RETIRED -> {
                val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime")
                field.isAccessible = true
                field.set(state, null)
            }
        }
        resume()
    }

    /** A bubble Retry has to journal even when it has no earlier receipt to find. */
    @Test
    fun retryAfterFirstJournalWriteFailsRecordsBeforeSending() =
        runWithMainLoop {
            val fixture = mountedFixture()
            val state = fixture.appState
            val chat = fixture.conversationController
            val directory =
                state.appContext.noBackupFilesDir
                    .resolve("attachment_collections")
                    .resolve(journalHash(ACCOUNT_REF))
                    .resolve(journalHash(GROUP_ID))
            val read = fixture.calls.onSelectedDraftRead
            fixture.calls.onSelectedDraftRead = {
                read()
                directory.parentFile?.mkdirs()
                check(directory.createNewFile())
            }
            try {
                assertFalse(state.sendDictationTranscriptIfOriginUnchanged(retained(state)))
                assertTrue(directory.isFile)
                assertEquals(0, fixture.calls.tokenSend.get())
                assertTrue(
                    state.attachmentCollections.operations.value
                        .isEmpty(),
                )
            } finally {
                fixture.calls.onSelectedDraftRead = read
                if (directory.isFile) check(directory.delete())
            }
            val recorded = CompletableDeferred<Boolean>()
            fixture.calls.onTokenSendAttempt = {
                recorded.complete(state.hasTaggedReceipt(fixture.calls.sendTokens.single()))
            }
            chat.retryFailedSend(chat.optimisticMessages.values.single())
            assertTrue(withTimeout(WAIT_MS) { recorded.await() })
            assertEquals(1, fixture.calls.tokenSend.get())
        }

    /** A later document belongs to the next draft. The pending text still has to reach MDK exactly once. */
    @Test
    fun queuedTextSurvivesAnAttachmentOnlySave() =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway()
            val fixture = mountedFixture(gateway = gateway)
            val state = fixture.appState
            val shown = CompletableDeferred<Unit>()
            val file =
                MessageDraftAttachmentFfi(
                    "doc",
                    "next.pdf",
                    "application/pdf",
                    byteArrayOf(1),
                    null,
                    null,
                    null,
                    emptyList(),
                )
            var receiptStamp: Long? = null
            fixture.calls.onTokenSendAttempt = {
                val token = fixture.calls.sendTokens.single()
                receiptStamp =
                    state.attachmentCollections.operations.value["tagged-caption-$token"]
                        ?.sentCaption
                        ?.draftUpdatedAtMs
            }
            val send =
                state.withConversationTextSendOrder(ACCOUNT_REF, GROUP_ID) {
                    val request = retained(state).copy(onPendingShown = { shown.complete(Unit) })
                    val result = async { state.sendDictationTranscriptIfOriginUnchanged(request) }
                    withTimeout(WAIT_MS) { shown.await() }
                    val stamp = gateway.current?.updatedAtMs
                    state.messageDraftRepository.addAttachment(ACCOUNT_REF, GROUP_ID, file)
                    assertEquals("spoken", gateway.current?.content)
                    assertTrue(stamp != gateway.current?.updatedAtMs)
                    result to checkNotNull(gateway.current).updatedAtMs
                }
            assertTrue(send.first.await())
            assertEquals(send.second, receiptStamp)
            assertEquals(1, fixture.calls.tokenSend.get())
            withTimeout(WAIT_MS) {
                while (!gateway.current?.content.isNullOrEmpty()) delay(1)
            }
            assertEquals(
                file.id,
                gateway.current
                    ?.mediaAttachments
                    ?.single()
                    ?.id,
            )
        }

    /** A typed replacement is independent even when an old failed dictation is still selected on disk. */
    @Test
    fun olderReceiptDoesNotBlockTypedSendWhenReplacementAutosaveFails() = sendReplacement(clearFirst = false)

    /** A successful empty read rules out the receipt just as a different saved transcript does. */
    @Test
    fun clearedDictationDoesNotBlockTypedSendWhenReplacementAutosaveFails() = sendReplacement(clearFirst = true)

    /** Keep the old refused token around while the next autosave fails. */
    private fun sendReplacement(clearFirst: Boolean) =
        runWithMainLoop {
            val gateway = InMemoryMessageDraftGateway()
            var refuse = true
            val fixture =
                mountedFixture(gateway = gateway, sendResult = {
                    if (refuse) throw MarmotKitException.Publish("refused")
                    successfulSendSummary()
                })
            val state = fixture.appState
            assertFalse(state.sendDictationTranscriptIfOriginUnchanged(retained(state)))
            if (clearFirst) {
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue(""))
                state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
                assertTrue(gateway.current == null)
            }
            assertTrue(state.hasTaggedReceipt(fixture.calls.sendTokens.single()))
            refuse = false
            gateway.failSave = true
            state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("typed later"))
            state.composerDraftExpansionBridge.flushText(ACCOUNT_REF, GROUP_ID)
            assertEquals(if (clearFirst) null else "spoken", gateway.current?.content)
            assertTrue(state.sendConversationText(fixture.conversationController, "typed later"))
            assertEquals(
                2,
                fixture.calls.sendTokens
                    .distinct()
                    .size,
            )
        }

    /** Reserves a mounted transcript with no staged files. */
    private fun retained(state: WhiteNoiseAppState) =
        dictationRequest(state).copy(
            reserveMountedText = {
                state.setDraft(ACCOUNT_REF, GROUP_ID, TextFieldValue("spoken"))
                true
            },
        )

    private companion object {
        const val WAIT_MS = 15_000L
    }
}
