package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.LocalSendStatusFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.authoritativeRoster
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.emptyMarkdownDocument
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.group
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaImetaTag
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.memberSnapshot
import dev.ipf.whitenoise.android.ui.conversation.awaitUntil
import dev.ipf.whitenoise.android.ui.conversation.draftText
import dev.ipf.whitenoise.android.ui.conversation.earlyPhotoConversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Route a translated mounted row through real admission and a second attempt with its original token. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MountedCaptionRefusalTest {
    /** A terminal refusal leaves the user able to edit the original words. */
    @Test
    fun rejectedTokenRestoresWords() = checkFailure(LocalSendStatusFfi.Rejected)

    /** A membership refusal is definitive even when the same token is retried. */
    @Test
    fun newMembersRefusalRestoresWords() = checkFailure(LocalSendStatusFfi.RefusedNewMembers)

    /** An unwritable cleanup journal must stop admission before the first native probe. */
    @Test
    fun failedJournalRestoresWords() = checkFailure(null)

    /** A file blocking the test journal directory simulates a write failure on both attempts. */
    private fun checkFailure(refusal: LocalSendStatusFfi?) {
        val probes = mutableListOf<String>()
        val engine =
            object : MarmotInterface by DraftUploadEngine(null).marmot {
                override fun localSendStatus(
                    accountRef: String,
                    groupIdHex: String,
                    clientToken: String,
                ): LocalSendStatusFfi? {
                    probes += clientToken
                    return refusal
                }
            }
        earlyPhotoConversation(runtime = AppMarmotRuntime("test", engine)) { fixture ->
            val controller = admissionController(fixture.state)
            val directory = File(fixture.state.appContext.noBackupFilesDir, "attachment_collections")
            val blocker = File(directory, journalHash(fixture.account))
            try {
                controller.retryMembers()
                val id = if (refusal == null) "inline" else null
                val pick = PendingAttachment(byteArrayOf(1), "text/plain", "a.txt", nativeDraftAttachmentId = id)
                val send = requireNotNull(controller.queueAttachments(listOf(pick), "traduit"))
                val retained = requireNotNull(controller.retainedMediaUploads.get(send.key))
                retained.draftHandling = RetainedDraftHandling.COMPOSER_SELECTION
                val revision = fixture.state.composerDraftGeneration(fixture.account, fixture.group)
                val caption = MountedDictatedCaption(fixture.account, fixture.group, revision, "spoken")
                controller.keepDictatedCaption(send, caption)
                if (refusal == null) {
                    blocker.parentFile?.mkdirs()
                    check(blocker.createNewFile())
                }
                controller.uploadQueued(send) {}
                awaitUntil("original restored") { fixture.draftText == "spoken" }
                val failed = controller.optimisticMessages.getValue(send.key)
                assertEquals(MessageStatus.Failed, failed.status)
                assertEquals(refusal != null, retained.admissionDispatched)
                controller.retryFailedSend(failed)
                assertEquals(MessageStatus.Failed, controller.optimisticMessages.getValue(send.key).status)
                assertEquals("spoken", fixture.draftText)
                if (refusal == null) {
                    assertTrue(probes.isEmpty())
                } else {
                    assertTrue(probes.size >= 3 && probes.all { it == send.tempId })
                }
            } finally {
                if (refusal == null && blocker.isFile) blocker.delete()
                controller.onCleared()
            }
        }
    }

    /** Stub only upload, leaving publication and its journal on the production path. */
    private fun admissionController(state: WhiteNoiseAppState) =
        ConversationController(
            appState = state,
            initialGroup = group(),
            initialMemberSnapshot = memberSnapshot(),
            groupRosterReader = { _, _ -> authoritativeRoster() },
            mediaUploader = { _, _, request -> acceptedUploadResult(request.attachments.size) },
            mediaImetaTagsBuilder = { _, _, _ -> listOf(mediaImetaTag()) },
            markdownParser = { emptyMarkdownDocument() },
        )
}
