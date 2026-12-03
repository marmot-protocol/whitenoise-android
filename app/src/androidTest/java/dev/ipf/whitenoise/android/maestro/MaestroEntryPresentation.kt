package dev.ipf.whitenoise.android.maestro

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.ui.onboarding.FirstRunChatsScreen
import dev.ipf.whitenoise.android.ui.onboarding.OnboardingScreen
import dev.ipf.whitenoise.android.ui.profile.AddIdentitySheet
import dev.ipf.whitenoise.android.ui.settings.RemoteSignerAccountAction
import dev.ipf.whitenoise.android.ui.settings.RemoteSignerAccountDialogs
import dev.ipf.whitenoise.android.ui.settings.ShareConnectScreen

/** Connectivity is explicitly unavailable, so entry-screen actions cannot create or recover a native account. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroEntryPresentation(fixture: MaestroPresentationFixture) {
    when {
        fixture.scenario == "surface-remote-signer-disconnect" ->
            RemoteSignerAccountDialogs(
                appState = fixture.appState,
                account = fixture.peerAccountIdHex,
                dialog = RemoteSignerAccountAction.Disconnect,
                review = null,
                onDismiss = { fixture.finish("dismiss") },
            )
        fixture.scenario == "surface-onboarding-first-run-chats" ->
            FirstRunChatsScreen(fixture.appState, "Apricot Heron")
        fixture.scenario.startsWith("surface-onboarding-") ->
            OnboardingScreen(fixture.appState, hasActiveNetwork = { false })
        fixture.scenario.startsWith("surface-addprofile-") ->
            AddIdentitySheet(fixture.appState, onDismiss = { fixture.finish("dismiss") })
        else ->
            ShareConnectScreen(
                appState = fixture.appState,
                onBack = { fixture.finish("dismiss") },
            )
    }
}
