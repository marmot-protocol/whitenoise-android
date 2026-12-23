package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import dev.ipf.whitenoise.android.state.ChatCreateOpenConversationTimingEvent
import dev.ipf.whitenoise.android.state.ChatCreateOpenConversationTimingState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatCreateOpenConversationTimingStage
import dev.ipf.whitenoise.android.state.markComposerReadyForPresentationTiming
import dev.ipf.whitenoise.android.state.reduceChatCreateOpenConversationTiming
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate

/** Records create-and-open stages and composer readiness in the transcript's composition. */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming")
internal fun ConversationCreateOpenTimingEffects(
    chatId: String,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    composerGate: ComposerGate,
) {
    val shownGate = controller.shownComposerGate(composerGate)
    var createOpenConversationTiming by remember(chatId) {
        mutableStateOf(ChatCreateOpenConversationTimingState())
    }

    LaunchedEffect(chatId) {
        if (!appState.hasActiveChatCreateOpenTiming()) return@LaunchedEffect
        withFrameNanos { }
        val stage =
            chatCreateOpenConversationTimingStage(
                createOpenConversationTiming,
                ChatCreateOpenConversationTimingEvent.ConversationFrameCommitted,
            )
        if (stage != null) {
            appState.markChatCreateOpenStage(stage)
            createOpenConversationTiming =
                reduceChatCreateOpenConversationTiming(
                    createOpenConversationTiming,
                    ChatCreateOpenConversationTimingEvent.ConversationFrameCommitted,
                )
        }
    }
    LaunchedEffect(chatId, shownGate, createOpenConversationTiming.frameReadyMarked) {
        if (!appState.hasActiveChatCreateOpenTiming()) return@LaunchedEffect
        if (shownGate != ComposerGate.COMPOSER) return@LaunchedEffect
        val stage =
            chatCreateOpenConversationTimingStage(
                createOpenConversationTiming,
                ChatCreateOpenConversationTimingEvent.ComposerReady,
            )
        if (stage != null) {
            appState.completeChatCreateOpenTiming(stage)
            createOpenConversationTiming =
                reduceChatCreateOpenConversationTiming(
                    createOpenConversationTiming,
                    ChatCreateOpenConversationTimingEvent.ComposerReady,
                )
        }
    }
    LaunchedEffect(controller, shownGate) {
        if (shownGate == ComposerGate.COMPOSER) {
            withFrameNanos { }
            controller.markComposerReadyForPresentationTiming()
        }
    }
}
