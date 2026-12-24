package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import dev.ipf.whitenoise.android.share.ShareRequest
import dev.ipf.whitenoise.android.state.WarmResumeRenderedSurface
import dev.ipf.whitenoise.android.ui.common.StartupLoadingScreen
import dev.ipf.whitenoise.android.ui.common.WarmResumeUsefulSurface
import kotlinx.coroutines.flow.first

/** Whether the chat list leaves its rows out of this frame, see [ChatListFirstFrame]. */
internal val LocalChatListRowsHeld = staticCompositionLocalOf<() -> Boolean> { { false } }

/** What the composed shell shows: a waiting share or notification first, then the open conversation or the list. */
internal fun MainShellStateHolder.shownSurface(
    sharePicker: ShareRequest?,
    inboundRoutePending: Boolean,
): WarmResumeRenderedSurface =
    when {
        sharePicker != null -> WarmResumeRenderedSurface.SharePicker
        inboundRoutePending -> WarmResumeRenderedSurface.InboundRoute
        selectedChat.value != null -> WarmResumeRenderedSurface.Conversation
        else -> WarmResumeRenderedSurface.ChatList
    }

/**
 * Spreads the change from the startup loading screen to the chat list over two frames, because building all of it in
 * one froze the screen (#5988). The first frame builds the shell without its chat rows, under the loading screen. The
 * second adds the rows and takes the loading screen away, so bars and rows still appear together.
 */
@Stable
internal class ChatListFirstFrame {
    private var loadingShown = false
    private var latestHold: State<Boolean>? = null

    /** The startup loading screen, kept as one instance so that its indicator goes on turning above the shell. */
    val loading: @Composable () -> Unit =
        movableContentOf {
            StartupLoadingScreen()
            DisposableEffect(Unit) {
                loadingShown = true
                onDispose { loadingShown = false }
            }
        }

    /**
     * True for the shell's first frame, if the shell replaces [loading] and opens on the chat list. Every other way
     * into the shell, such as a notification, a share, a restored Settings screen or App Lock, is never held.
     */
    @Composable
    fun rememberRowsHeld(
        surface: WarmResumeRenderedSurface,
        stateHolder: MainShellStateHolder,
    ): () -> Boolean {
        val held =
            remember(this) {
                val section = Snapshot.withoutReadObservation { stateHolder.sectionState.sectionName }
                val opensChatList =
                    surface == WarmResumeRenderedSurface.ChatList && section == MainSection.Chats.name
                mutableStateOf(loadingShown && opensChatList).also { latestHold = it }
            }
        LaunchedEffect(held) {
            try {
                // Written inside the frame, so that this same frame already composes the rows.
                if (held.value) withFrameNanos { held.value = false }
            } finally {
                held.value = false
            }
        }
        return remember(held) { { held.value } }
    }

    /** Resumes once a frame without the loading screen above the shell has been drawn. */
    suspend fun awaitShown() {
        latestHold?.let { held -> snapshotFlow { held.value }.first { !it } }
        withFrameNanos { }
    }

    /** The shell, with [loading] above it while [rowsHeld]. The covered shell takes no touch and is not read out. */
    @Composable
    @Suppress("FunctionNaming") // Jetpack Compose functions use UpperCamelCase.
    fun ShellSurface(
        rowsHeld: () -> Boolean,
        reportDrawnReady: () -> Boolean,
        shell: @Composable () -> Unit,
    ) {
        WarmResumeUsefulSurface({ !rowsHeld() && reportDrawnReady() }) {
            Box(Modifier.fillMaxSize().then(if (rowsHeld()) Modifier.clearAndSetSemantics { } else Modifier)) {
                CompositionLocalProvider(LocalChatListRowsHeld provides rowsHeld, content = shell)
            }
            if (rowsHeld()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .pointerInput(Unit) { },
                ) { loading() }
            }
        }
    }
}
