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
 * Opening a chat that already shows a notice stays quiet, and the notice is read in order with the rest of the screen.
 * Only a notice that replaces a composer shown earlier in the same chat, keyed by [chatKey], is announced. [gateShown]
 * is false while selection, search or an error replaces the gate's content.
 */
@Composable
internal fun Modifier.composerNoticeLiveRegion(
    gate: ComposerGate,
    gateShown: Boolean,
    chatKey: Any?,
): Modifier {
    var composerShown by remember(chatKey) { mutableStateOf(false) }
    LaunchedEffect(chatKey, gate) {
        if (gate == ComposerGate.COMPOSER) composerShown = true
    }
    val announces = composerShown && gateShown && gate.showsComposerNotice
    return semantics { if (announces) liveRegion = LiveRegionMode.Polite }
}
