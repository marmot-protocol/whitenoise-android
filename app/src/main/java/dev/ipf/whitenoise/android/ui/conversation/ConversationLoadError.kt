package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.ui.common.ErrorContent
import dev.ipf.whitenoise.android.ui.common.InlineErrorBanner
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement
import kotlinx.coroutines.launch

/** Renders the shared retryable conversation-load error surface. */
@Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
@Composable
internal fun ConversationLoadErrorContent(
    error: ErrorPresentation,
    onRetry: () -> Unit,
) {
    ErrorContent(
        title = stringResource(R.string.couldnt_load_conversation),
        error = error,
        onRetry = onRetry,
    )
}

/** Inserts an inline load error only at the failing timeline edge. */
internal fun LazyListScope.conversationLoadErrorItem(
    key: String,
    transcript: ConversationTranscriptInputs,
    targetEdge: ConversationLoadFailureEdge,
    modifier: Modifier = Modifier,
) {
    val controller = transcript.controller
    val error = controller.error ?: return
    val placement = transcript.search.loadFailurePlacement
    if (placement != LoadFailurePlacement.Inline || controller.errorEdge != targetEdge) return
    val scope = transcript.scope
    val navigationState = transcript.search.navigationState
    item(key = key, contentType = ConversationTimelineContentType.LoadError) {
        InlineErrorBanner(
            error = error,
            onRetry = {
                scope.launch {
                    controller.retryLoadFailure()
                    navigationState.focusTargetRetry.retry(loadFailurePresent = controller.error != null)
                }
            },
            modifier = modifier,
        )
    }
}
