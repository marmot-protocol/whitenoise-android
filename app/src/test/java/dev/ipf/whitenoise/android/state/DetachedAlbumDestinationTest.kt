package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendAcceptanceFfi
import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.SelectedMessageDraftContentFfi
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Exercise the actual prepared-media route, including the last race inside native admission. */
@RunWith(RobolectricTestRunner::class)
class DetachedAlbumDestinationTest {
    private val original = SelectedMessageDraftContentFfi("group", "", null, emptyList(), 1L, 1L)
    private val engine = DraftUploadEngine(original)
    private val captured = engine.revision
    private val album =
        RetainedMediaUpload(emptyList(), "translation").apply {
            draftHandling = RetainedDraftHandling.COLLECTION_CHUNK
            detachedAlbum = DetachedAlbumDestination("group", captured, "", null) { error("already checked") }
        }

    /** Changing the lineage inside MDK must refuse the snapshot, even after both host checks passed. */
    @Test
    fun successorJoiningInsideAdmissionRejectsTheOriginalRevision() =
        runBlocking {
            val changed =
                object : MarmotInterface by engine.marmot {
                    override suspend fun sendPreparedMediaWithClientToken(
                        accountRef: String,
                        groupIdHex: String,
                        attachments: List<MediaAttachmentReferenceFfi>,
                        caption: String?,
                        clientToken: String,
                        consumingDraft: MessageDraftRevisionFfi?,
                    ): LocalSendAcceptanceFfi {
                        assertSame(captured, consumingDraft)
                        throw MarmotKitException.MessageDraftRevisionConflict()
                    }
                }
            val failure = runCatching { changed.publish() }.exceptionOrNull()
            assertTrue(failure is OptimisticSendCancelledException)
            assertNull(engine.admittedToken)
            assertEquals(original, engine.current)
        }

    /** A file-backed reply with no consuming revision must still supply the captured chat at admission. */
    @Test
    fun replyWithPreservedDraftCannotFollowUpgradeInsideAdmission() =
        runBlocking {
            val lock = Any()
            val notices = RetiredCollectionDictations(lock)
            val target = CollectionRecoveryTarget("account", "group", CollectionAdmissionFence(lock))
            val recovery = DetachedReplyRecovery(notices, target, "original")
            val reply =
                RetainedMediaUpload(emptyList(), "translation", replyTarget = "target").apply {
                    detachedAlbum =
                        DetachedAlbumDestination("group", captured, "", null, recovery) {
                            error("already checked")
                        }
                }
            val changed =
                object : MarmotInterface by engine.marmot {
                    override suspend fun sendPreparedMediaReplyWithClientToken(
                        accountRef: String,
                        groupIdHex: String,
                        targetMessageId: String,
                        attachments: List<MediaAttachmentReferenceFfi>,
                        caption: String?,
                        clientToken: String,
                        consumingDraft: MessageDraftRevisionFfi?,
                    ): LocalSendAcceptanceFfi {
                        assertSame(captured, consumingDraft)
                        throw MarmotKitException.MessageDraftRevisionConflict()
                    }
                }
            val admission = DraftFilesAdmission(null, "token")
            val failure =
                runCatching {
                    changed.publishRetainedMedia("account", "group", emptyList(), reply, admission)
                }.exceptionOrNull()
            assertTrue(failure is OptimisticSendCancelledException)
            val notice = notices.words.value.single()
            assertTrue(notice.attachmentsChanged)
            assertEquals(original, engine.current)
        }

    /** A failed status probe cannot give the words back, even if the chat has already retired. */
    @Test
    fun unknownOwnershipDoesNotRecoverTheCaption() =
        runBlocking {
            val probe = IllegalStateException("status unavailable")
            val result = disbandingAdmission { throw probe }
            assertSame(probe, result.exceptionOrNull()?.suppressed?.single())
        }

    /** When MDK owns the token, the accepted reply wins without a destination read. */
    @Test
    fun acceptedReplyWinsOverRetirement() =
        runBlocking {
            val message = "ab".repeat(32)
            val result = disbandingAdmission { LocalSendStatusFfi.Queued(message) }
            assertEquals(listOf(message), result.getOrThrow().messageIds)
        }

    /** A transient transition alone is not a terminal refusal. */
    @Test
    fun stillActiveChatKeepsTheFailureRetryable() =
        runBlocking {
            album.detachedAlbum =
                DetachedAlbumDestination(GROUP_ID, captured, "", null) { group().copy(disbanding = true) }
            val result = disbandingAdmission { null }
            assertTrue(result.exceptionOrNull() is MarmotKitException.GroupDisbanding)
        }

    /** Automatic byte-budget eviction is not a user decision to discard the transcript. */
    @Test
    fun evictionLeavesTheRefusedWordsRecoverable() =
        runBlocking {
            val lock = Any()
            val notices = RetiredCollectionDictations(lock)
            val target = CollectionRecoveryTarget("account", "group", CollectionAdmissionFence(lock))
            val recovery = DetachedReplyRecovery(notices, target, "original")
            val destination = DetachedAlbumDestination("group", captured, "", null, recovery) { null }
            album.detachedAlbum = destination
            destination.onConfirmedMiss(MarmotKitException.GroupDisbanding("group"), "token")
            album.releaseSource()
            notices.retire("account", "group")
            val notice = notices.words.value.single()
            assertEquals("original", notice.text)
            assertFalse(notice.attachmentsChanged)
        }

    /** A completed read from before Retry cannot take a later attempt's original caption. */
    @Test
    fun retrySupersedesTheRefusalBeforePublishing() =
        runBlocking {
            val lock = Any()
            val notices = RetiredCollectionDictations(lock)
            val target = CollectionRecoveryTarget("account", "group", CollectionAdmissionFence(lock))
            val recovery = DetachedReplyRecovery(notices, target, "original")
            val destination = DetachedAlbumDestination("group", captured, "", null, recovery) { null }
            destination.onConfirmedMiss(MarmotKitException.GroupDisbanding("group"), "token")
            val obsolete = notices.refused.value.single()
            destination.publishBound(engine.marmot, "account") {
                notices.confirmRetirement(obsolete, "replacement")
                LocalSendAcceptanceFfi("token", "event")
            }
            assertTrue(notices.words.value.isEmpty())
            assertTrue(notices.refused.value.isEmpty())
        }

    /** A token absent before the call can belong to MDK by the time the call fails. */
    private suspend fun disbandingAdmission(status: () -> LocalSendStatusFfi?) =
        runCatching {
            var attempted = false
            val boundary =
                nativeBoundary { method, _ -> if (method == "localSendStatus" && attempted) status() else null }
            boundary.admitPreparedSelection(ACCOUNT_REF, GROUP_ID, album, "token") {
                attempted = true
                throw MarmotKitException.GroupDisbanding(GROUP_ID)
            }
        }

    /** The native draft stays with collection cleanup, even when its initial text differs from the caption. */
    @Test
    fun admissionKeepsTheShelfAndDoesNotSaveTheTranslation() =
        runBlocking {
            engine.marmot.publish()
            assertSame(captured, engine.admittedConsuming)
            assertEquals("translation", engine.admittedCaption)
            assertEquals(original, engine.current)
        }

    /** A later save supersedes the reservation. It cannot become the revision supplied on Retry. */
    @Test
    fun newerTypingIsNeverReplacedOrConsumed() =
        runBlocking {
            engine.saveText("later")
            engine.marmot.publish()
            assertSame(captured, engine.admittedConsuming)
            assertEquals("later", engine.current?.content)
        }

    /** A failed probe leaves ownership undecided. Retry must check the destination once MDK reports no send. */
    @Test
    fun missingTokenAfterUncertainRefusalCannotUploadToSuccessor() =
        withRetry(null) {
            val failure = runCatching { retryUpload() }.exceptionOrNull()
            assertTrue(failure.toString(), failure is OptimisticSendCancelledException)
        }

    /** An already accepted token wins even when the original chat has since retired. */
    @Test
    fun recoveredTokenAfterUncertainRefusalSkipsTransfer() {
        val message = "ab".repeat(32)
        withRetry(LocalSendStatusFfi.Queued(message)) {
            assertEquals(listOf(message), retryUpload().acceptance?.messageIds)
        }
    }

    /** Run both the controller and its teardown on the test scheduler. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun withRetry(
        status: LocalSendStatusFfi?,
        verify: suspend ConversationController.() -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var controller: ConversationController? = null
        try {
            controller = retryController(status)
            controller.verify()
        } finally {
            controller?.let { finishMediaFixture(it, it.appState) }
            Dispatchers.resetMain()
        }
    }

    /** Fail the probe after admission, then allow the next lookup to resolve the same token. */
    private suspend fun TestScope.retryController(status: LocalSendStatusFfi?): ConversationController {
        var available = false
        val boundary =
            nativeBoundary { method, _ ->
                if (method == "localSendStatus") {
                    check(available) { "probe unavailable" }
                    status
                } else {
                    null
                }
            }
        album.detachedAlbum =
            DetachedAlbumDestination(GROUP_ID, captured, "", null) {
                group().copy(groupIdHex = "ba".repeat(16))
            }
        album.admissionDispatched = true
        val refusal = staleEpochRejection()
        runCatching {
            boundary.admitLocalSend(ACCOUNT_REF, GROUP_ID, "token", probeExistingAdmission = false) { throw refusal }
        }
        assertEquals(1, refusal.suppressed.size)
        album.forgetUploadAfter(refusal)
        available = true
        val state = scriptedMediaSendAppState(StandardTestDispatcher(testScheduler), boundary)
        return ConversationController(
            appState = state,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
        )
    }

    /** Exercise the production ownership probe and fail if either case starts a transfer. */
    private suspend fun ConversationController.retryUpload() =
        uploadOutsideCommitLock(
            ACCOUNT_REF,
            "key",
            recover = { ownedComposerUpload(ACCOUNT_REF, GROUP_ID, "token") },
            onOwned = {},
            retainedReply = album,
        ) { error("unexpected transfer") }

    private suspend fun MarmotInterface.publish() {
        publishRetainedMedia("account", "group", emptyList(), album, DraftFilesAdmission(null, "token"))
    }
}
