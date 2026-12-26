package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.translation.LocalConversationTranslation
import dev.ipf.whitenoise.android.translation.LocalTranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.translationTestSession
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.LocalVoiceTranscription
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import dev.ipf.whitenoise.android.ui.conversation.media.voicePlaybackKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme

/** Shows one real message bubble with everything its menu can offer, and keeps the menu's state as the chat does. */
abstract class MessageMenuTestHost : MessageBubbleV2ControllerScreenshotTest() {
    internal val transcripts =
        VoiceTranscriptionScope(appState.receivedVoiceTranscripts, ACCOUNT_REF, automatic = false, GROUP_ID)
    private val keptMessages = KeptMessagesController()

    /** Whether the chat counts the menu of the bubble as open. */
    protected var menuOpen by mutableStateOf(false)

    /** How often the menu went from closed to open. */
    protected var menuOpenings = 0
        private set

    private lateinit var labels: Map<MessageActionKind, String>

    /** A received message with [recordings] voice attachments and no caption. */
    protected fun voiceNote(recordings: Int = 1): TimelineMessage =
        fileTimelineMessage(
            index = 1,
            fileName = "",
            attachments = List(recordings) { "voice-$it.ogg" to "audio/ogg" },
        )

    /** Shows the production bubble of [item], with read aloud ready and the translation notice accepted. */
    protected fun showBubble(item: TimelineMessage) {
        appState.forceUsableTtsResolutionForTests()
        appState.ttsController.attachEngine(FakeSessionEngine())
        val preferences = TranslationPreferences(context).apply { acceptProviderNotice() }
        composeRule.setContent {
            labels = MessageActionKind.entries.associateWith { messageActionLabel(it) }
            val scope = rememberCoroutineScope()
            val session = remember { translationTestSession(scope) { "EN:$it" } }
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalVoiceTranscription provides transcripts,
                    LocalConversationTranslation provides session,
                    LocalTranslationPreferences provides preferences,
                    LocalKeptMessages provides keptMessages,
                ) {
                    Surface(Modifier.fillMaxWidth()) {
                        ConversationMsgMediaFixtures
                            .MsgMediaBubble(
                                item = item,
                                controller = controller,
                                appState = appState,
                                isActionMenuOpen = menuOpen,
                                onActionMenuOpenChange = ::changeMenu,
                                collapseLongMessages = false,
                            ).Content()
                    }
                }
            }
        }
    }

    /** Taps the action labelled for [kind] in the open menu, or Delete when it is null. */
    internal fun choose(
        kind: MessageActionKind?,
        delete: String = "",
    ) {
        composeRule.messageAction(kind?.let(labels::getValue) ?: delete).performScrollTo().performClick()
        composeRule.waitForIdle()
    }

    /** Recognition of one recording of [item] ends with [result]. */
    internal fun finishRecognition(
        item: TimelineMessage,
        recording: Int,
        result: AudioTranscriptUi,
    ) {
        val key = voicePlaybackKey(item.record.messageIdHex, recording, 1uL)
        composeRule.runOnIdle { transcripts.storeResult(key, result) }
    }

    /** A finished transcript that reads [text]. */
    internal fun transcript(text: String) = AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, text)

    /** Follows the bubble's own requests to open or close its menu. */
    private fun changeMenu(open: Boolean) {
        if (open && !menuOpen) menuOpenings++
        menuOpen = open
    }
}
