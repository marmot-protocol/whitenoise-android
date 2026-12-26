package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics

/** True for the gates whose bottom-bar notice stands in for the composer: removed, blocked, frozen or disbanded. */
internal val ComposerGate.showsComposerNotice: Boolean
    get() =
        this == ComposerGate.NOTICE ||
            this == ComposerGate.BLOCKED ||
            this == ComposerGate.FROZEN ||
            this == ComposerGate.DISBANDED

/**
 * Makes the conversation bottom bar a polite live region while a notice that replaced this chat's composer is shown,
 * so a screen reader hears why the composer went away. The live region sits on the bar, which is on screen before the
 * notice appears: a node that only just appeared announces nothing.
 *
 * Only a notice that replaces a settled composer shown earlier in the same chat, keyed by [chatKey], is announced, and
 * only once. [composerSettled] is false while the composer is a placeholder that a membership or block check may still
 * replace, so opening a chat that already shows a notice stays quiet and the notice is read in order with the rest of
 * the screen. [gateShown] is false while selection, search or an error replaces the gate's content. A notice they hide
 * and show again was already spoken, so it stays quiet.
 */
@Composable
internal fun Modifier.composerNoticeLiveRegion(
    gate: ComposerGate,
    gateShown: Boolean,
    composerSettled: Boolean,
    chatKey: Any?,
): Modifier {
    // Armed by a settled composer on screen, spent by the notice that replaces it.
    var armed by remember(chatKey) { mutableStateOf(false) }
    // Keeps the region live while the notice that spent the arming stays on screen.
    var announcing by remember(chatKey) { mutableStateOf(false) }
    val composerOnScreen = gateShown && gate == ComposerGate.COMPOSER && composerSettled
    val noticeOnScreen = gateShown && gate.showsComposerNotice
    LaunchedEffect(chatKey, composerOnScreen, noticeOnScreen) {
        if (composerOnScreen) armed = true
        if (noticeOnScreen && armed) {
            armed = false
            announcing = true
        }
        if (!noticeOnScreen) announcing = false
    }
    val announces = noticeOnScreen && (armed || announcing)
    return semantics { if (announces) liveRegion = LiveRegionMode.Polite }
}
