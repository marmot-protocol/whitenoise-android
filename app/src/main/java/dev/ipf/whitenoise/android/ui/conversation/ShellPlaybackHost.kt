package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.whitenoise.android.audio.matchesPlaybackSession
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.currentPlaybackConversationDestination

internal enum class ShellLeaveDestination { PlaybackSource, AccountRelays }

/** Supplies one source-navigation owner and destination leave guards to every shell window. */
internal class ShellPlaybackHost(
    val appState: WhiteNoiseAppState,
    private val openSource: () -> Unit,
) {
    private val leaveGuards = linkedMapOf<Any, Pair<ShellLeaveDestination?, (() -> Unit) -> Unit>>()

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
        val navigate = {
            if (isCurrent()) {
                closeWindows(::isCurrent) {
                    if (!completed && isCurrent()) {
                        completed = true
                        openSource()
                    }
                }
            }
        }
        runAfterLeaveGuards(ShellLeaveDestination.PlaybackSource, navigate)
    }

    /** Waits for every applicable mounted editor to permit leaving before running the caller's navigation. */
    fun runAfterLeaveGuards(
        destination: ShellLeaveDestination,
        navigate: () -> Unit,
    ) {
        leaveGuards.values
            .filter { (onlyFor, _) -> onlyFor == null || onlyFor == destination }
            .fold(navigate) { next, (_, guard) -> { guard(next) } }
            .invoke()
    }

    /** Registers a mounted editor without retaining its callback after the route leaves composition. */
    fun registerLeaveGuard(
        owner: Any,
        onlyFor: ShellLeaveDestination? = null,
        guard: (() -> Unit) -> Unit,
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
    guard: (() -> Unit) -> Unit,
) {
    val host = LocalShellPlaybackHost.current
    val current = rememberUpdatedState(guard)
    DisposableEffect(host, onlyFor) {
        val owner = Any()
        var attached = true
        host?.registerLeaveGuard(owner, onlyFor) { next ->
            current.value { if (attached) next() }
        }
        onDispose {
            attached = false
            host?.removeLeaveGuard(owner)
        }
    }
}
