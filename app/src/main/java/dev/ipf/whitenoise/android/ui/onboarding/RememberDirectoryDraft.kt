package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryDraft

/** Seed Retry from the pending tap and preserve unsent edits when Android recreates the screen. */
@Composable
internal fun rememberDirectoryDraft(
    appState: WhiteNoiseAppState,
    initiallyRestricted: Boolean = false,
): DirectoryDraft =
    key(initiallyRestricted) {
        val choice = rememberSaveable(appState.activeAccountRef) { mutableStateOf(initiallyRestricted) }
        remember(appState, appState.runtimeGeneration, choice) { DirectoryDraft(appState, choice) }
    }
