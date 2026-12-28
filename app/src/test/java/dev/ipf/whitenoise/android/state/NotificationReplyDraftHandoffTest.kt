package dev.ipf.whitenoise.android.state

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MessageDraftAttachmentFfi
import dev.ipf.marmotkit.MessageDraftFfi
import dev.ipf.marmotkit.MessageDraftSummaryFfi
import dev.ipf.whitenoise.android.media.editor.CoalescingMessageDraftWriter
import dev.ipf.whitenoise.android.media.editor.EditorSessionStore
import dev.ipf.whitenoise.android.media.editor.MessageDraftGateway
import dev.ipf.whitenoise.android.media.editor.MessageDraftRepository
import dev.ipf.whitenoise.android.media.editor.NoOpEditorStringStore
import dev.ipf.whitenoise.android.notifications.NotificationReplyDraft
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationReplyDraftHandoffTest {
    @Test
    fun coldImportPreservesWhitespaceAndSameTapIsConsumedOnlyOnce() =
        runTest {
            val fixture = fixture()
            val target = target(" unfinished\nreply ")
            assertTrue(fixture.handoff.stage(target))
            assertTrue(fixture.handoff.stage(target))
            assertEquals(" unfinished\nreply ", fixture.store.get("account-b", "group-b"))
            assertEquals(1, fixture.gateway.saves)
            assertEquals(1, fixture.hydrations)
        }

    @Test
    fun existingDraftAndReplyTargetRemainInTheirOwnAccount() =
        runTest {
            val fixture = fixture()
            val attachment =
                MessageDraftAttachmentFfi(
                    "file",
                    "note.txt",
                    "text/plain",
                    byteArrayOf(1),
                    null,
                    null,
                    null,
                    emptyList(),
                )
            fixture.gateway.drafts["account-b" to "group-b"] =
                draft("existing").copy(replyToMessageIdHex = "quoted-message", mediaAttachments = listOf(attachment))
            fixture.gateway.drafts["account-a" to "group-b"] = draft("other account")
            assertTrue(fixture.handoff.stage(target("notification reply")))
            val saved = fixture.gateway.drafts.getValue("account-b" to "group-b")
            assertEquals("existing\nnotification reply", saved.content)
            assertEquals("quoted-message", saved.replyToMessageIdHex)
            assertEquals(listOf(attachment), saved.mediaAttachments)
            assertEquals(
                "other account",
                fixture.gateway.drafts
                    .getValue("account-a" to "group-b")
                    .content,
            )
        }

    @Test
    fun cancelledNavigationWaiterDoesNotCancelOrRepeatAcceptedSave() =
        runTest {
            val fixture = fixture()
            val target = target("partial")
            fixture.writer.submit("account-b", "group-b", "pending edit")
            val first = async { fixture.handoff.stage(target) }
            runCurrent()
            assertTrue(first.isActive)
            first.cancel()
            val second = async { fixture.handoff.stage(target) }
            advanceUntilIdle()
            assertTrue(second.await())
            assertEquals(2, fixture.gateway.saves)
            assertEquals("pending edit\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun saveFailureKeepsHandoffForRetryWithoutDuplicatingAmbiguouslyCommittedText() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failAfterSave = true
            fixture.gateway.failReadAfterCommit = true
            val target = target("partial")
            assertTrue(fixture.handoff.stage(target))
            assertEquals(
                "partial",
                fixture.gateway.drafts
                    .getValue("account-b" to "group-b")
                    .content,
            )
            assertEquals(1, fixture.gateway.saves)
            assertEquals("partial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun persistentFailureIsBoundedAndDoesNotConsumeTheDraft() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failBeforeSaveCount = 3
            val target = target("partial")
            assertFalse(fixture.handoff.stage(target))
            assertEquals(3, fixture.gateway.attempts)
            assertTrue(fixture.handoff.stage(target))
            assertEquals("partial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun repeatedTerminalFailuresReportOnceAndStillPermitRecovery() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failBeforeSaveCount = 6
            val target = target("partial")
            assertFalse(fixture.handoff.stage(target))
            assertFalse(fixture.handoff.stage(target))
            assertEquals(1, fixture.failures)
            assertTrue(fixture.handoff.stage(target))
            assertEquals(1, fixture.failures)
            assertEquals("partial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun routingRestartsShareOneNavigationWaitDeadline() =
        runTest {
            val fixture = fixture(debounceMillis = 10_000L)
            fixture.writer.submit("account-b", "group-b", "queued")
            val first = async { fixture.handoff.stage(target("partial")) }
            runCurrent()
            advanceTimeBy(1_000L)
            first.cancel()
            val second = async { fixture.handoff.stage(target("partial")) }
            assertFalse(second.await())
            assertEquals(3_000L, testScheduler.currentTime)
            assertEquals(0, fixture.failures)
            advanceUntilIdle()
            assertEquals("queued\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun accountRemovalRetiresFailedComposerTextBeforeTheAccountCanBeReused() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failBeforeSaveCount = 1
            val oldGeneration = fixture.writer.submit("account-b", "group-b", "private failed edit")
            advanceUntilIdle()
            fixture.handoff.removeAccount("account-b")
            fixture.writer.removeAccount("account-b")
            assertFalse(fixture.writer.isCurrent("account-b", "group-b", oldGeneration))
            assertTrue(fixture.handoff.stage(target("fresh reply")))
            assertEquals("fresh reply", fixture.store.get("account-b", "group-b"))
            assertEquals(1, fixture.gateway.saves)
        }

    @Test
    fun plainSignOutSavesAcceptedKeystrokesBeforeRetiringEditorMemory() =
        runTest {
            val fixture = fixture()
            fixture.writer.submit("account-b", "group-b", "last queued edit")
            fixture.writer.flushAccount("account-b")
            fixture.writer.removeAccount("account-b")
            assertEquals(
                "last queued edit",
                fixture.gateway.drafts
                    .getValue("account-b" to "group-b")
                    .content,
            )
            assertEquals(1, fixture.gateway.saves)
        }

    @Test
    fun signOutRetriesARetainedFailedEditOnceAndReportsAnUnrecoverableSave() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failBeforeSaveCount = 1
            fixture.writer.submit("account-b", "group-b", "retained edit")
            advanceUntilIdle()
            assertTrue(fixture.writer.flushAccount("account-b"))
            assertEquals(2, fixture.gateway.attempts)
            assertEquals(
                "retained edit",
                fixture.gateway.drafts
                    .getValue("account-b" to "group-b")
                    .content,
            )
            fixture.gateway.failBeforeSaveCount = 2
            fixture.writer.submit("account-b", "group-b", "cannot persist")
            advanceUntilIdle()
            assertFalse(fixture.writer.flushAccount("account-b"))
            assertEquals(4, fixture.gateway.attempts)
        }

    @Test
    fun accountRemovalCancelsAnOutstandingDeliveryAfterItsPendingEntryWasRetired() =
        runTest {
            var accountAvailable = true
            val fixture = fixture(debounceMillis = 10_000L, available = { accountAvailable })
            fixture.writer.submit("account-b", "group-b", "queued")
            val navigation = async { fixture.handoff.stage(target("retired reply")) }
            runCurrent()
            accountAvailable = false
            assertFalse(navigation.await())
            fixture.handoff.removeAccount("account-b")
            accountAvailable = true
            advanceUntilIdle()
            assertEquals(1, fixture.gateway.saves)
            assertEquals(
                "queued",
                fixture.gateway.drafts
                    .getValue("account-b" to "group-b")
                    .content,
            )
        }

    @Test
    fun accountWipeCancelsQueuedPrivateTextWithoutDiscardingAnotherAccountsEdit() =
        runTest {
            val fixture = fixture()
            fixture.writer.submit("account-b", "group-b", "wiped private text")
            fixture.writer.submit("account-a", "group-b", "other account edit")
            fixture.writer.removeAccount("account-b")
            advanceUntilIdle()
            assertNull(fixture.gateway.drafts["account-b" to "group-b"])
            assertEquals(
                "other account edit",
                fixture.gateway.drafts
                    .getValue("account-a" to "group-b")
                    .content,
            )
            assertEquals(1, fixture.gateway.saves)
        }

    @Test
    fun accountRemovalRejectsTheCompletionOfAnAlreadyStartedMerge() =
        runTest {
            val fixture = fixture()
            fixture.gateway.onNextRead = { fixture.writer.removeAccount("account-b") }
            val merge = async { fixture.writer.mergeText("account-b", "group-b", "retired text") }
            advanceUntilIdle()
            assertTrue(merge.isCancelled)
            assertNull(fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun lateSuccessfulImportCannotRetryAfterReceiptPruningAndANewerEdit() =
        runTest {
            val fixture = fixture(debounceMillis = 3_500L)
            fixture.writer.submit("account-b", "group-b", "queued")
            assertFalse(fixture.handoff.stage(target("partial")))
            assertEquals(0, fixture.failures)
            advanceUntilIdle()
            assertEquals("queued\npartial", fixture.store.get("account-b", "group-b"))
            assertEquals(0, fixture.failures)
            repeat(33) { index ->
                val target =
                    target("another reply").copy(
                        groupIdHex = "other-group-$index",
                        replyDraft = NotificationReplyDraft("other-delivery-$index", "another reply"),
                    )
                assertTrue(fixture.handoff.stage(target))
            }
            fixture.writer.submit("account-b", "group-b", "newer edit")
            advanceUntilIdle()
            val savesBeforeRetry = fixture.gateway.saves
            fixture.handoff.retryPending("account-b", "group-b")
            assertEquals(savesBeforeRetry, fixture.gateway.saves)
            assertEquals(
                "newer edit",
                fixture.gateway.drafts
                    .getValue("account-b" to "group-b")
                    .content,
            )
        }

    @Test
    fun failureAfterCancelledWaiterDoesNotPoisonTheNextRouteAttempt() =
        runTest {
            val fixture = fixture()
            fixture.writer.submit("account-b", "group-b", "pending edit")
            fixture.gateway.failBeforeSaveCount = 4
            val target = target("partial")
            val cancelled = async { fixture.handoff.stage(target) }
            runCurrent()
            cancelled.cancel()
            advanceUntilIdle()
            assertTrue(fixture.handoff.stage(target))
            assertEquals("pending edit\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun pendingComposerKeystrokesAreFlushedBeforeMerge() =
        runTest {
            val fixture = fixture()
            fixture.writer.submit("account-b", "group-b", "new local edit")
            runCurrent()
            assertTrue(fixture.handoff.stage(target("partial")))
            assertEquals("new local edit\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun newerComposerEditCannotBeOverwrittenByDelayedMergeHydration() =
        runTest {
            val fixture = fixture()
            val completion = fixture.writer.mergeText("account-b", "group-b", "old incoming")
            fixture.writer.submit("account-b", "group-b", "new local edit")
            fixture.store.set("account-b", "group-b", TextFieldValue("new local edit"))
            fixture.writer.hydrateMergedDraft(fixture.store, "account-b", "group-b", completion) {
                fixture.hydrations += 1
            }
            assertEquals("new local edit", fixture.store.get("account-b", "group-b"))
            assertEquals(0, fixture.hydrations)
        }

    @Test
    fun acceptedSendCannotBeResurrectedByAnOldMergeCompletion() =
        runTest {
            val fixture = fixture()
            val completion = fixture.writer.mergeText("account-b", "group-b", "already sent")
            fixture.writer.beginSuccessfulSendCleanup("account-b", "group-b", checkNotNull(completion.generation)) {
                fixture.store.set("account-b", "group-b", TextFieldValue(""))
            }
            fixture.writer.hydrateMergedDraft(fixture.store, "account-b", "group-b", completion) {
                fixture.hydrations += 1
            }
            assertNull(fixture.store.get("account-b", "group-b"))
            assertEquals(0, fixture.hydrations)
        }

    @Test
    fun firstImportDoesNotDiscardTextThatRepeatsTheExistingDraftSuffix() =
        runTest {
            val fixture = fixture()
            fixture.gateway.drafts["account-b" to "group-b"] = draft("existing\npartial")
            assertTrue(fixture.handoff.stage(target("partial")))
            assertEquals("existing\npartial\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun failedBeforeCommitDoesNotMistakeAnOldMatchingSuffixForThisDelivery() =
        runTest {
            val fixture = fixture()
            fixture.gateway.drafts["account-b" to "group-b"] = draft("existing\npartial")
            fixture.gateway.failBeforeSaveCount = 1
            assertTrue(fixture.handoff.stage(target("partial")))
            assertEquals("existing\npartial\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun deferredFailureRecoversOnlyItsDraftWithoutANavigationCallback() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failBeforeSaveCount = 3
            assertFalse(fixture.handoff.stage(target("partial")))
            fixture.handoff.retryPending("other-account", "group-b")
            assertEquals(3, fixture.gateway.attempts)
            fixture.handoff.retryPending("account-b", "group-b")
            assertEquals("partial", fixture.store.get("account-b", "group-b"))
        }

    /** A start that fails leaves the held reply for the next time its chat opens. */
    @Test
    fun replyHeldThroughAFailedStartIsRecoveredWhenItsChatOpens() =
        runTest {
            val fixture = fixture()
            val start = runCatching { fixture.handoff.stageWhenReady(target("partial"), 1_000L) { error("no start") } }
            assertTrue(start.isFailure)
            assertEquals(0, fixture.gateway.attempts)
            fixture.handoff.retryPending("account-b", "group-b")
            advanceUntilIdle()
            assertEquals("partial", fixture.store.get("account-b", "group-b"))
        }

    /** The fixture's account stays usable, like one signed in again, and still must not get the old reply. */
    @Test
    fun accountRemovalDuringTheStartDropsTheHeldReply() =
        runTest {
            val fixture = fixture()
            val removeAccount: suspend () -> Unit = { fixture.handoff.removeAccount("account-b") }
            assertFalse(fixture.handoff.stageWhenReady(target("private"), 1_000L, removeAccount))
            fixture.handoff.retryPending("account-b", "group-b")
            advanceUntilIdle()
            assertEquals(0, fixture.gateway.attempts)
        }

    @Test
    fun retainedFailedComposerEditBlocksStaleNativeHydrationUntilMergeRecoversIt() =
        runTest {
            val fixture = fixture()
            fixture.gateway.failBeforeSaveCount = 1
            val generation = fixture.writer.submit("account-b", "group-b", "unsaved local edit")
            advanceUntilIdle()
            assertNull(fixture.writer.loadIfCurrent("account-b", "group-b", generation))
            assertTrue(fixture.handoff.stage(target("partial")))
            assertEquals("unsaved local edit\npartial", fixture.store.get("account-b", "group-b"))
        }

    @Test
    fun cancelledDeliveryDoesNotCancelAnActiveRoutingCaller() =
        runTest {
            val fixture = fixture()
            fixture.gateway.cancelNextRead = true
            assertFalse(fixture.handoff.stage(target("partial")))
            assertTrue(fixture.handoff.stage(target("partial")))
        }

    private fun TestScope.fixture(
        debounceMillis: Long = 250L,
        available: (NotificationTarget) -> Boolean = { true },
    ): DraftHandoffFixture {
        val gateway = HandoffDraftGateway()
        val repository =
            MessageDraftRepository(
                gateway,
                EditorSessionStore(NoOpEditorStringStore),
                StandardTestDispatcher(testScheduler),
            )
        val writer = CoalescingMessageDraftWriter(this, repository, debounceMillis = debounceMillis)
        val store = DraftStore(StateBNoDrafts)
        return DraftHandoffFixture(gateway, writer, store).also {
            it.handoff =
                NotificationReplyDraftHandoff(
                    this,
                    writer,
                    store,
                    available = available,
                    onFailed = { it.failures += 1 },
                    nowMillis = { testScheduler.currentTime },
                ) {
                    it.hydrations += 1
                }
        }
    }

    private fun target(text: String) =
        NotificationTarget(
            "account-b",
            "group-b",
            "message-b",
            NotificationTargetKind.MESSAGE,
            NotificationReplyDraft("delivery-id", text),
        )

    private fun draft(text: String) = MessageDraftFfi("group-b", text, null, emptyList(), 1L, 2L)
}

private class DraftHandoffFixture(
    val gateway: HandoffDraftGateway,
    val writer: CoalescingMessageDraftWriter,
    val store: DraftStore,
) {
    lateinit var handoff: NotificationReplyDraftHandoff
    var hydrations = 0
    var failures = 0
}

/** The app's draft repository over [gateway], by default an empty working store. */
internal fun handoffDraftRepository(gateway: HandoffDraftGateway = HandoffDraftGateway()): MessageDraftRepository =
    MessageDraftRepository(gateway, EditorSessionStore(NoOpEditorStringStore), Dispatchers.IO)

/** An in-memory draft store whose reads and saves can be made to fail. */
internal class HandoffDraftGateway : MessageDraftGateway {
    val drafts = mutableMapOf<Pair<String, String>, MessageDraftFfi>()
    var saves = 0
    var failAfterSave = false
    var failReadAfterCommit = false
    var failReads = 0
    var cancelNextRead = false
    var failBeforeSaveCount = 0
    var attempts = 0
    var onNextRead: (() -> Unit)? = null
    var onSaved: () -> Unit = {}

    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): MessageDraftFfi? {
        val callback = onNextRead
        onNextRead = null
        callback?.invoke()
        if (cancelNextRead) {
            cancelNextRead = false
            throw CancellationException("cancelled native delivery")
        }
        if (failReads > 0) {
            failReads -= 1
            error("authoritative read unavailable")
        }
        return drafts[accountRef to groupIdHex]
    }

    override fun save(
        accountRef: String,
        groupIdHex: String,
        content: String,
        replyToMessageIdHex: String?,
        mediaAttachments: List<MessageDraftAttachmentFfi>,
    ): MessageDraftFfi {
        attempts += 1
        if (failBeforeSaveCount > 0) {
            failBeforeSaveCount -= 1
            error("save failed before commit")
        }
        saves += 1
        val draft = MessageDraftFfi(groupIdHex, content, replyToMessageIdHex, mediaAttachments, 1L, 2L)
        drafts[accountRef to groupIdHex] = draft
        onSaved()
        if (failAfterSave) {
            failAfterSave = false
            if (failReadAfterCommit) failReads = 1
            error("ambiguous commit")
        }
        return draft
    }

    override fun delete(
        accountRef: String,
        groupIdHex: String,
    ) {
        drafts.remove(accountRef to groupIdHex)
    }

    override fun summaries(accountRef: String): List<MessageDraftSummaryFfi> = emptyList()
}
