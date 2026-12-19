package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.InvitationBadge
import dev.ipf.whitenoise.android.ui.common.UnreadCountBadge
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSelectionCheckbox
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ChatRowSelectionIndicatorCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val nowText by lazy { context.getString(R.string.relative_time_now) }
    private val invitedText by lazy { context.getString(R.string.invitation_pending) }
    private val mentionDescription by lazy { context.getString(R.string.chat_list_mention_badge) }
    private val selectDescription by lazy { context.getString(R.string.select) }
    private val selectedDescription by lazy { context.getString(R.string.selected) }

    /** Chat-row selection indicator renders the exact shared circular mark and changes appearance when selected. */
    @Test fun selectionIndicatorRendersSharedCircularMarkDistinctAcrossStates() {
        val selected = mutableStateOf(false)
        val showReference = mutableStateOf(false)
        composeRule.setContent {
            MaterialTheme {
                Box {
                    if (showReference.value) {
                        WhiteNoiseSelectionCheckbox(checked = selected.value, tag = REFERENCE_MARK_TAG)
                    } else {
                        ChatRowSelectionIndicator(selected = selected.value)
                    }
                }
            }
        }
        val rowUnchecked = capturePixels(CHAT_ROW_SELECTION_INDICATOR_TAG)
        showReference.value = true
        composeRule.waitForIdle()
        val refUnchecked = capturePixels(REFERENCE_MARK_TAG)
        assertArrayEquals(refUnchecked, rowUnchecked)

        selected.value = true
        showReference.value = false
        composeRule.waitForIdle()
        val rowChecked = capturePixels(CHAT_ROW_SELECTION_INDICATOR_TAG)
        showReference.value = true
        composeRule.waitForIdle()
        val refChecked = capturePixels(REFERENCE_MARK_TAG)
        assertArrayEquals(refChecked, rowChecked)
        assertFalse(rowUnchecked.contentEquals(rowChecked))
    }

    /** Captures the rendered ARGB pixels of the tagged decorative selection mark. */
    private fun capturePixels(tag: String): IntArray =
        composeRule
            .onNodeWithTag(tag, useUnmergedTree = true)
            .captureToImage()
            .toPixelMap()
            .buffer
            .copyOf()

    /** Selection belongs to the row; its decorative indicator must not duplicate timestamp or badge announcements. */
    @Test fun selectedAndUnselectedRowsKeepMetadataVisibleWithoutDuplicateAnnouncements() {
        val selectionMode = mutableStateOf(true)
        val selected = mutableStateOf(false)
        render(selectionMode, selected, unreadCount = 3uL)
        composeRule.onNode(hasClickAction()).assertIsNotSelected()
        assertSelectionMetadataVisible(unreadCount = 3uL)
        selected.value = true
        composeRule.onNode(hasClickAction()).assertIsSelected()
        assertSelectionMetadataVisible(unreadCount = 3uL)
        selected.value = false
        composeRule.onNode(hasClickAction()).assertIsNotSelected()
        assertSelectionMetadataVisible(unreadCount = 3uL)
    }

    /** Exiting selection retains current unread and mention metadata instead of replacing the row content. */
    @Test fun leavingSelectionModeKeepsUnreadTimestampAndBadge() {
        val selectionMode = mutableStateOf(true)
        val selected = mutableStateOf(false)
        render(selectionMode, selected, unreadCount = 3uL, unreadMention = true)
        assertSelectionMetadataVisible(unreadCount = 3uL, mentions = 1)
        selectionMode.value = false
        composeRule.onNodeWithText(nowText).assertExists()
        composeRule.onNodeWithText("3").assertExists()
        composeRule.onNodeWithContentDescription(mentionDescription).assertExists()
    }

    @Test fun selectionModePreservesInvitedTimestampAndBadge() {
        val selectionMode = mutableStateOf(false)
        val selected = mutableStateOf(false)
        render(selectionMode, selected, pendingConfirmation = true)
        composeRule.onNodeWithText(nowText).assertExists()
        composeRule.onNodeWithContentDescription(invitedText).assertExists()
        selectionMode.value = true
        composeRule.onNodeWithText(nowText).assertExists()
        composeRule.onNodeWithContentDescription(invitedText).assertExists()
        composeRule.onNode(hasClickAction()).assertIsNotSelected()
    }

    /** Read rows retain their timestamp while gaining the same selection owner as unread rows. */
    @Test fun selectionModePreservesTimestampForReadRows() {
        val selectionMode = mutableStateOf(false)
        val selected = mutableStateOf(false)
        render(selectionMode, selected)
        composeRule.onNodeWithText(nowText).assertExists()
        selectionMode.value = true
        composeRule.onNodeWithText(nowText).assertExists()
        composeRule.onNode(hasClickAction()).assertIsNotSelected()
    }

    /** Verifies visible metadata with no extra Select/Selected announcement on the decorative icon. */
    private fun assertSelectionMetadataVisible(
        unreadCount: ULong,
        mentions: Int = 0,
    ) {
        composeRule.onNodeWithText(nowText).assertExists()
        composeRule.onNodeWithText(unreadCount.toString()).assertExists()
        composeRule.onAllNodesWithContentDescription(mentionDescription).assertCountEquals(mentions)
        composeRule.onAllNodesWithContentDescription(selectDescription).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription(selectedDescription).assertCountEquals(0)
    }

    /** Composes the surface under test with the given fixture. */
    private fun render(
        selectionMode: MutableState<Boolean>,
        selected: MutableState<Boolean>,
        unreadCount: ULong = 0uL,
        pendingConfirmation: Boolean = false,
        unreadMention: Boolean = false,
    ) {
        val timestampAt = (System.currentTimeMillis() / 1_000L).toULong()
        composeRule.setContent {
            MaterialTheme {
                // ChatRowLayout now owns the native click/toggle semantics; no duplicate wrapper action.
                Box {
                    ChatRowLayout(
                        title = "Conversation",
                        selectionMode = selectionMode.value,
                        selected = selected.value,
                        timestampAt = timestampAt,
                        rowHasUnread = unreadCount > 0uL,
                        leadingContent = {
                            Box(Modifier.size(44.dp))
                        },
                        supportingContent = {
                            Text("Preview", maxLines = 1)
                        },
                        supportingMetadata =
                            when {
                                pendingConfirmation -> {
                                    {
                                        InvitationBadge()
                                    }
                                }
                                unreadCount > 0uL -> {
                                    {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (unreadMention) MentionBadge()
                                            UnreadCountBadge(unreadCount)
                                        }
                                    }
                                }
                                else -> null
                            },
                    )
                }
            }
        }
    }

    private companion object {
        const val REFERENCE_MARK_TAG = "reference-selection-mark"
    }
}
