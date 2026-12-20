package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.ChatRowLayout
import dev.ipf.whitenoise.android.ui.chats.ChatRowPreviewLine
import dev.ipf.whitenoise.android.ui.chats.chatRowDraftText
import dev.ipf.whitenoise.android.ui.chats.firstPickerMentionStart
import dev.ipf.whitenoise.android.ui.chats.pendingChatDraftMentionText
import dev.ipf.whitenoise.android.ui.chats.sanitizeTruncatedDraftMentionText
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Roborazzi baselines for chat-list draft mention previews (#5662): unresolved, warm-cached, and
 * truncated mention drafts render neutral `@…` or resolved names rather than raw `@npub1` keys.
 */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatRowDraftMentionScreenshotTest : ShotsComposeV2Test() {
    /** Verifies pending, warm-cached, and truncated draft mention rows in light mode. */
    @Test fun draftMentionPreviewLight() {
        render(ShotsLook.Light)
        capture("chat_row_draft_mention_light.png")
    }

    /** Verifies the same draft mention states against AMOLED black surfaces. */
    @Test fun draftMentionPreviewAmoled() {
        render(ShotsLook.Amoled)
        capture("chat_row_draft_mention_amoled.png")
    }

    /** Keeps draft mention previews legible at 2x font scale in an RTL layout. */
    @Test fun draftMentionPreviewLargeRtl() {
        render(ShotsLook.LargeRtl)
        capture("chat_row_draft_mention_large_rtl.png")
    }

    private fun render(look: ShotsLook) {
        val rawDraft = "Hey @$ALICE_NPUB ready for lunch?"
        val coldPreview = pendingChatDraftMentionText(rawDraft, firstPickerMentionStart(rawDraft)) { null }
        val warmPreview =
            pendingChatDraftMentionText(rawDraft, firstPickerMentionStart(rawDraft)) { npub ->
                if (npub == ALICE_NPUB) "Alice" else null
            }
        val truncatedPreview =
            sanitizeTruncatedDraftMentionText("Checking in with @npub1", textTruncated = true)
        composeRule.setScaledContent(look) {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(modifier = Modifier.fillMaxWidth().testTag(TAG)) {
                    DraftMentionRowFixture(title = "Unresolved draft mention", draftText = coldPreview)
                    DraftMentionRowFixture(title = "Cached draft mention", draftText = warmPreview)
                    DraftMentionRowFixture(title = "Truncated draft mention", draftText = truncatedPreview)
                }
            }
        }
    }

    private fun capture(fileName: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$fileName")
    }

    private companion object {
        const val TAG = "chat-row-draft-mentions"
        val ALICE_NPUB = "npub1" + "q".repeat(58)
    }
}

@Suppress("FunctionNaming")
@Composable
private fun DraftMentionRowFixture(
    title: String,
    draftText: String,
) {
    val draftPrefix = stringResource(R.string.chat_row_draft_prefix)
    val preview = AnnotatedString(chatRowDraftText(draftPrefix, draftText))
    ChatRowLayout(
        title = title,
        timestampAt = 0uL,
        rowHasUnread = false,
        selectionMode = false,
        selected = false,
        leadingContent = {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
            )
        },
        supportingContent = {
            ChatRowPreviewLine(
                preview = preview,
                fontStyle = FontStyle.Italic,
            )
        },
        supportingMetadata = null,
        modifier = Modifier.fillMaxWidth(),
    )
}
