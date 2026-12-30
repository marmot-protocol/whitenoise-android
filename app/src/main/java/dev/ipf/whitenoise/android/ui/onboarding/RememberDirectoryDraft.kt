package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryDraft

/** A submitted first-run choice seeds Retry. Keep unsent edits through recreation without restoring an older default. */
@Composable
internal fun rememberDirectoryDraft(
    appState: WhiteNoiseAppState,
    initiallyRestricted: Boolean = false,
): DirectoryDraft =
    key(initiallyRestricted) {
        val choice = rememberSaveable(appState.activeAccountRef) { mutableStateOf(initiallyRestricted) }
        remember(appState, appState.runtimeGeneration, choice) { DirectoryDraft(appState, choice) }
    }
