package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Seeds the first frame from memory, then resolves a cold reference and refreshes its profile off-main. */
@Composable
internal fun rememberProfileSheetTarget(
    appState: WhiteNoiseAppState,
    npub: String,
    owner: PersonProfileOwner,
    websiteSession: ProfileWebsiteSession,
): String? {
    // Seed the identity from the in-memory cache when already warm so ModalBottomSheet opens
    // without height stutter (#1432), without crossing the FFI on Main. When cold, the suspend
    // resolver below populates hex off-main and relationship state initializes from cached mirrors.
    var hex by remember(appState, owner, npub) { mutableStateOf(appState.profileReferenceAccountIdHex(npub)) }
    LaunchedEffect(appState, npub, owner, websiteSession) {
        // Only pay the IO hop when the local decode couldn't normalize the
        // reference; otherwise reassigning would rebuild identical state.
        val resolved = hex ?: appState.accountIdHex(npub)
        owner.requireCurrent()
        hex = resolved
        if (resolved != null) {
            runCatchingException { appState.refreshProfile(resolved) }
            if (currentCoroutineContext().isActive && owner.canAct()) websiteSession.refreshCompleted()
        }
    }
    return hex
}
