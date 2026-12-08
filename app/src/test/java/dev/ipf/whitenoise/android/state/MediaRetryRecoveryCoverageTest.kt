package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Invariant gate: what a deliberate Retry recovers stays limited to that Retry (#4902). Only the user's Retry lifts a
 * content's decode quarantine, so automatic loads keep their crash-loop protection. A file card's cached native state
 * read lasts only until the media cache changes or the user retries or cancels it, and an idle card holds no transfer
 * watch. A video the player fails to decode offers Retry without deleting a cached file that is still valid.
 * `ConversationAttachmentRetryRecoveryTest` and `MediaViewerVideoControlsScreenshotTest` own the behavior.
 */
class MediaRetryRecoveryCoverageTest {
    /** The Retry action is the one production caller that forgives a refused content. */
    @Test
    fun onlyAnExplicitRetryForgivesARefusal() {
        val retry = appModuleSource(ACTIONS).functionBody("retryAttachmentTransfer")
        assertTrue("Retry must lift the retried content's refusal", "MediaRefusalLedger.forgive(" in retry)
        val callers =
            appModuleFile("src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && "MediaRefusalLedger.forgive(" in it.readText() }
                .map { it.name }
                .toList()
        assertEquals("no automatic path may forgive a refusal", listOf("AttachmentControllerActions.kt"), callers)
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
            "Retry must drop the card's read",
            "nativeAttachmentStateReads.remove(" in actions.functionBody("retryAttachmentTransfer"),
        )
        val cancellation = appModuleSource("$STATE/AttachmentTransferCancellation.kt")
        val cancel = cancellation.functionBody("cancelAttachmentTransfer")
        assertTrue("Cancel must drop the card's read", "nativeAttachmentStateReads.remove(" in cancel)
    }

    /** A file card watches native progress only through the gated helper, never unconditionally. */
    @Test
    fun aFileCardWatchesNativeProgressOnlyWhileATransferShows() {
        val card = appModuleSource("$MEDIA/MediaFileBubble.kt")
        assertTrue("the card must use the gated helper", "rememberFileNativeProgress(" in card)
        assertFalse("the card must not open its own watch", "attachmentNativeProgress(" in card)
        val helper = appModuleSource("$MEDIA/TileTransfer.kt").functionBody("rememberFileNativeProgress")
        assertTrue("the watch must be gated", "if (observing) controller.attachmentNativeProgress(" in helper)
    }

    /** The viewer's failure notice is shown only for failures the cached file survives, and Retry re-prepares. */
    @Test
    fun aDecodeFailureOffersRetryWithoutDiscardingTheFile() {
        val controls = appModuleSource("$MEDIA/VideoViewerControls.kt")
        assertTrue(
            "the notice must replace the controls and retry by starting the player again",
            "if (playback.failed) VideoViewerPlaybackFailure(player::retryPlayback" in controls,
        )
        val retry = appModuleSource("$MEDIA/VideoViewerPlaybackFailure.kt").functionBody("retryPlayback")
        assertTrue("Retry must play, not only ready the player", "prepare()" in retry && "play()" in retry)
        val failed = controls.functionBody("of")
        assertTrue(
            "a cache-invalidating failure downloads again instead",
            "playbackErrorInvalidatesAttachmentCache(" in failed,
        )
        assertTrue("a failed paused seek keeps its own recovery", "!is RawPausedSeekFailure" in failed)
    }

    private companion object {
        const val STATE = "src/main/java/dev/ipf/whitenoise/android/state"
        const val MEDIA = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media"
        const val ACTIONS = "$STATE/AttachmentControllerActions.kt"
    }
}
