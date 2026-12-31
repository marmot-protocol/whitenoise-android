package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.skipItems
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A send with only failed files left shows a one-line summary with Retry failed; the rest waits behind Details. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AttachmentCollectionBlockedPanelTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val retried = mutableListOf<String>()
    private var retriedAll = 0

    /** A failed two-photo send names what was sent and what failed, with one action that retries every failure. */
    @Test
    fun aFailedTwoPhotoSendIsOneLineWithOneRetry() {
        render(failedTwoPhotoSend())

        composeRule.onNodeWithText("0 of 2 sent, 2 failed").assertIsDisplayed()
        composeRule.onAllNodesWithText(text(R.string.attachment_collection_retry_failed)).assertCountEquals(1)
        listOf(
            text(R.string.attachment_collection_show_items),
            text(R.string.retry),
            text(R.string.attachment_collection_skip_failed),
            text(R.string.attachment_collection_cancel),
        ).forEach { hidden -> composeRule.onAllNodesWithText(hidden).assertCountEquals(0) }
        composeRule.onNodeWithTag("conversation.attachment.collection.progress").assertDoesNotExist()

        composeRule.onNodeWithText(text(R.string.attachment_collection_retry_failed)).performClick()
        assertEquals(1, retriedAll)
        assertEquals(emptyList<String>(), retried)
    }

    /** Twelve PDFs and one EPUB with two failures read "11 of 13 sent, 2 failed", and a skipped file is neither. */
    @Test
    fun theSummaryCountsSentAndFailedFiles() {
        val planned = List(13) { PlannedCollectionItem("file-$it", CollectionItemKind.DOCUMENT, 1_000L) }
        val operation = operation("thirteen-files", planned)
        val ended =
            operation.chunks.foldIndexed(operation) { index, current, chunk ->
                if (index == 1 || index == 6) {
                    current.withChunkState(chunk.id, CollectionChunkState.FAILED, CollectionItemState.FAILED, 0L)
                } else {
                    current.withChunkState(chunk.id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, 0L)
                }
            }
        var current by mutableStateOf(ended)
        val actions = AttachmentCollectionPanelActions({}, {}, {}, {}, {}, {})
        composeRule.setContent { WhiteNoiseTheme { AttachmentCollectionProgress(current, actions) } }
        composeRule.onNodeWithText("11 of 13 sent, 2 failed").assertIsDisplayed()

        val skipped = ended.failedChunks.first().itemIds
        composeRule.runOnIdle { current = ended.skipItems(skipped.toSet(), 0L) }
        composeRule.onNodeWithText("11 of 13 sent, 1 failed").assertIsDisplayed()
    }

    /** While files are still going, a failed one does not turn the panel into the summary. */
    @Test
    fun aFailureWithFilesStillToSendKeepsTheProgressPanel() {
        val planned = List(3) { PlannedCollectionItem("file-$it", CollectionItemKind.DOCUMENT, 1_000L) }
        val operation = operation("three-files", planned)
        val first = operation.chunks.first().id
        val failing = operation.withChunkState(first, CollectionChunkState.FAILED, CollectionItemState.FAILED, 0L)
        val actions = AttachmentCollectionPanelActions({}, {}, {}, {}, {}, {})
        composeRule.setContent {
            WhiteNoiseTheme { AttachmentCollectionProgress(failing, actions, waitingForConnection = true) }
        }

        composeRule.onNodeWithTag("conversation.attachment.collection.progress").assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.attachment_collection_waiting_connection)).assertIsDisplayed()
        composeRule.onAllNodesWithText(text(R.string.attachment_collection_retry_failed)).assertCountEquals(0)
    }

    /** Details reveals Skip failed, Cancel and each item with its own Retry, and hides them again. */
    @Test
    fun detailsRevealsTheSecondaryChoicesAndItems() {
        val operation = failedTwoPhotoSend()
        render(operation)

        composeRule.onNodeWithText(text(R.string.details)).performClick()
        composeRule.onNodeWithText(text(R.string.attachment_collection_skip_failed)).assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.attachment_collection_cancel)).assertIsDisplayed()
        composeRule.onNodeWithTag("conversation.attachment.collection.items").assertIsDisplayed()
        composeRule.onAllNodesWithText(text(R.string.retry)).onFirst().performClick()
        assertEquals(listOf(operation.chunks.single().id), retried)

        composeRule.onNodeWithText(text(R.string.attachment_collection_hide_details)).performClick()
        composeRule.onNodeWithTag("conversation.attachment.collection.items").assertDoesNotExist()
        composeRule.onAllNodesWithText(text(R.string.attachment_collection_skip_failed)).assertCountEquals(0)
    }

    /** Items opened to watch a running send stay apart from the later summary, whose Details start collapsed. */
    @Test
    fun itemsOpenedWhileRunningLeaveTheLaterSummaryCollapsed() {
        val planned = List(1) { PlannedCollectionItem("file-$it", CollectionItemKind.DOCUMENT, 1_000L) }
        val running = operation("one-file", planned)
        var current by mutableStateOf(running)
        val actions = AttachmentCollectionPanelActions({ retried += it }, {}, {}, {}, {}, {})
        composeRule.setContent { WhiteNoiseTheme { AttachmentCollectionProgress(current, actions) } }
        composeRule.onNodeWithText(text(R.string.attachment_collection_show_items)).performClick()
        composeRule.onNodeWithTag("conversation.attachment.collection.items").assertIsDisplayed()

        composeRule.runOnIdle {
            current =
                running.withChunkState(
                    running.chunks.first().id,
                    CollectionChunkState.FAILED,
                    CollectionItemState.FAILED,
                    0L,
                )
        }

        composeRule.onNodeWithText(text(R.string.details)).assertIsDisplayed()
        composeRule.onNodeWithTag("conversation.attachment.collection.items").assertDoesNotExist()
        composeRule.onAllNodesWithText(text(R.string.attachment_collection_skip_failed)).assertCountEquals(0)
    }

    /** Renders the production panel for [operation], recording which chunks the user retries. */
    private fun render(operation: AttachmentCollectionOperation) {
        val actions = AttachmentCollectionPanelActions({ retried += it }, { retriedAll += 1 }, {}, {}, {}, {})
        composeRule.setContent { WhiteNoiseTheme { AttachmentCollectionProgress(operation, actions) } }
        composeRule.waitForIdle()
    }

    /** Two photos planned into one message whose send failed before anything was accepted. */
    private fun failedTwoPhotoSend(): AttachmentCollectionOperation {
        val planned = List(2) { PlannedCollectionItem("photo-$it", CollectionItemKind.MEDIA, 1_000L) }
        val operation = operation("two-photos", planned)
        return operation.withChunkState(
            operation.chunks.single().id,
            CollectionChunkState.FAILED,
            CollectionItemState.FAILED,
            0L,
        )
    }

    /** A fresh operation [id] planned from [planned] items. */
    private fun operation(
        id: String,
        planned: List<PlannedCollectionItem>,
    ) = AttachmentCollectionOperation(
        id = id,
        accountRef = "account",
        groupIdHex = "group",
        items = planned.map { CollectionItem(it.id, "content://shot/${it.id}", it.kind) },
        chunks = planAttachmentChunks(id, planned),
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    /** The English text of [id]. */
    private fun text(id: Int): String = context.getString(id)
}
