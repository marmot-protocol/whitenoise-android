package dev.ipf.whitenoise.android.ui.conversation.media

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentFilesIn
import dev.ipf.whitenoise.android.ui.conversation.agent.AgentAttachmentLimit
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class AgentAttachmentNoticeScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** The notice shows for a staged document, leaves Send enabled and clears once only an image remains. */

    @Test
    fun aDocumentWarningStillAllowsSendAndClearsWhenOnlyAnImageRemains() {
        val pdf = Uri.parse("file:///private/notes.pdf")
        val photo = Uri.parse("file:///private/screenshot.png")
        val prepared =
            mapOf(
                pdf to ComposerDocumentReaderTest.prepared("application/pdf", "notes.pdf"),
                photo to ComposerDocumentReaderTest.prepared("image/png", "screenshot.png"),
            )
        var staged by mutableStateOf(listOf(pdf))
        var sentCaption: String? = null
        composeRule.setThemed {
            Surface(Modifier.width(360.dp).testTag("agent.attachment.composer")) {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> error("Expected attachment send") },
                    initialDraft = TextFieldValue("Meeting notes"),
                    hasPendingAttachments = staged.isNotEmpty(),
                    attachmentContent = {
                        ComposerAttachmentShelf(
                            mediaSlots = emptyList(),
                            documentUris = staged,
                            prepared = emptyMap(),
                            preparedDocuments = prepared,
                            agentLimits = listOf(AgentAttachmentLimit("Codex", AgentFilesIn.Images)),
                            onPreview = {},
                            onRemoveMedia = {},
                            onRemoveDocument = { index -> staged = staged.filterIndexed { i, _ -> i != index } },
                        )
                    },
                    onSendAttachments = { caption, onResult ->
                        sentCaption = caption.text
                        onResult(true)
                    },
                )
            }
        }
        composeRule.onNodeWithText("Codex can't read this file").assertIsDisplayed()
        composeRule
            .onNodeWithTag("agent.attachment.composer")
            .captureRoboImage("src/test/snapshots/agent_attachment_notice_light.png")
        composeRule.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        assertEquals("Meeting notes", sentCaption)

        composeRule.runOnIdle { staged = listOf(pdf, photo) }
        composeRule.onNodeWithText("Codex can't read all these files").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove attachment: notes.pdf").performClick()
        composeRule.onNodeWithTag("conversation.attachments.agent_notice").assertDoesNotExist()
    }

    /** A video picked through the media picker warns for an images-only agent. */

    @Test
    fun videoFromTheMediaPickerWarnsForAnImagesOnlyAgent() {
        val uri = Uri.parse("file:///private/clip.mp4")
        composeRule.setThemed {
            AgentAttachmentNotice(
                limits = listOf(AgentAttachmentLimit("Codex", AgentFilesIn.Images)),
                items = listOf(StagedPreviewItem.Media(PendingMediaSlot("video", uri))),
                metadata = mapOf(uri to LocalPreviewMetadata(isVideo = true, displayName = null)),
                preparedDocuments = emptyMap(),
            )
        }
        composeRule.onNodeWithText("Codex can't read this file").assertIsDisplayed()
    }

    /** A restored video still warns after the picker URI loses its MIME metadata. */
    @Test
    fun restoredVideoWarnsWithoutPickerMetadata() {
        val slot = PendingMediaSlot("restored-video", Uri.parse("content://expired-picker/clip"))
        composeRule.setThemed {
            ComposerAttachmentShelf(
                mediaSlots = listOf(slot),
                documentUris = emptyList(),
                prepared = emptyMap(),
                preparedMedia = mapOf(slot.id to ComposerDocumentReaderTest.prepared("video/mp4", "clip.mp4")),
                agentLimits = listOf(AgentAttachmentLimit("Codex", AgentFilesIn.Images)),
                onPreview = {},
                onRemoveMedia = {},
                onRemoveDocument = {},
            )
        }
        composeRule.onNodeWithText("Codex can't read this file").assertIsDisplayed()
        composeRule.onNodeWithTag("conversation.composer.attachment.0").assertContentDescriptionEquals("Video")
        composeRule.onNodeWithText("Video").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Remove attachment: Video").assertIsDisplayed()
    }

    /** A long agent name wraps at large text in AMOLED right-to-left. */

    @Test
    fun longAgentNameWrapsAtLargeTextInAmoledRtl() {
        val document = Uri.parse("file:///private/notes.txt")
        val prepared = ComposerDocumentReaderTest.prepared("text/plain", "notes.txt")
        composeRule.setThemed(darkTheme = true, amoled = true) {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 2f),
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                Surface(Modifier.width(280.dp)) {
                    Box(Modifier.testTag("agent.attachment.shelf")) {
                        ComposerAttachmentShelf(
                            mediaSlots = emptyList(),
                            documentUris = listOf(document, document),
                            prepared = emptyMap(),
                            preparedDocuments = mapOf(document to prepared),
                            agentLimits =
                                listOf(AgentAttachmentLimit("Claude Code on the workstation", AgentFilesIn.None)),
                            onPreview = {},
                            onRemoveMedia = {},
                            onRemoveDocument = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithText("Claude Code on the workstation can't read all these files").assertIsDisplayed()
        composeRule
            .onNodeWithTag("agent.attachment.shelf")
            .captureRoboImage("src/test/snapshots/agent_attachment_notice_amoled_large_rtl.png")
    }
}
