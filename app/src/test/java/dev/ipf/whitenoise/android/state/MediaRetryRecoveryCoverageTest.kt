package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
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
        val retryCall = "requestAttachmentRetry("
        assertEquals(
            "only Retry admits",
            listOf("AttachmentDownloadRetry.kt"),
            filesCalling(retryCall),
        )
        val retryActions = appModuleSource("$STATE/AttachmentDownloadRetry.kt")
        for (action in listOf("attachmentUserActions.retry", "attachmentUserActions.retryAndAwait")) {
            val callStart = retryActions.indexOf("$action(")
            assertTrue("$action must exist", callStart >= 0)
            val arguments = retryActions.kotlinBlockFrom(callStart + action.length, action, '(', ')')
            assertTrue(
                "$action must admit the explicit Retry",
                "admit = { requestAttachmentRetry(request) }" in arguments,
            )
        }
        assertEquals(
            "only these two Retry actions admit",
            2,
            Regex(Regex.escape(retryCall)).findAll(retryActions).count(),
        )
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
        val tileSource = appModuleSource("$MEDIA/TileTransfer.kt")
        assertTrue(
            "rememberTileTransfer must delegate native probing to rememberTileProbedPhase",
            "rememberTileProbedPhase(" in tileSource.functionBody("rememberTileTransfer"),
        )
        val probed = tileSource.functionBody("rememberTileProbedPhase")
        assertTrue("an idle tile must read again on a cache change", "probing,\n        revision,\n    )" in probed)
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

    /** Every media reply admits through prepared reply admission and never blocks Retry on draft drift (#4902). */
    @Test
    fun mediaRepliesAdmitThroughPreparedReplyAndFileCardsGateNativeFeed() {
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
        assertTrue("all replies must take the prepared reply arm", "retained.admitsPreparedReply ->" in publish)
        assertTrue(
            "replies must use prepared reply admission",
            "sendPreparedMediaReplyWithClientToken(" in publish,
        )
        assertTrue(
            "replies must pass captured replyRevision as optional consumingDraft",
            "consumingDraft = retained.replyRevision" in publish,
        )
        val fileUpload =
            appModuleSource("$STATE/ConversationControllerSend.kt").functionBody("uploadFileBackedRetained")
        assertTrue(
            "file-backed replies must skip composer draft reads",
            "preparedAdmission = retained.uploadsBeforeAdmission" in fileUpload,
        )
        val fileBubble = appModuleSource("$MEDIA/MediaFileBubble.kt").functionBody("MediaFileBubble")
        assertTrue("file cards must gate their native feed", "fileCardObservesNativeProgress(" in fileBubble)
        assertTrue(
            "file cards must collect native progress through the gated helper",
            "rememberFileCardNativeProgress(" in fileBubble,
        )
        val gate = appModuleSource("$MEDIA/FileCardNativeProgress.kt")
        assertTrue("Available file cards must not hold a native feed", "AttachmentTransferState.Available" in gate)
        val staged = appModuleSource("$CONVERSATION/ConversationStagedAttachments.kt").functionBody("sendWithCaption")
        assertTrue(
            "staged send settlement must guard late reply cleanup with draft generation and reply selection",
            "captureDraftAndReplySettlement(" in staged && "if (lateSettlement)" in staged,
        )
        val mediaDraft =
            appModuleSource("$CONVERSATION/ConversationMediaDraft.kt").functionBody("captureSendSettlement")
        assertTrue(
            "media draft settlement must guard late reply cleanup with draft generation and reply selection",
            "captureDraftAndReplySettlement(" in mediaDraft && "StagedSendSettlement(" in mediaDraft,
        )
    }

    /** Composable transfer-state observers release on abandonment, and kept-card native feeds ignore cache churn. */
    @Test
    fun attachmentTransferObserversGuardAbandonmentAndKeptNativeProgressIgnoresCacheRevision() {
        assertEquals(
            "only the abandonment-guarded helper, controller facade, and LaunchedEffect acquire transfer state",
            listOf(
                "AttachmentTransferObserver.kt",
                "ConversationController.kt",
                "PersistedAttachmentDownloadEffect.kt",
            ),
            filesCalling("attachmentTransferState("),
        )
        val observer = appModuleSource("$MEDIA/AttachmentTransferObserver.kt")
        assertTrue("observer helper must guard abandoned compositions", "RememberAbandonmentGuard(" in observer)
        assertTrue("observer helper must dispose on guard retirement", "DisposableEffect(guard)" in observer)
        val kept =
            appModuleSource("$CONVERSATION/KeptAttachmentPresentations.kt")
                .functionBody("rememberKeptAttachmentTransfer")
        assertTrue("kept cards must use the guarded observer helper", "rememberAttachmentTransferStateFlow(" in kept)
        val observeStart = kept.indexOf("if (observeNative)")
        assertTrue("kept native progress must dispose its collector when cached", observeStart >= 0)
        val observeOpen = kept.indexOf('{', observeStart)
        val observeBranch = kept.kotlinBlockFrom(observeOpen, "if (observeNative)")
        assertTrue(
            "kept native progress must collect inside the gated branch",
            "collectAsStateWithLifecycle(" in observeBranch,
        )
        val progressKeyStart = observeBranch.indexOf("remember(")
        assertTrue("kept cards must remember native progress", progressKeyStart >= 0)
        val progressKeys = observeBranch.kotlinBlockFrom(progressKeyStart + "remember".length, "remember", '(', ')')
        assertTrue("kept native progress must not restart on global cacheRevision", "cacheRevision" !in progressKeys)
        assertTrue("kept native progress must not fall back to emptyFlow()", "emptyFlow(" !in kept)
    }

    /** Main source files, by name, with a line that calls [call] rather than declaring it. */
    private fun filesCalling(call: String): List<String> =
        appMainKotlinFiles()
            .filter { file -> file.readLines().any { line -> call in line && "fun " !in line } }
            .map { it.name }
            .sorted()

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val CONVERSATION = "src/main/java/dev/ipf/whitenoise/android/ui/conversation"
        const val MEDIA = "$CONVERSATION/media"
        const val ACTIONS = "$STATE/AttachmentControllerActions.kt"
    }
}
