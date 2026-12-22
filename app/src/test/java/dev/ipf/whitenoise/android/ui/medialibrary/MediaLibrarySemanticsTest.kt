package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Uses the real pager and production entry/footer to traverse history without opening a chat timeline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MediaLibrarySemanticsTest {
    @get:Rule val composeRule = createComposeRule()

    /** The zero-recent-content entry opens bounded discovery, and Retry resumes its exact continuation. */
    @Test fun olderAttachmentAccessibleWithoutScrollingChat() {
        val source = GroupAttachmentFixture(listOf(historyEntry(240), historyEntry(1)), size = 1)
        val pager = GroupAttachmentPager(source)
        composeRule.setUiOtherContent {
            var opened by remember { mutableStateOf(false) }
            val scope = rememberCoroutineScope()
            if (!opened) {
                Column {
                    SharedContentCategories(emptySharedMediaTiles(), setOf(AttachmentCategoryFfi.FILE), {
                        opened = true
                        scope.launch { pager.refresh() }
                    })
                }
            } else {
                Column {
                    pager.state.entries.forEach { androidx.compose.material3.Text(it.messageIdHex) }
                    AttachmentLibraryFooter(pager.state) { scope.launch { pager.loadMore() } }
                }
            }
        }
        composeRule
            .onNodeWithTag("shared.category.Documents")
            .assertIsDisplayed()
            .assertHasClickAction()
            .performClick()
        composeRule.onNodeWithText("message-240").assertIsDisplayed()
        source.failNext = true
        composeRule.onNodeWithTag("shared.history.more").performClick()
        composeRule.onNodeWithTag("shared.history.retry").assertHasClickAction().performClick()
        composeRule.onNodeWithText("message-1").assertIsDisplayed()
        composeRule.onNodeWithText("End of local attachment history").assertIsDisplayed()
        composeRule.onNodeWithTag("shared.history.more").assertDoesNotExist()
        assertEquals(3, source.calls)
        pager.close()
    }

    /** A slow append keeps the old tiles; a destructive replacement hides those tiles before projection finishes. */
    @Test fun tilesStayVisibleDuringAppendAndDisappearOnInvalidation() {
        val first = historyEntry(3)
        val next = historyEntry(2)
        val replacement = historyEntry(1)
        var state by mutableStateOf(GroupAttachmentState(entries = listOf(first), loading = false, initialized = true))
        val releaseAppend = CompletableDeferred<Unit>()
        val releaseReplacement = CompletableDeferred<Unit>()
        val appendStarted = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        composeRule.setUiOtherContent {
            val tiles by rememberGroupAttachmentTiles(state, null) { entries, accountId ->
                when (entries.lastOrNull()) {
                    next -> {
                        appendStarted.complete(Unit)
                        releaseAppend.await()
                    }
                    replacement -> {
                        replacementStarted.complete(Unit)
                        releaseReplacement.await()
                    }
                }
                attachmentLibraryTiles(entries, accountId)
            }
            SharedContentScaffold(SharedContentCategory.Media, SharedVisualFilter.All, {}, {}, tiles.isLoading) {
                Column { tiles.visuals.forEach { Text(it.messageIdHex) } }
            }
        }
        composeRule.onNodeWithText(first.messageIdHex).assertIsDisplayed()
        publish { state = state.copy(entries = listOf(first, next)) }
        composeRule.waitUntil(5_000) { appendStarted.isCompleted }
        composeRule.onNodeWithText(first.messageIdHex).assertIsDisplayed()
        composeRule.onNodeWithText(next.messageIdHex).assertDoesNotExist()
        composeRule.runOnIdle { releaseAppend.complete(Unit) }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(next.messageIdHex).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(next.messageIdHex).assertIsDisplayed()

        publish { state = state.copy(entries = listOf(replacement), projectionGeneration = 1) }
        composeRule.waitUntil(5_000) { replacementStarted.isCompleted }
        composeRule.onNodeWithText(first.messageIdHex).assertDoesNotExist()
        composeRule.onNodeWithText(next.messageIdHex).assertDoesNotExist()
        composeRule.runOnIdle { releaseReplacement.complete(Unit) }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(replacement.messageIdHex).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(replacement.messageIdHex).assertIsDisplayed()
    }

    private fun publish(change: () -> Unit) {
        composeRule.runOnIdle {
            change()
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.waitForIdle()
    }
}
