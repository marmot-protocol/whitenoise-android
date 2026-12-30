package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryDraft

/** Retain the unsubmitted choice across rotation, scoped to the current entry route and account. */
@Composable
internal fun rememberDirectoryDraft(appState: WhiteNoiseAppState): DirectoryDraft {
    val choice = rememberSaveable(appState.activeAccountRef) { mutableStateOf(false) }
    return remember(appState, appState.runtimeGeneration, choice) { DirectoryDraft(appState, choice) }
}
