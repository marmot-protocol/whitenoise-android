package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ProductObservation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.recordProductObservation

/** Records a conversation product observation per controller, chat and runtime. */
@Composable
@Suppress("FunctionNaming")
internal fun ConversationProductObservationEffect(
    controller: ConversationController,
    chatId: String,
    appState: WhiteNoiseAppState,
    notificationOpenRequestId: Long,
) {
    LaunchedEffect(controller, chatId, appState.runtimeGeneration, notificationOpenRequestId) {
        appState.recordProductObservation(ProductObservation.CONVERSATION)
    }
}
