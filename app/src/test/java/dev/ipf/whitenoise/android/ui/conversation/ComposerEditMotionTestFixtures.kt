package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import org.junit.Assert.assertTrue

/** Publishes motion state writes before the test advances its paused Compose clock. */
internal fun ComposeContentTestRule.publishEditMotionState(update: () -> Unit) {
    runOnIdle {
        update()
        Snapshot.sendApplyNotifications()
    }
}

/** Checks that the edit is in flight after the vertical animation has started. */
internal fun ComposerEditMotion.assertDescentInProgress() {
    val progress = handoffProgress
    assertTrue("Expected an active descent, progress $progress", hidesEditorText && progress > 0f && progress < 1f)
}
