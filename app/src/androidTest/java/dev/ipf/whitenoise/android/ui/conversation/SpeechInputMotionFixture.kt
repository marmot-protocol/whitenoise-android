@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.common.accountActionColors
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerPill
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationCompactActions
import dev.ipf.whitenoise.android.ui.conversation.composer.ConversationDictationPersistentControl
import dev.ipf.whitenoise.android.ui.conversation.composer.DictationControlFacts
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceRecordingReview
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceReviewClip
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceReviewComposerContent
import dev.ipf.whitenoise.android.ui.conversation.composer.VoiceReviewPlayback
import dev.ipf.whitenoise.android.ui.conversation.composer.compactActionsWidth
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationClearance
import java.io.File

/** Exercises the captured review owner without opening a microphone, native player or attachment queue. */
internal class SpeechInputMotionFixture {
    lateinit var review: VoiceRecordingReview
        private set
    lateinit var completeSend: (Boolean) -> Unit
        private set
    var samples by mutableStateOf<FloatArray?>(null)
    var position by mutableIntStateOf(0)
        private set
    var playing by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set

    /** The encrypted suffix makes a missing synthetic file fail before media-service admission. */
    fun offer() {
        val file = File("/dev/null/voice-motion.enc")
        check(!file.exists() && review.offer(file, 2_000L))
    }

    /** Hosts the full composer including the retained outgoing review slot. */
    @Composable
    fun Review() {
        val scope = rememberCoroutineScope()
        val owner =
            remember {
                VoiceRecordingReview(
                    scope = scope,
                    ownerIsCurrent = { true },
                    send = { _, duration, owns, accepted ->
                        check(duration == 2_000L && owns())
                        completeSend = accepted
                    },
                    playback = SilentPlayback,
                    deleteFile = { true },
                ).also { review = it }
            }
        DisposableEffect(owner) { onDispose { owner.release() } }
        ComposerBar(
            replyingTo = null,
            messageTextCopy = MessageTextCopy.Default,
            onCancelReply = {},
            onSend = { _, _ -> error("Expected voice dispatch") },
            voiceReview = owner,
            modifier = Modifier.testTag("speech-composer"),
        )
    }

    /** Drive the waveform separately because the production review observes the app-wide player. */
    @Composable
    fun Preview() {
        LaunchedEffect(playing) {
            if (playing) {
                val start = withFrameMillis { it } - position
                while (position < PREVIEW_MS) {
                    position = withFrameMillis { (it - start).toInt().coerceAtMost(PREVIEW_MS) }
                }
                playing = false
            }
        }
        SpeechPill(
            voice = { settled ->
                VoiceReviewComposerContent(
                    durationMs = PREVIEW_MS.toLong(),
                    positionMs = position,
                    playing = playing,
                    waveform = samples,
                    onPlay = { playing = !playing },
                    onDiscard = {},
                    onRecordAgain = {},
                    onSend = {
                        playing = false
                        sending = true
                    },
                    sending = sending,
                    settledAvailableHeight = settled,
                )
            },
        )
    }

    private object SilentPlayback : VoiceReviewPlayback {
        override suspend fun play(clip: VoiceReviewClip): Boolean = error("Use the local preview")

        override fun pause(key: String) = Unit

        override fun stop(key: String) = Unit

        override fun isPlaying(key: String) = false
    }

    private companion object {
        const val PREVIEW_MS = 15_000
    }
}

/** Synthetic provider states bypass the platform recognizer and process-wide diagnostic session. */
internal class DictationMotionFixture {
    private val target =
        ConversationDictationTarget("account", "group", TextFieldValue(), 0L, ConversationDictationMode.InApp)
    private val controller =
        ConversationDictationController(
            platform =
                object : ConversationDictationPlatform {
                    override fun hasRecordAudioPermission() = false

                    override fun recognitionAvailable() = false

                    override fun createSession(listener: ConversationDictationRecognitionListener) = error("No capture")
                },
            readDraft = { _, _ -> error("No draft reads") },
            writeDraft = { _, _, _, _ -> error("No draft writes") },
        )
    var state by mutableStateOf<ConversationDictationState>(ConversationDictationState.Starting(1L, target))
    var facts by mutableStateOf(DictationControlFacts(true, false, true, null, false))
    var narrow by mutableStateOf(false)
    lateinit var reveal: ConversationFloatingCapsuleReveal
        private set

    /** Ready or a new segment after the recognizer detected a pause. */
    fun listen() {
        state = ConversationDictationState.Listening(1L, target, SystemClock.elapsedRealtime())
    }

    /** A speech boundary retains capture. An explicit Paste closes capture and shows progress. */
    fun process(finish: Boolean) {
        state = ConversationDictationState.Processing(1L, target)
        if (finish) {
            facts =
                facts.copy(
                    captureInProgress = false,
                    processingDeliveryMode = ConversationDictationDeliveryMode.PasteIntoDraft,
                )
        }
    }

    /** Keep one composer pill and the same horizontal scroll state across the width changes. */
    @Composable
    fun Composer() {
        val width = state.compactActionsWidth(facts.reservesLeadingSlot)
        SpeechPill(
            width = width,
            dictation =
                if (state == ConversationDictationState.Idle) {
                    null
                } else {
                    {
                        ConversationDictationCompactActions(
                            state,
                            controller,
                            modifier = Modifier.widthIn(max = if (narrow) 112.dp else width),
                            facts = facts,
                        )
                    }
                },
        )
    }

    /** Use the real reversed-list clearance connection, with the capsule floating above the newest row. */
    @Composable
    fun Floating() {
        val visible = state != ConversationDictationState.Idle
        val list = rememberLazyListState()
        CompositionLocalProvider(LocalFloatingDictationClearance provides if (visible) 80.dp else 0.dp) {
            reveal = rememberConversationFloatingCapsuleReveal(list)
            Box(Modifier.fillMaxSize()) {
                LazyColumn(
                    state = list,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize().floatingCapsuleReveal(reveal, 0.dp),
                ) {
                    items(32) { index ->
                        Text("Field notes · ${32 - index}", Modifier.fillMaxWidth().padding(20.dp))
                    }
                }
                if (visible) {
                    ConversationDictationPersistentControl(
                        state,
                        controller,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                        facts = facts,
                    )
                }
            }
        }
    }
}

/** Host the same slots used in ComposerBar while keeping ownership local to each test. */
@Composable
private fun SpeechPill(
    width: Dp = 0.dp,
    dictation: (@Composable RowScope.() -> Unit)? = null,
    voice: (@Composable (Dp) -> Unit)? = null,
) {
    ComposerPill(
        textFieldValue = TextFieldValue(),
        composerFocus = remember { FocusRequester() },
        emojiPickerOpen = false,
        onValueChange = {},
        onEmojiPickerToggle = {},
        onAttachmentsToggle = {},
        attachmentSheetOpen = false,
        onPickFromGallery = null,
        onPickDocument = null,
        actionColors = accountActionColors(appState = null),
        dictationControls = dictation,
        dictationControlsWidth = width,
        voiceReviewContent = voice,
        inputContentVisible = voice == null,
        inputFocusEnabled = false,
        modifier = Modifier.fillMaxWidth().padding(12.dp).testTag("speech-composer"),
    )
}
