package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarLayout
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private typealias DictationSession = ConversationDictationRecognitionSession

/** Verifies non-microphone composer toolbar buttons and Plus-menu pickers stay workable while dictation runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w420dp-h780dp-mdpi")
class ComposerDictationToolbarActionsTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var storedDraft = TextFieldValue()
    private var storedRevision = 0L
    private var agentClicks = 0
    private var galleryClicks = 0
    private var cameraClicks = 0

    @Before
    fun resetCounters() {
        composerImePaneHeightMemory.clear()
        storedDraft = TextFieldValue()
        storedRevision = 0L
        agentClicks = 0
        galleryClicks = 0
        cameraClicks = 0
    }

    @Test
    fun pinnedAgentAndGalleryWorkWhileDictationRunsAndCameraStaysDisabled() {
        val controller =
            renderDictating(
                listOf(ComposerShortcut.Agent, ComposerShortcut.Gallery, ComposerShortcut.Camera),
            )
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.attachment_camera)).assertIsNotEnabled()
            composeRule.onNodeWithTag(AGENT_BUTTON_TAG).assertIsEnabled().performClick()
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.attachment_photos_videos))
                .assertIsEnabled()
                .performClick()
            composeRule.waitForIdle()

            assertEquals(1, agentClicks)
            assertEquals(1, galleryClicks)
            assertEquals(0, cameraClicks)
            assertTrue(controller.isOwnedBy(ACCOUNT, CHAT))
            assertTrue(controller.completionControlsRequired)
        } finally {
            controller.cancel()
        }
    }

    @Test
    fun plusMenuOffersGalleryDuringDictationWhileOmittingCameraAndCustomize() {
        val controller = renderDictating(listOf(ComposerShortcut.More, ComposerShortcut.Emoji, ComposerShortcut.Paste))
        try {
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.attach_options))
                .assertIsEnabled()
                .performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("conversation.attachment.menu").assertIsDisplayed()
            composeRule.onNodeWithText(context.getString(R.string.attachment_camera)).assertDoesNotExist()
            composeRule.onNodeWithText(context.getString(R.string.composer_customize)).assertDoesNotExist()
            composeRule
                .onNodeWithText(context.getString(R.string.attachment_photos_videos))
                .assertIsDisplayed()
                .performClick()
            composeRule.waitForIdle()

            assertEquals(1, galleryClicks)
            assertEquals(0, cameraClicks)
            assertTrue(controller.isOwnedBy(ACCOUNT, CHAT))
            assertTrue(controller.completionControlsRequired)
        } finally {
            controller.cancel()
        }
    }

    private fun renderDictating(shortcuts: List<ComposerShortcut>): ConversationDictationController {
        saveToolbar(shortcuts)
        val controller = listeningController()
        val appState = emptyAppState()
        val agentSlot: ComposerAgentSlot = { modifier, enabled, canActivate ->
            FakeAgentSlot(modifier, enabled, canActivate) { agentClicks++ }
        }
        composeRule.setContent {
            val presentation = controller.completionRevision(ACCOUNT, CHAT)
            val ownerKey = composerDraftOwnerKey(ACCOUNT, CHAT)
            val text = rememberComposerTextState(ownerKey, storedDraft, presentation)
            WhiteNoiseTheme {
                Surface {
                    Box(Modifier.width(420.dp).height(780.dp), contentAlignment = Alignment.BottomCenter) {
                        ComposerBar(
                            appState = appState,
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> },
                            onCaptureFromCamera = { cameraClicks++ },
                            onPickFromGallery = { galleryClicks++ },
                            agentSelector = agentSlot,
                            initialDraft = storedDraft,
                            draftKey = ownerKey,
                            draftAccountRef = ACCOUNT,
                            draftGroupIdHex = CHAT,
                            dictationController = controller,
                            dictationAccountRef = ACCOUNT,
                            dictationGroupIdHex = CHAT,
                            textState = text,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        return controller
    }

    private fun saveToolbar(shortcuts: List<ComposerShortcut>) {
        context
            .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString(
                "composer_toolbar_v1",
                ComposerToolbarSettings(shortcuts, ComposerToolbarLayout.AlwaysExpanded).encode(),
            ).commit()
    }

    private fun listeningController(): ConversationDictationController {
        val platform = ListeningPlatform()
        val controller =
            ConversationDictationController(
                platform = platform,
                readDraft = { _, _ -> ConversationDictationDraftSnapshot(storedDraft, storedRevision) },
                writeDraft = { _, _, expected, value ->
                    if (expected != storedRevision) {
                        null
                    } else {
                        storedDraft = value
                        storedRevision += 1
                        storedRevision
                    }
                },
                providerDisclosureAccepted = { true },
                markProviderDisclosureAccepted = {},
                scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
            )
        assertTrue(controller.requestStart(ACCOUNT, CHAT, storedDraft))
        platform.listener.onReady()
        return controller
    }

    @Composable
    private fun FakeAgentSlot(
        modifier: Modifier,
        enabled: Boolean,
        canActivate: () -> Boolean,
        onActivated: () -> Unit,
    ) {
        IconButton(
            onClick = { if (canActivate()) onActivated() },
            enabled = enabled,
            modifier = modifier.testTag(AGENT_BUTTON_TAG),
        ) {}
    }

    private class ListeningPlatform : ConversationDictationPlatform {
        lateinit var listener: ConversationDictationRecognitionListener

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        override fun createSession(listener: ConversationDictationRecognitionListener): DictationSession {
            this.listener = listener
            return object : ConversationDictationRecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
        }
    }

    private companion object {
        const val ACCOUNT = "synthetic-account"
        const val CHAT = "synthetic-chat"
        const val AGENT_BUTTON_TAG = "test.dictation.agent.button"
    }
}
