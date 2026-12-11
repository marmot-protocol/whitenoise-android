package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate: what a deliberate Retry recovers stays limited to that Retry (#4902). Only the user's Retry lifts a
 * content's decode quarantine, so automatic loads keep their crash-loop protection. A cached native state read lasts
 * only until the media cache changes or the user retries or cancels the attachment. A video the player fails to
 * decode offers Retry without deleting a cached file that is still valid.
 * `ConversationAttachmentRetryRecoveryTest` and `MediaViewerVideoControlsScreenshotTest` own the behavior.
 */
class MediaRetryRecoveryCoverageTest {
    /**
     * Only a deliberate Retry forgives a refused content: the action forgives a loaded row before admission, and Retry
     * admission forgives a row it finds in MDK's history before the Retry is accepted and the viewer reloads.
     */
    @Test
    fun onlyAnExplicitRetryForgivesARefusal() {
        val retry = appModuleSource(ACTIONS).functionBody("retryAttachmentTransfer")
        assertTrue("Retry must lift a loaded row's refusal", "forgiveRetriedAttachment(" in retry)
        val forgivers = listOf("ConversationAttachments.kt", "NativeAttachmentDemand.kt")
        assertEquals("only Retry forgives", forgivers, filesCalling("MediaRefusalLedger.forgive("))
        val helperCallers = filesCalling("forgiveRetriedAttachment(")
        assertEquals("only Retry calls the helper", listOf("AttachmentControllerActions.kt"), helperCallers)
        val admission = appModuleSource("$STATE/NativeAttachmentDemand.kt").functionBody("requestAttachmentRetry")
        val forgive = admission.indexOf("MediaRefusalLedger.forgive(it.reference.plaintextSha256)")
        assertTrue("admission must forgive a row found in history", forgive >= 0)
        assertTrue("before the native demand", forgive < admission.indexOf("requestNativeInteractiveAttachment("))
        assertEquals("only Retry admits", listOf("AppState.kt"), filesCalling("requestAttachmentRetry("))
    }

    /** A cached native state read expires with the media cache revision and is dropped by Retry and Cancel. */
    @Test
    fun nativeStateReadsExpireWithTheCacheAndUserActions() {
        val actions = appModuleSource(ACTIONS)
        assertTrue(
            "the read must be keyed by the media cache revision",
            "appState.mediaCacheRevision.value" in actions.functionBody("attachmentNativeState"),
        )
        assertTrue(
            "Retry must replace the card's read",
            "= SUPERSEDED_STATE_READ to" in actions.functionBody("retryAttachmentTransfer"),
        )
        assertTrue(
            "a read overtaken by Retry or Cancel must be dropped",
            "nativeAttachmentStateReads[key] === held" in actions.functionBody("attachmentNativeState"),
        )
        val tile = appModuleSource("$MEDIA/TileTransfer.kt").functionBody("rememberTileTransfer")
        assertTrue("an idle tile must read again on a cache change", "probing,\n        revision,\n    )" in tile)
        val cancellation = appModuleSource("$STATE/AttachmentTransferCancellation.kt")
        val cancel = cancellation.functionBody("cancelAttachmentTransfer")
        assertTrue("Cancel must replace the card's read", "= SUPERSEDED_STATE_READ to" in cancel)
    }

    /** The viewer's failure notice is shown only for failures the cached file survives, and Retry plays again. */
    @Test
    fun aDecodeFailureOffersRetryWithoutDiscardingTheFile() {
        val controls = appModuleSource("$MEDIA/VideoViewerControls.kt")
        assertTrue(
            "the notice must replace the controls and retry by starting the player again",
            "if (playback.failed) VideoViewerPlaybackFailure(player::play" in controls,
        )
        val failed = controls.functionBody("of")
        assertTrue(
            "a cache-invalidating failure downloads again instead",
            "playbackErrorInvalidatesAttachmentCache(" in failed,
        )
        assertTrue("a failed paused seek keeps its own recovery", "!is RawPausedSeekFailure" in failed)
    }

    /** Voice and contact replies stay out of composer drafts and admit directly through prepared reply admission. */
    @Test
    fun voiceAndContactRepliesAdmitDirectlyWithoutStagingIntoComposerDraft() {
        val sender = appModuleSource("$CONVERSATION/ConversationMediaSender.kt")
        assertTrue(
            "shared contact replies must disable draft reply staging",
            "stageReplyInDraft = false" in sender.functionBody("sendSharedContact"),
        )
        assertTrue(
            "voice replies must disable draft reply staging",
            "stageReplyInDraft = false" in sender.functionBody("sendVoiceAttachment"),
        )
        val publish = appModuleSource("$STATE/DraftFilesUpload.kt").functionBody("publishRetainedMedia")
        assertTrue("draftless replies must take their own admission arm", "retained.admitsDraftlessReply ->" in publish)
        assertTrue(
            "draftless replies must use prepared reply admission",
            "sendPreparedMediaReplyWithClientToken(" in publish,
        )
        assertTrue("draftless replies must consume no draft", "consumingDraft = null" in publish)
        val fileUpload =
            appModuleSource("$STATE/ConversationControllerSend.kt").functionBody("uploadFileBackedRetained")
        assertTrue(
            "file-backed draftless replies must skip composer draft reads",
            "preparedAdmission = retained.uploadsBeforeAdmission" in fileUpload,
        )
    }

    /** Main source files, by name, with a line that calls [call] rather than declaring it. */
    private fun filesCalling(call: String): List<String> =
        appModuleFile("src/main/java")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> file.readLines().any { line -> call in line && "fun " !in line } }
            .map { it.name }
            .sorted()
            .toList()

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val CONVERSATION = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        const val MEDIA = "$CONVERSATION/media"
        const val ACTIONS = "$STATE/AttachmentControllerActions.kt"
    }
}
