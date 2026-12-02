package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationLoadFailureEdge
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.ui.common.ErrorContent
import dev.ipf.whitenoise.android.ui.common.InlineErrorBanner
import dev.ipf.whitenoise.android.ui.common.LoadFailurePlacement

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
    error: ErrorPresentation?,
    placement: LoadFailurePlacement,
    errorEdge: ConversationLoadFailureEdge,
    targetEdge: ConversationLoadFailureEdge,
    onRetry: () -> Unit,
) {
    if (error == null || placement != LoadFailurePlacement.Inline || errorEdge != targetEdge) return
    item(key = key, contentType = ConversationTimelineContentType.LoadError) {
        InlineErrorBanner(
            error = error,
            onRetry = onRetry,
        )
    }
}
