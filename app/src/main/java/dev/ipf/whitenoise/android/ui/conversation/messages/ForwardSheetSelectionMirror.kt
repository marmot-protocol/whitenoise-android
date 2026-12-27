package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/**
 * Holds the open picker's latest titles and selection so payload reductions re-persist under the same request id
 * (#6383).
 */
internal class ForwardSheetSelectionMirror {
    var titles: Map<String, String> = emptyMap()
    var selection by mutableStateOf<Pair<String?, List<String>>?>(null)
    var lastPersistedPayloads: List<ForwardMessagePayload>? = null
    internal var persistCurrent: (String?, List<String>) -> Unit = { _, _ -> }

    /** Records the latest picker state and persists it immediately for the current payloads. */
    fun record(
        destinationAccountRef: String?,
        selectedGroupIds: List<String>,
        titles: Map<String, String>,
    ) {
        this.titles = titles
        selection = destinationAccountRef to selectedGroupIds
        persistCurrent(destinationAccountRef, selectedGroupIds)
    }
}

/** Remembers a [ForwardSheetSelectionMirror] for [requestId] and re-persists whenever [payloads] shrinks (#6383). */
@Composable
@Suppress("LongParameterList")
internal fun rememberForwardSheetSelectionMirror(
    appState: WhiteNoiseAppState,
    requestId: String,
    sourceAccountRef: String?,
    originGroupIdHex: String,
    payloads: List<ForwardMessagePayload>,
    restored: Boolean,
): ForwardSheetSelectionMirror {
    val mirror = remember(requestId) { ForwardSheetSelectionMirror() }
    mirror.persistCurrent = { destinationAccountRef, selectedGroupIds ->
        mirror.lastPersistedPayloads = payloads
        persistForwardSheetState(
            appState,
            requestId,
            sourceAccountRef,
            originGroupIdHex,
            payloads,
            destinationAccountRef,
            selectedGroupIds,
            restored,
        )
    }
    LaunchedEffect(requestId, sourceAccountRef, originGroupIdHex, payloads, mirror.selection, restored) {
        val (destinationAccountRef, selectedGroupIds) = mirror.selection ?: return@LaunchedEffect
        if (mirror.lastPersistedPayloads == payloads) return@LaunchedEffect
        mirror.persistCurrent(destinationAccountRef, selectedGroupIds)
    }
    return mirror
}
