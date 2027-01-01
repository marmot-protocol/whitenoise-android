@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.core.AvatarCacheChanges
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.launcherTargets
import kotlinx.coroutines.delay

/**
 * Coalesces projection and decoded-avatar changes without loading any media or retaining a second snapshot.
 * Projection changes republish Direct Share and pins together; decoded pixels only touch the pins, so a chat
 * list decoding its avatars cannot re-issue the whole Direct Share inventory once per image.
 *
 * [targetRevision] and [profileRevision] are read here rather than by the caller. The first advances with every
 * chat-list projection, several times per sent message, and the second with every profile or nickname update, so a
 * caller reading either would recompose its whole body each time instead of this effect.
 *
 * While [deferred] (a conversation covers the list), hidden row updates keep advancing [targetRevision] for the
 * sheets mounted over it, but Direct Share and pins are only seen outside the app. Their republication waits for
 * the list's return or the host's stop instead of re-projecting every chat after each burst. Accepted limit: in
 * split-screen or freeform windows the host stays started with a chat open, so another app's share sheet shows the
 * targets from when the chat opened until it closes or the host stops. The generic share target still works, and the
 * in-app share sheet excludes this app.
 */
@Composable
internal fun ConversationShortcutRefreshEffect(
    owner: Any,
    accountRef: String?,
    ready: Boolean,
    deferred: Boolean,
    targetRevision: () -> Long,
    profileRevision: () -> Any,
    publish: () -> Unit,
    refreshPins: () -> Unit,
) {
    val latestPublish by rememberUpdatedState(publish)
    val latestRefreshPins by rememberUpdatedState(refreshPins)
    val revision = targetRevision()
    val profiles = profileRevision()
    val heldRevision = remember(owner, accountRef, deferred) { revision }
    val missed by rememberUpdatedState(ready && accountRef != null && deferred && revision != heldRevision)
    LaunchedEffect(owner, accountRef, ready, if (deferred) heldRevision else revision, profiles) {
        if (ready && accountRef != null) {
            delay(SHORTCUT_REFRESH_COALESCE_MILLIS)
            latestPublish()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (missed) latestPublish() }
    val pixels by AvatarCacheChanges.revision.collectAsStateWithLifecycle()
    // The publication above already reads the pixels present at mount; only later decodes refresh the pins.
    val mountPixels = remember(owner, accountRef) { pixels }
    LaunchedEffect(owner, accountRef, ready, pixels) {
        if (ready && accountRef != null && pixels !== mountPixels) {
            delay(SHORTCUT_REFRESH_COALESCE_MILLIS)
            latestRefreshPins()
        }
    }
}

/** Publishes the bound account's forward targets as Direct Share targets and launcher pins. */
@Composable
internal fun ChatListShortcutRefreshEffect(
    appState: WhiteNoiseAppState,
    chatsController: ChatsController,
    listHidden: Boolean,
) {
    /** Whether the controller is bound to the active account and has loaded, so its targets are publishable. */
    fun bound() = chatsController.boundAccountRef == appState.activeAccountRef && !chatsController.isLoading
    ConversationShortcutRefreshEffect(
        owner = chatsController,
        accountRef = appState.activeAccountRef,
        ready = bound(),
        deferred = listHidden,
        targetRevision = { chatsController.forwardTargetsRevision },
        profileRevision = { appState.profileRevisionForCompose },
        publish = { if (bound()) appState.publishShareShortcuts(chatsController.launcherTargets()) },
        refreshPins = { if (bound()) appState.refreshPinnedShortcuts(chatsController.launcherTargets()) },
    )
}

private const val SHORTCUT_REFRESH_COALESCE_MILLIS = 500L
