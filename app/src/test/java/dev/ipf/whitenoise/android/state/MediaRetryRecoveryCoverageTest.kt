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
    /** The Retry action is the one production path that forgives a refused content, loaded or found in history. */
    @Test
    fun onlyAnExplicitRetryForgivesARefusal() {
        val retry = appModuleSource(ACTIONS).functionBody("retryAttachmentTransfer")
        assertTrue("Retry must lift the retried content's refusal", "forgiveRetriedAttachment(" in retry)
        val forgivers = filesCalling("MediaRefusalLedger.forgive(")
        assertEquals("only Retry's helper forgives", listOf("ConversationAttachments.kt"), forgivers)
        val helperCallers = filesCalling("forgiveRetriedAttachment(")
        assertEquals("only Retry calls the helper", listOf("AttachmentControllerActions.kt"), helperCallers)
        val helper = appModuleSource("$STATE/ConversationAttachments.kt").functionBody("forgiveRetriedAttachment")
        assertTrue("an unloaded timeline resolves the reference", "resolveAttachmentReference(" in helper)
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
        const val MEDIA = "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media"
        const val ACTIONS = "$STATE/AttachmentControllerActions.kt"
    }
}
