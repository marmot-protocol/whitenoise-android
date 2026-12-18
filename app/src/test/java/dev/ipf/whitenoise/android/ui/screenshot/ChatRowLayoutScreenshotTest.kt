package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.ui.chats.ChatRowLayout
import dev.ipf.whitenoise.android.ui.chats.ChatRowSupportingMetadata
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatRowLayoutScreenshotTest : ShotsComposeV2Test() {
    /** Keeps ordinary, unread, invitation, search, draft, and selection rows legible in light mode. */
    @Test fun chatRowStatesLight() {
        render(ShotsLook.Light)
        capture("chat_row_layout_states_light.png")
    }

    /** Checks the same row states against AMOLED black and its high-contrast text. */
    @Test fun chatRowStatesAmoled() {
        render(ShotsLook.Amoled)
        capture("chat_row_layout_states_amoled.png")
    }

    /** Captures the short private DM label in a normal light chat row. */
    @Test fun privateNicknameLight() {
        renderPrivateNickname(ShotsLook.Light)
        capture("chat_row_private_nickname_light.png")
    }

    /** Keeps the short nickname legible at large text size in an RTL layout. */
    @Test fun privateNicknameLargeRtl() {
        renderPrivateNickname(ShotsLook.LargeRtl)
        capture("chat_row_private_nickname_large_rtl.png")
    }

    private fun renderPrivateNickname(look: ShotsLook) {
        composeRule.setScaledContent(look) {
            Surface(color = MaterialTheme.colorScheme.background) {
                Box(Modifier.fillMaxWidth().testTag(TAG)) {
                    ChatRowFixture(title = "Hermes", preview = "Private nickname for this direct chat")
                }
            }
        }
    }

    private fun render(look: ShotsLook) {
        composeRule.setThemedContent(look) {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.fillMaxWidth().testTag(TAG)) {
                    ChatRowFixture(
                        title = "Ordinary conversation with a long title",
                        preview = "Preview reaches the trailing edge beneath the timestamp",
                    )
                    ChatRowFixture(
                        title = "Unread conversation",
                        preview = "Unread preview reserves only the badge width",
                        unread = true,
                        unreadCount = 3uL,
                    )
                    ChatRowFixture(
                        title = "Marked unread",
                        preview = "Manual unread shows a dot instead of a zero badge",
                        manualUnread = true,
                    )
                    ChatRowFixture(title = "Invited group", preview = "Invitation", invited = true)
                    ChatRowFixture(
                        title = "Search result",
                        preview = "Matched message snippet from the conversation",
                    )
                    ChatRowFixture(
                        title = "Draft conversation",
                        preview = "Draft: unfinished message",
                        draft = true,
                    )
                    ChatRowFixture(
                        title = "Selected conversation",
                        preview = "Normal metadata remains visible",
                        selectionMode = true,
                        selected = true,
                    )
                    ChatRowFixture(
                        title = "Unselected conversation",
                        preview = "Normal metadata remains visible",
                        selectionMode = true,
                    )
                }
            }
        }
    }

    private fun capture(fileName: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$fileName")
    }

    private companion object {
        const val TAG = "chat-row-layout-states"
    }
}

@Composable
private fun ChatRowFixture(
    title: String,
    preview: String,
    unread: Boolean = false,
    unreadCount: ULong = 3uL,
    manualUnread: Boolean = false,
    invited: Boolean = false,
    draft: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
) {
    val timestampAt = remember { (System.currentTimeMillis() / 1_000L).toULong() }
    val rowHasUnread = unread || manualUnread
    val rowUnreadCount =
        when {
            manualUnread -> 0uL
            unread -> unreadCount
            else -> 0uL
        }
    Box {
        ChatRowLayout(
            title = title,
            timestampAt = timestampAt,
            rowHasUnread = rowHasUnread,
            selectionMode = selectionMode,
            selected = selected,
            leadingContent = {
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                )
            },
            supportingContent = {
                Text(
                    text = preview,
                    maxLines = 1,
                    fontStyle = if (draft) FontStyle.Italic else FontStyle.Normal,
                )
            },
            supportingMetadata =
                if (invited || rowHasUnread) {
                    {
                        ChatRowSupportingMetadata(
                            pendingConfirmation = invited,
                            rowHasUnread = rowHasUnread,
                            rowUnreadCount = rowUnreadCount,
                            unreadMention = unread,
                            actionColors = null,
                            pinned = false,
                        )
                    }
                } else {
                    null
                },
            modifier = Modifier.fillMaxWidth(),
        )
        if (selected) {
            Box(
                Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
            )
        }
    }
}
