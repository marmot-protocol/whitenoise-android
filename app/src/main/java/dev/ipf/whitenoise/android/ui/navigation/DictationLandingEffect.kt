package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationKey
import dev.ipf.whitenoise.android.audio.DictationLanding
import dev.ipf.whitenoise.android.audio.onShellLanded
import dev.ipf.whitenoise.android.ui.keyboard.currentHardwareShortcutRouter

/**
 * The screen this route settled on, or null while it still changes: during a routed open or an account switch, and
 * until the selected chat is also the rendered one.
 */
internal fun ConversationDictationComposerRoute.landing(): DictationLanding? {
    val accountRef = renderedAccountRef
    val groupIdHex = selectedGroupIdHex
    return when {
        routing || !navigationAccountStable -> null
        selectedChatId == null -> DictationLanding(chat = null)
        selectedChatId != renderedChatId || accountRef == null || groupIdHex == null -> null
        else -> DictationLanding(ConversationDictationKey.from(accountRef, groupIdHex))
    }
}

/**
 * Tells dictation where the person is, so a recording that failed while nobody looked is mentioned once, and never over
 * the chat that shows it.
 *
 * A return counts from the composition after it, because a notification that opened the app has changed the route by
 * then. App Lock takes the shell out of the composition, which ends the landing like leaving the app does. So does a
 * window over the shell, such as a profile, a chat picker or a sheet: a notice lasts two seconds and would be over
 * before that window closes. The menu of a message and the sheets that keep the keyboard open leave the focus where it
 * is, so those are known from the keyboard shortcuts they suspend.
 */
@Composable
@Suppress("FunctionNaming")
internal fun DictationLandingEffect(
    controller: ConversationDictationController,
    route: ConversationDictationComposerRoute,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val landing = route.landing()
    val covered = currentHardwareShortcutRouter()?.screenCovered == true
    val focused = LocalWindowInfo.current.isWindowFocused && !covered
    var returns by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { returns += 1 }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { controller.onShellLanded(null) }
    DisposableEffect(controller, landing, returns, focused) {
        val readable = focused && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        controller.onShellLanded(landing.takeIf { readable })
        onDispose { controller.onShellLanded(null) }
    }
}
