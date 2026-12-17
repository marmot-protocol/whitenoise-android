@file:Suppress("MatchingDeclarationName") // PlaybackDialog composable and its body-click host share one file.

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.state.ConversationNoticeDestination
import dev.ipf.whitenoise.android.state.observePlaybackTransportVisible
import dev.ipf.whitenoise.android.state.useVoiceTransport
import dev.ipf.whitenoise.android.ui.common.LocalScrollEdgeFadeBackdrop
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeScope
import dev.ipf.whitenoise.android.ui.common.TopNoticeRegion
import dev.ipf.whitenoise.android.ui.common.rememberTopNoticeSlot

private val LocalPlaybackSourceAllowed = staticCompositionLocalOf { true }
private val LocalPlaybackDismissals = staticCompositionLocalOf<List<(() -> Unit) -> Unit>> { emptyList() }

/** Provides the playback dialog body-click host while clearing any inherited scaffold edge-fade backdrop. */
@Composable
@Suppress("FunctionNaming")
private fun PlaybackDialogBackdropScope(
    bodyClickHost: PlaybackDialogBodyClickHost,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalPlaybackDialogBodyClickHost provides bodyClickHost,
        LocalScrollEdgeFadeBackdrop provides null,
        content = content,
    )
}

/** Allows an open modal owning active TTS playback (such as the text attachment reader) to handle bar taps in place. */
internal class PlaybackDialogBodyClickHost {
    var onTtsBodyClick: (() -> Unit)? by mutableStateOf(null)
}

internal val LocalPlaybackDialogBodyClickHost = staticCompositionLocalOf<PlaybackDialogBodyClickHost?> { null }

/**
 * Full-screen destinations retain their own secure window and Back behavior while sharing transport controls.
 * Source navigation closes the current modal stack through its normal dismissal callbacks before routing.
 * The modal also claims the app's temporary-banner slot directly below that transport region, so a banner raised
 * while it is open is shown here rather than behind it in the window underneath, and the slot returns to the
 * screen below when the modal closes (#3312). A modal with its own slot below its bars claims after this one.
 * Non-shell previews and fixtures keep their original layout when no host is installed.
 */
@Composable
// One composition owns the secure window, transport/banner insets and inherited exit chain.
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "LongParameterList")
internal fun PlaybackDialog(
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    onSourceDismiss: (() -> Unit)? = onDismissRequest,
    onSourceExit: (((() -> Unit) -> Unit))? = null,
    rootModifier: @Composable () -> Modifier = { Modifier },
    noticeScope: ConversationNoticeDestination? = LocalTopNoticeScope.current,
    content: @Composable () -> Unit,
) {
    val host = LocalShellPlaybackHost.current
    val sourceAllowed = LocalPlaybackSourceAllowed.current && onSourceDismiss != null
    val parentDismissals = LocalPlaybackDismissals.current
    val latestDismissal by rememberUpdatedState(onSourceDismiss)
    val latestExit by rememberUpdatedState(onSourceExit)
    val dismissCurrent =
        remember {
            { next: () -> Unit ->
                val exit = latestExit
                if (exit != null) {
                    exit(next)
                } else {
                    latestDismissal?.invoke()
                    next()
                }
            }
        }
    val hasSourceDismissal = onSourceDismiss != null
    // Callback refreshes must not invalidate every native selectable child in the modal hierarchy.
    val dismissals =
        remember(parentDismissals, hasSourceDismissal) {
            if (hasSourceDismissal) parentDismissals + dismissCurrent else parentDismissals
        }
    val bodyClickHost = remember { PlaybackDialogBodyClickHost() }
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        PlaybackDialogBackdropScope(bodyClickHost) {
            Box(rootModifier()) {
                if (host == null) {
                    content()
                } else {
                    CompositionLocalProvider(
                        LocalPlaybackDismissals provides dismissals,
                        LocalPlaybackSourceAllowed provides sourceAllowed,
                        LocalTopNoticeScope provides noticeScope,
                    ) {
                        val visible =
                            host.appState.observePlaybackTransportVisible() && !host.appState.appLock.screenVisible
                        val noticeSlot = rememberTopNoticeSlot()
                        // With no strip above it, a presented banner is the first thing under the status bar.
                        val bannerOwnsStatusBar =
                            !visible &&
                                !properties.decorFitsSystemWindows &&
                                noticeSlot.presents(noticeSlot.hostNotice, noticeScope)
                        Column(Modifier.fillMaxSize()) {
                            if (visible) {
                                Box(if (properties.decorFitsSystemWindows) Modifier else Modifier.statusBarsPadding()) {
                                    val bodyClick =
                                        resolvePlaybackDialogBodyClick(
                                            host = host,
                                            dismissals = dismissals,
                                            allowSourceDismiss = sourceAllowed && onSourceDismiss != null,
                                            customTtsBodyClick = bodyClickHost.onTtsBodyClick,
                                        )
                                    PlaybackTransportBar(host.appState, onBodyClick = bodyClick)
                                }
                            }
                            TopNoticeRegion(
                                slot = noticeSlot,
                                confirmationNeedsStatusInset = !visible && !properties.decorFitsSystemWindows,
                                modifier = if (bannerOwnsStatusBar) Modifier.statusBarsPadding() else Modifier,
                            )
                            val statusBarOwned = visible || bannerOwnsStatusBar
                            val insets =
                                if (statusBarOwned) {
                                    Modifier.consumeWindowInsets(WindowInsets.statusBars)
                                } else {
                                    Modifier
                                }
                            Box(Modifier.weight(1f).then(insets)) { content() }
                        }
                    }
                }
            }
        }
    }
}

/** Prefers an in-place modal TTS reveal handler when speech owns transport; otherwise dismisses back to the source. */
private fun resolvePlaybackDialogBodyClick(
    host: ShellPlaybackHost,
    dismissals: List<(() -> Unit) -> Unit>,
    allowSourceDismiss: Boolean,
    customTtsBodyClick: (() -> Unit)?,
): (() -> Unit)? {
    val defaultClick =
        if (allowSourceDismiss) {
            {
                host.requestOpenSourceAfterExit { isCurrent, navigate ->
                    dismissals
                        .fold(navigate) { next, dismiss ->
                            { if (isCurrent()) dismiss(next) }
                        }.invoke()
                }
            }
        } else {
            null
        }
    return selectPlaybackDialogBodyClick(defaultClick, customTtsBodyClick) {
        useVoiceTransport(VoicePlaybackController.state.value, host.appState.ttsController.state.value)
    }
}

/**
 * Selects an in-place modal TTS reveal handler when speech owns transport; otherwise falls back
 * to [defaultClick] (for example when a voice note takes transport precedence).
 */
internal fun selectPlaybackDialogBodyClick(
    defaultClick: (() -> Unit)?,
    customTtsBodyClick: (() -> Unit)?,
    isVoiceActive: () -> Boolean,
): (() -> Unit)? =
    if (customTtsBodyClick == null) {
        defaultClick
    } else {
        {
            if (isVoiceActive()) {
                defaultClick?.invoke()
            } else {
                customTtsBodyClick()
            }
        }
    }
