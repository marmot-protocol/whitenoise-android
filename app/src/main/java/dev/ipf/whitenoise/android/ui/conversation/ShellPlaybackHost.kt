package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.audio.matchesPlaybackSession
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.currentPlaybackConversationDestination

internal enum class ShellLeaveDestination { PlaybackSource, AccountRelays }

/** A mounted editor can attach discard work to a confirmed navigation. */
internal fun interface ShellLeaveConfirmation {
    /** Yields this editor, running [onNavigate] only if the destination accepts the navigation. */
    fun proceed(onNavigate: () -> Unit)

    /** Yields without changing any retained editor state. */
    fun proceed() = proceed {}
}

/** Supplies one source-navigation owner and destination leave guards to every shell window. */
internal class ShellPlaybackHost(
    val appState: WhiteNoiseAppState,
    private val openSource: () -> Unit,
) {
    private val leaveGuards = linkedMapOf<Any, Pair<ShellLeaveDestination?, (ShellLeaveConfirmation) -> Unit>>()

    /** Synchronous route owners remain compatible; modal exits use the completion form below. */
    fun requestOpenSource(beforeNavigate: () -> Unit = {}) =
        requestOpenSourceAfterExit { _, next ->
            beforeNavigate()
            next()
        }

    /** Revalidate both before closing windows and after asynchronous exit/dirty-draft confirmation. */
    fun requestOpenSourceAfterExit(closeWindows: (() -> Boolean, () -> Unit) -> Unit) {
        val destination = appState.currentPlaybackConversationDestination() ?: return
        val runtime = appState.runtimeGeneration
        val account = appState.activeAccountRef

        @Suppress("MaxLineLength")
        fun privacyAllowed(): Boolean = !appState.appLock.screenVisible && !appState.signOutInProgress && !appState.wipeInProgress

        fun isCurrent(): Boolean {
            val identityCurrent = runtime == appState.runtimeGeneration && account == appState.activeAccountRef
            return identityCurrent &&
                privacyAllowed() &&
                destination.matchesPlaybackSession(appState.currentPlaybackConversationDestination())
        }
        var completed = false
        val navigate = { discard: () -> Unit ->
            if (isCurrent()) {
                closeWindows(::isCurrent) {
                    if (!completed && isCurrent()) {
                        completed = true
                        discard()
                        openSource()
                    }
                }
            }
        }
        runAfterLeaveGuards(ShellLeaveDestination.PlaybackSource, navigate)
    }

    /** Waits for applicable editors to yield. [navigate] commits their discard work only on an accepted exit. */
    fun runAfterLeaveGuards(
        destination: ShellLeaveDestination,
        navigate: (discard: () -> Unit) -> Unit,
    ) {
        leaveGuards.values
            .filter { (onlyFor, _) -> onlyFor == null || onlyFor == destination }
            .fold(ShellLeaveConfirmation(navigate)) { next, (_, guard) ->
                ShellLeaveConfirmation { discard ->
                    guard { discardEditor ->
                        next.proceed {
                            discard()
                            discardEditor()
                        }
                    }
                }
            }.proceed()
    }

    /** Registers a mounted editor without retaining its callback after the route leaves composition. */
    fun registerLeaveGuard(
        owner: Any,
        onlyFor: ShellLeaveDestination? = null,
        guard: (ShellLeaveConfirmation) -> Unit,
    ) {
        leaveGuards[owner] = onlyFor to guard
    }

    /** Removes only the disappearing editor's ownership; another route's guard remains intact. */
    fun removeLeaveGuard(owner: Any) {
        leaveGuards.remove(owner)
    }
}

internal val LocalShellPlaybackHost = staticCompositionLocalOf<ShellPlaybackHost?> { null }

/** A mounted editor may confirm an exit before the other pane replaces it. */
@Composable
@Suppress("FunctionNaming")
internal fun ShellRouteLeaveGuard(
    onlyFor: ShellLeaveDestination? = null,
    guard: (ShellLeaveConfirmation) -> Unit,
) {
    val host = LocalShellPlaybackHost.current
    val current = rememberUpdatedState(guard)
    DisposableEffect(host, onlyFor) {
        val owner = Any()
        var attached = true
        host?.registerLeaveGuard(owner, onlyFor) { next ->
            current.value { discard ->
                if (attached) next.proceed { if (attached) discard() }
            }
        }
        onDispose {
            attached = false
            host?.removeLeaveGuard(owner)
        }
    }
}
