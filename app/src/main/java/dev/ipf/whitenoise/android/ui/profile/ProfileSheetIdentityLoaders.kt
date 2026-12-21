package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.loadProfileWebsite
import kotlinx.coroutines.CancellationException

/**
 * The person's kind-0 website (#5564): a cached local MDK read keyed by profile, account and
 * runtime, so a late answer can never publish the previous profile's website after a switch.
 */
@Composable
internal fun rememberProfileWebsite(
    appState: WhiteNoiseAppState,
    hex: String?,
): String? {
    var profileWebsite by
        remember(hex, appState.activeAccountRef, appState.runtimeGeneration) { mutableStateOf<String?>(null) }
    LaunchedEffect(hex, appState.activeAccountRef, appState.runtimeGeneration) {
        val target = hex ?: return@LaunchedEffect
        profileWebsite =
            try {
                appState.loadProfileWebsite(target)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
    }
    return profileWebsite
}

/** Resolves the declared NIP-05 address to its account hex for the verification check. */
@Composable
internal fun rememberNip05ResolvedHex(nip05: String?): String? {
    var resolvedHex by remember(nip05) { mutableStateOf<String?>(null) }
    LaunchedEffect(nip05) {
        resolvedHex = nip05?.let { Nip05Resolver.resolve(it) }
    }
    return resolvedHex
}
