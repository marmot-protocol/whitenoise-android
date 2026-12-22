package dev.ipf.whitenoise.android.ui.updates

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runsWithoutWindow
import dev.ipf.whitenoise.android.state.showAppSelfUpdateWindow
import dev.ipf.whitenoise.android.ui.chats.chatsExplanation
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.AppUpdateEmblemColors
import dev.ipf.whitenoise.android.updates.AppSelfUpdateState
import dev.ipf.whitenoise.android.updates.AppUpdateInfo

/** Availability ignores the retired banner dismissal while keeping actual version and distribution policy. */
internal fun showAppUpdateEntry(
    info: AppUpdateInfo,
    selfUpdateEnabled: Boolean,
): Boolean = selfUpdateEnabled && info.isUpdateAvailable

/**
 * Opens Settings for a real newer release; it never starts resolution, downloads or installation.
 * While a confirmed download or its checks run with the window hidden, it rings the emblem with
 * that progress and [onShowSelfUpdate] opens the window again, whatever the latest release check says.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun AppUpdateIconButton(
    info: AppUpdateInfo,
    selfUpdateEnabled: Boolean,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    selfUpdateState: AppSelfUpdateState = AppSelfUpdateState.Idle,
    onShowSelfUpdate: () -> Unit = {},
) {
    val running = selfUpdateEnabled && selfUpdateState.runsWithoutWindow
    // A running update keeps its way back even when a later check fails or stops advertising a newer release.
    if (!running && !showAppUpdateEntry(info, selfUpdateEnabled)) return
    val availability =
        stringResource(
            when {
                selfUpdateState is AppSelfUpdateState.Verifying -> R.string.app_self_update_verifying
                running -> R.string.app_self_update_downloading
                info.isFarBehind -> R.string.app_update_persistent_title
                else -> R.string.app_update_available_title
            },
        )
    val (settingsOrigin, openSettings) =
        dev.ipf.whitenoise.android.ui.settings
            .rememberSettingsRouteClick(onOpenSettings)
    IconButton(
        onClick = if (running) onShowSelfUpdate else openSettings,
        modifier =
            modifier
                .then(settingsOrigin)
                .testTag("appUpdate.openSettings")
                .semantics { stateDescription = availability }
                .explainOnLongPress(chatsExplanation(R.string.app_updates, R.string.explanation_app_update_icon)),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (running) AppUpdateProgressRing(selfUpdateState)
            AppUpdateEmblem(stringResource(R.string.app_updates))
        }
    }
}

/** The Chats top-bar update action, wired to the app's update state so a hidden download can be reopened. */
@Composable
@Suppress("FunctionNaming")
internal fun AppUpdateTopBarAction(
    appState: WhiteNoiseAppState,
    info: AppUpdateInfo,
    selfUpdateEnabled: Boolean,
    onOpenSettings: () -> Unit,
) {
    AppUpdateIconButton(
        info = info,
        selfUpdateEnabled = selfUpdateEnabled,
        onOpenSettings = onOpenSettings,
        selfUpdateState = appState.appSelfUpdateState,
        onShowSelfUpdate = appState::showAppSelfUpdateWindow,
    )
}

/** Rings the emblem with real byte progress, indeterminate for checks or a download of unknown size. */
@Composable
@Suppress("FunctionNaming")
private fun AppUpdateProgressRing(state: AppSelfUpdateState) {
    val download = state as? AppSelfUpdateState.Downloading
    val total = download?.totalBytes?.takeIf { it > 0L }
    val ringModifier = Modifier.size(40.dp).testTag("appUpdate.progress")
    if (download != null && total != null) {
        val fraction = (download.bytesRead.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        CircularProgressIndicator(progress = { fraction }, modifier = ringModifier, strokeWidth = 2.dp)
    } else {
        CircularProgressIndicator(modifier = ringModifier, strokeWidth = 2.dp)
    }
}

/** The prototype's update-only teal accent uses the existing first-party nine-sided Material shape. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
@Suppress("FunctionNaming")
internal fun AppUpdateEmblem(contentDescription: String? = null) {
    Box(
        modifier =
            Modifier
                .size(32.dp)
                .background(AppUpdateEmblemColors.background, MaterialShapes.Cookie9Sided.toShape()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_app_update_download),
            contentDescription = contentDescription,
            modifier = Modifier.size(20.dp),
            tint = AppUpdateEmblemColors.foreground,
        )
    }
}
