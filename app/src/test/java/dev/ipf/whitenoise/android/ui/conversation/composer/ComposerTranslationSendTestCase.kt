package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationSendRequest
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.translation.ComposerTranslationState
import dev.ipf.whitenoise.android.translation.TranslationEngine
import dev.ipf.whitenoise.android.translation.TranslationEngineIdentity
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.translation.TranslationTrust
import dev.ipf.whitenoise.android.ui.conversation.agent.ComposerAgentRecipientPreview
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Rule
import org.robolectric.Shadows.shadowOf
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** The real composer with a local translation engine, which records everything Send delivers into [sent]. */
abstract class ComposerTranslationSendTestCase {
    @get:Rule
    val composeRule = createComposeRule()

    internal val context: Context = ApplicationProvider.getApplicationContext()
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal val sent = mutableListOf<String>()

    /** Whether each entry of [sent] was marked to go out exactly as it is. */
    internal val sentExactly = mutableListOf<Boolean>()
    internal val edits = ConversationUnsavedEdits()
    internal val draftEditor = hasSetTextAction() and !hasTestTag(TRANSLATION)

    /** Stops any translation request the composer left running. */
    @After
    fun tearDown() {
        scope.cancel()
    }

    /** Types [text] over the finished translation of the draft. */
    internal fun editTranslation(
        translation: ComposerTranslationState,
        text: String,
    ) {
        awaitMain { translation.outgoingFor(DRAFT) == "de:Hello" }
        composeRule.onNodeWithTag(TRANSLATION).performTextReplacement(text)
        composeRule.waitForIdle()
    }

    /** Runs main-looper work and lets the composer apply state before checking [condition]. */
    internal fun awaitMain(condition: () -> Boolean) {
        repeat(MAX_FRAMES) {
            shadowOf(Looper.getMainLooper()).idle()
            composeRule.mainClock.advanceTimeByFrame()
            if (composeRule.runOnIdle(condition)) return
        }
        throw AssertionError("Condition still not satisfied after $MAX_FRAMES frames")
    }

    /** Opens translate mode into German with an engine that waits on [beforeResult] and then prefixes the target. */
    internal fun translateMode(
        initialTarget: String? = "de",
        beforeResult: suspend () -> Unit = {},
    ): ComposerTranslationState =
        ComposerTranslationState(
            scope = scope,
            engine = { engine(beforeResult) },
            ownerCurrent = { true },
            initialTarget = initialTarget,
            settleMillis = 0L,
            edits = edits,
            selectedProvider = TranslationPreferences(context)::provider,
        ).also { it.toggle() }

    /**
     * Renders the real composer with [translation] supplied and every send path recorded into [sent], with an optional
     * [agentRecipientPreview] and [agentModelGate].
     */
    internal fun render(
        translation: ComposerTranslationState,
        replyingTo: AppMessageRecordFfi? = null,
        attachments: Boolean = false,
        dictationController: ConversationDictationController? = null,
        textState: ComposerTextState = ComposerTextState(TextFieldValue(DRAFT), unsavedEdits = edits),
        voice: VoiceRecordingController? = null,
        agentRecipientPreview: (@Composable (String) -> ComposerAgentRecipientPreview?)? = null,
        agentModelGate: ComposerModelGate? = null,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme {
                Surface(Modifier.width(360.dp).testTag("composer.translation.afterDictation")) {
                    ComposerBar(
                        replyingTo = replyingTo,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { _, _ -> error("the prompt carries the send") },
                        onSendWithPresentation = { prompt, accepted ->
                            sent += prompt.text
                            sentExactly += prompt.exactText
                            accepted(null)
                        },
                        initialDraft = TextFieldValue(DRAFT),
                        hasPendingAttachments = attachments,
                        onSendAttachments = { text, done ->
                            sent += text.text
                            sentExactly += text.exactText
                            done(true)
                        },
                        dictationController = dictationController,
                        voiceRecordingController = voice,
                        dictationAccountRef = ACCOUNT,
                        dictationGroupIdHex = GROUP,
                        composerTranslation = translation,
                        agentRecipientPreview = agentRecipientPreview,
                        agentModelGate = agentModelGate,
                        textState = textState,
                    )
                }
            }
        }
    }

    /** A local engine that never touches the network. */
    private fun engine(beforeResult: suspend () -> Unit) =
        object : TranslationEngine {
            override val identity = TranslationEngineIdentity("local", "verified", 1)
            override val trust = TranslationTrust.LOCAL

            /** Waits on the test gate, then returns the target-prefixed text. */
            override suspend fun translate(
                text: String,
                source: String,
                target: String,
            ): String {
                beforeResult()
                return "$target:$text"
            }
        }

    /** A dictation controller that can start without a real recognizer. */
    internal fun dictationController(
        platform: TestDictationPlatform,
        editor: ComposerTextState,
        sendTranscript: suspend (ConversationDictationSendRequest) -> Boolean = { false },
    ) = ConversationDictationController(
        platform = platform,
        readDraft = { _, _ ->
            ConversationDictationDraftSnapshot(editor.valueState.value, editor.contentGeneration)
        },
        writeDraft = { _, _, revision, value ->
            if (revision != editor.contentGeneration) {
                null
            } else {
                editor.updateValue(value)
                editor.contentGeneration
            }
        },
        providerDisclosureAccepted = { true },
        markProviderDisclosureAccepted = {},
        targetValidationScope = scope,
        sendTranscriptIfOriginUnchanged = sendTranscript,
    )

    /** Grants permission and hands out a recognizer session that does nothing. */
    internal class TestDictationPlatform : ConversationDictationPlatform {
        lateinit var listener: ConversationDictationRecognitionListener
            private set

        override fun hasRecordAudioPermission() = true

        override fun recognitionAvailable() = true

        /** Returns a session whose controls are no-ops. */
        override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession {
            this.listener = listener
            return object : RecognitionSession {
                /** Starts nothing. */
                override fun start() = Unit

                /** Stops nothing. */
                override fun stop() = Unit

                /** Cancels nothing. */
                override fun cancel() = Unit

                /** Releases nothing. */
                override fun destroy() = Unit
            }
        }
    }

    internal companion object {
        const val DRAFT = "Hello"
        const val EDITED = "Moin, @npub1abc "
        const val TRANSLATION = "composer.translation.text"
        const val ACCOUNT = "account"
        const val GROUP = "group"
        const val REPLY_MESSAGE_ID = "reply-message"
        const val MAX_FRAMES = 60
    }
}
