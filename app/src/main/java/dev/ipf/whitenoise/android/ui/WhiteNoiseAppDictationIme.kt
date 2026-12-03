package dev.ipf.whitenoise.android.ui

import android.content.Intent
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationState

/** Observes IME visibility only while a provider needs to open an external activity. */
@Composable
internal fun dictationProviderActivityLaunchEffect(
    dictation: ConversationDictationController,
    requestId: Long,
    launch: (Intent) -> Unit,
) {
    if (requestId <= 0L || dictation.state !is ConversationDictationState.ProviderActivityRequired) return
    val visible = rememberDictationImeVisible()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(requestId, visible) {
        if (dictation.state !is ConversationDictationState.ProviderActivityRequired) return@LaunchedEffect
        if (visible) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
            return@LaunchedEffect
        }
        // Let the bounded readiness state draw before provider UI backgrounds White Noise.
        withFrameNanos { }
        if (dictation.beginProviderActivityLaunch(requestId)) {
            runCatching { launch(dictation.providerActivityIntent()) }
                .onFailure { dictation.onProviderActivityLaunchFailed(requestId) }
        }
    }
}

/** Collapses per-frame IME inset changes to a boolean so keyboard animation recomposes only on visibility edges. */
@Composable
internal fun rememberDictationImeVisible(): Boolean {
    val imeInsets = WindowInsets.ime
    val navigationBarsInsets = WindowInsets.navigationBars
    val density = LocalDensity.current
    val visible by remember(imeInsets, navigationBarsInsets, density) {
        derivedStateOf { imeInsets.getBottom(density) > navigationBarsInsets.getBottom(density) }
    }
    return visible
}
