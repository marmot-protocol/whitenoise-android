package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.printToString
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.ui.conversation.media.videoAttachmentOpenTestTag
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercises the viewer navigation while its retained clip's local playback read is pending. */
internal fun ComposeContentTestRule.jumpFromRetainedVideo(
    fixture: MediaDownloadIntegrationFixture,
    source: String,
    waitMs: Long,
) {
    val releaseRead = CountDownLatch(1)
    fixture.onReadAttachmentAsset = { check(releaseRead.await(waitMs, TimeUnit.MILLISECONDS)) }
    try {
        val retained = onNodeWithTag(videoAttachmentOpenTestTag(source, 0))
        retained.assertIsDisplayed().performClick()
        val label = hasContentDescription(appString(R.string.more_options))
        val overflow = hasClickAction() and (label or hasAnyDescendant(label))
        try {
            waitUntil(waitMs) { onAllNodes(overflow, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        } catch (failure: ComposeTimeoutException) {
            val roots = onAllNodes(isRoot(), useUnmergedTree = true)
            val tree = roots.fetchSemanticsNodes().indices.joinToString("\n") { roots[it].printToString() }
            throw AssertionError("The viewer overflow action was unavailable.\n$tree", failure)
        }
        onNode(overflow, useUnmergedTree = true)
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNodeWithText(appString(R.string.shared_content_go_to_message))
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)
        onNode(overflow, useUnmergedTree = true).assertDoesNotExist()
    } finally {
        releaseRead.countDown()
    }
}
