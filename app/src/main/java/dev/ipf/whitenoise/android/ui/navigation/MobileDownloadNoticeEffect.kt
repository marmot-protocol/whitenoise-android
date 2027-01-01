package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Present the change once the foreground shell can display it, without replacing another notice. */
@Composable
internal fun MobileDownloadNoticeEffect(appState: WhiteNoiseAppState) {
    val account = appState.activeAccountRef
    LaunchedEffect(account, appState.accountListLoaded, appState.transientNotice) {
        if (account == null || !appState.accountListLoaded || appState.transientNotice != null) return@LaunchedEffect
        if (appState.settings.consumeMobileDownloadNotice(account)) {
            appState.presentTransient(R.string.download_mobile_notice, kind = TransientNoticeKind.Information)
        }
    }
}
