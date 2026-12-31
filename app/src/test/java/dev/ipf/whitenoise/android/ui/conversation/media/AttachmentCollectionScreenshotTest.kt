@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AttachmentCollectionOperation
import dev.ipf.whitenoise.android.state.CollectionChunkState
import dev.ipf.whitenoise.android.state.CollectionItem
import dev.ipf.whitenoise.android.state.CollectionItemKind
import dev.ipf.whitenoise.android.state.CollectionItemState
import dev.ipf.whitenoise.android.state.PlannedCollectionItem
import dev.ipf.whitenoise.android.state.cancelUnaccepted
import dev.ipf.whitenoise.android.state.planAttachmentChunks
import dev.ipf.whitenoise.android.state.withChunkState
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionPanelActions
import dev.ipf.whitenoise.android.ui.conversation.AttachmentCollectionProgress
import dev.ipf.whitenoise.android.ui.conversation.PendingCollectionTimelineRow
import dev.ipf.whitenoise.android.ui.conversation.collectionTimeline
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Pins the large-collection staging grid and the collection progress panel (#2576) across themes,
 * right-to-left layout and large fonts.
 */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AttachmentCollectionScreenshotTest : ShotsComposeV2Test() {
    /** The grid of a 45-item mixed collection with one item selected, light theme. */
    @Test fun collectionGridLight() = captureGrid("light")

    /** The same grid in the dark theme. */
    @Test fun collectionGridDark() = captureGrid("dark", dark = true)

    /** Large type in right-to-left layout keeps the bulk bar and badges readable. */
    @Test fun collectionGridDarkLargeRtl() = captureGrid("dark_large_rtl", dark = true, rtl = true, fontScale = 1.6f)

    @Test fun collectionPanelsLight() = capturePanels("light")

    /** The same panels in the dark theme. */
    @Test fun collectionPanelsDark() = capturePanels("dark", dark = true)

    /** Large type in right-to-left layout wraps the panel actions instead of clipping them. */
    @Test fun collectionPanelsLargeRtl() = capturePanels("large_rtl", rtl = true, fontScale = 1.6f)

    /** A cancelled collection with an unknown send result still offers Resume. */
    @Test fun cancelledCollectionPanelLight() = captureCancelledPanel("light")

    @Test fun cancelledCollectionPanelDark() = captureCancelledPanel("dark", dark = true)

    @Test
    fun cancelledCollectionPanelAmoledLargeRtl() {
        captureCancelledPanel("amoled_large_rtl", dark = true, rtl = true, fontScale = 2f, amoled = true)
    }

    /** Shows pending messages, their controls and the summary of a send that ended with failures, in light. */
    @Test fun pendingCollectionLight() = capturePendingRows("light")

    /** Shows queued, failed and paused states on a dark transcript. */
    @Test fun pendingCollectionDark() = capturePendingRows("dark", dark = true)

    /** Keeps pending states and controls readable at doubled font scale in RTL. */
    @Test fun pendingCollectionAmoledLargeRtl() = capturePendingRows("amoled_large_rtl", dark = true, rtl = true)

    /**
     * Long German labels at doubled font scale wrap the row actions instead of squeezing Details out. The screen is
     * tall enough for every row, as the transcript scrolls and never runs out of height.
     */
    @Config(qualifiers = "de-rDE-w360dp-h1100dp-mdpi")
    @Test
    fun pendingCollectionGermanLarge() = capturePendingRows("de_large", fontScale = 2f)

    private fun render(
        dark: Boolean,
        rtl: Boolean,
        fontScale: Float,
        amoled: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, fontScale = fontScale, amoled = amoled) {
                val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalLayoutDirection provides direction, content = content)
            }
        }
    }

    /** Records the pending-row screenshots for one theme, direction and font scale. */
    private fun capturePendingRows(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = if (rtl) 2f else 1f,
    ) {
        val running = running()
        val blocked = blocked()
        val paused = paused()
        val rows =
            collectionTimeline(listOf(running, blocked, paused), emptyList()).pendingRows.filter {
                it.isHead || it.operation == blocked || it.operation == running && it.chunk.itemIds.size == 1
            }
        val actions = AttachmentCollectionPanelActions({}, {}, {}, {}, {}, {})
        render(dark, rtl, fontScale, amoled = rtl) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(12.dp),
            ) {
                rows.take(2).plus(rows.filter { it.operation != running }).forEach { row ->
                    if (row.isSummary) {
                        // The transcript closes a send with only failures left with this card, as its last row.
                        AttachmentCollectionProgress(row.operation, actions, Modifier.padding(vertical = 4.dp))
                    } else {
                        PendingCollectionTimelineRow(row, onDetails = {}, onRetry = {})
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val details = composeRule.onAllNodesWithTag("conversation.attachment.collection.details")
        repeat(details.fetchSemanticsNodes().size) { details[it].assertWidthIsAtLeast(48.dp) }
        // A screen too short for every row once left the summary without its actions, so both are asserted here.
        val summaryActionsTag = "conversation.attachment.collection.blocked.actions"
        val summaryActions = composeRule.onNodeWithTag(summaryActionsTag).onChildren()
        summaryActions.assertCountEquals(2)
        repeat(2) { summaryActions[it].assertIsDisplayed() }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment_collection_pending_$name.png")
    }

    private fun captureGrid(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        val media = List(40) { PendingMediaSlot("slot-$it", Uri.parse("content://shot/photo/$it")) }
        val documents = List(5) { Uri.parse("content://shot/doc/report-$it.pdf") }
        render(dark, rtl, fontScale) {
            MediaPreviewContent(
                mediaSlots = media,
                documentUris = documents,
                chatTitle = "Team",
                onClose = {},
                onSend = { _, onResult -> onResult(true) },
                onRemoveMediaAt = {},
                onRemoveDocumentAt = {},
                onAddPhotos = {},
                onAddDocuments = {},
                onCollectionChange = {},
            )
        }
        composeRule.onAllNodesWithTag("conversation.media.collection.cell").onFirst().performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment_collection_grid_$name.png")
    }

    private fun capturePanels(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        val actions = AttachmentCollectionPanelActions({}, {}, {}, {}, {}, {})
        render(dark, rtl, fontScale) {
            Box(Modifier.background(MaterialTheme.colorScheme.background)) {
                Column(Modifier.fillMaxWidth().padding(8.dp)) {
                    val pad = Modifier.padding(4.dp)
                    AttachmentCollectionProgress(running(), actions, pad, waitingForConnection = true)
                    AttachmentCollectionProgress(blocked(), actions, Modifier.padding(4.dp))
                    AttachmentCollectionProgress(paused(), actions, Modifier.padding(4.dp))
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment_collection_panels_$name.png")
    }

    private fun captureCancelledPanel(
        name: String,
        dark: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        amoled: Boolean = false,
    ) {
        val running = running()
        val journaled =
            running.copy(
                chunks =
                    running.chunks.map {
                        if (it.state == CollectionChunkState.UPLOADING) it.copy(clientToken = "pending") else it
                    },
            )
        val cancelled = journaled.cancelUnaccepted(0L).copy(paused = true)
        val actions = AttachmentCollectionPanelActions({}, {}, {}, {}, {}, {})
        render(dark, rtl, fontScale, amoled) {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(8.dp)) {
                AttachmentCollectionProgress(cancelled, actions, Modifier.padding(4.dp))
            }
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        composeRule.onNodeWithText(context.getString(R.string.attachment_collection_resume)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.discard)).assertDoesNotExist()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/attachment_collection_cancelled_panel_$name.png")
    }

    private fun running(): AttachmentCollectionOperation {
        var operation = operation("running")
        operation = operation.accepted(0).accepted(1)
        return operation.withChunkState(
            operation.chunks[2].id,
            CollectionChunkState.UPLOADING,
            CollectionItemState.UPLOADING,
            0L,
        )
    }

    /** A send that has nothing left to try: two files failed and every other message was sent. */
    private fun blocked(): AttachmentCollectionOperation {
        val operation = operation("blocked")
        val failed = setOf(operation.chunks.size - 3, operation.chunks.size - 1)
        return operation.chunks.indices.fold(operation) { current, index ->
            val chunk = current.chunks[index].id
            if (index in failed) {
                current.withChunkState(chunk, CollectionChunkState.FAILED, CollectionItemState.FAILED, 0L)
            } else {
                current.accepted(index)
            }
        }
    }

    /** A restored operation with one chunk sent and three items that can no longer be read. */
    private fun paused(): AttachmentCollectionOperation =
        operation("paused")
            .accepted(0)
            .copy(paused = true, unrecoverableItemIds = setOf("paused-12", "paused-13", "paused-30"))

    /** Marks chunk [index] accepted. */
    private fun AttachmentCollectionOperation.accepted(index: Int) =
        withChunkState(chunks[index].id, CollectionChunkState.ACCEPTED, CollectionItemState.PUBLISHED, 0L)

    private fun operation(id: String): AttachmentCollectionOperation {
        val planned =
            List(40) { index ->
                val kind = if (index < 36) CollectionItemKind.MEDIA else CollectionItemKind.DOCUMENT
                PlannedCollectionItem("$id-$index", kind, 1_000L)
            }
        return AttachmentCollectionOperation(
            id = id,
            accountRef = "account",
            groupIdHex = "group",
            items = planned.map { CollectionItem(it.id, "content://shot/${it.id}", it.kind) },
            chunks = planAttachmentChunks(id, planned),
            createdAtMs = 0L,
            updatedAtMs = 0L,
        )
    }
}
