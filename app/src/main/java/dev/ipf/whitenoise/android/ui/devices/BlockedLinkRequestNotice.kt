@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.blockedSignInAppearedAt
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val BLOCKED_LINK_NOTICE_TAG = "device_link.blocked_notice"
internal const val BLOCKED_LINK_NOTICE_DISMISS_TAG = "device_link.blocked_notice.dismiss"
internal const val BLOCKED_LINK_NOTICE_DETAILS_TAG = "device_link.blocked_notice.details"
internal const val BLOCKED_LINK_DETAILS_TAG = "device_link.blocked_details"
internal const val BLOCKED_LINK_DETAILS_DEVICES_TAG = "device_link.blocked_details.devices"
internal const val BLOCKED_LINK_DETAILS_CLOSE_TAG = "device_link.blocked_details.close"

/**
 * The chat list's notice for [request], which a linked device refused because of an earlier answer, and its details.
 * Neither offers to link or shows a comparison. The details stay open after the request itself is gone, are hidden
 * while the app is locked, and close the notice for that sign-in once the user has read them. They close with their
 * profile when it is signed out or removed.
 */
@Composable
internal fun BlockedLinkRequestNotice(
    appState: WhiteNoiseAppState,
    request: DeviceLinkRequest?,
) {
    val watcher = appState.deviceLinkRequests
    var read by remember { mutableStateOf<DeviceLinkRequest?>(null) }
    if (request != null) {
        BlockedLinkRequestBanner(
            profileName = appState.otherProfileName(request),
            onDetails = { read = request },
            onDismiss = { watcher.dismiss(request) },
        )
    }
    val profileLeft = read?.let { it.accountRef !in deviceLinkWatchedAccounts(appState.accounts) } ?: false
    LaunchedEffect(profileLeft) { if (profileLeft) read = null }
    val shown = read?.takeUnless { profileLeft || watcher.blocked } ?: return
    BlockedLinkRequestDialog(
        profileName = appState.otherProfileName(shown),
        appearedAtSeconds = appState.blockedSignInAppearedAt(shown),
        onReviewDevices = {
            read = null
            appState.signInAlerts.requestDevices(shown.accountRef)
        },
        onRead = {
            read = null
            watcher.dismiss(shown)
        },
        onClose = { read = null },
    )
}

/** Says that a link request, to this profile or to [profileName]'s, was blocked and which answer caused it. */
@Composable
internal fun BlockedLinkRequestBanner(
    profileName: String?,
    onDetails: () -> Unit,
    onDismiss: () -> Unit,
) {
    DeviceLinkNoticeBanner(
        text = blockedLinkTitle(profileName),
        detail = stringResource(R.string.link_request_blocked_reason),
        modifier = Modifier.testTag(BLOCKED_LINK_NOTICE_TAG),
        announce = true,
    ) {
        TextButton(onClick = onDismiss, modifier = Modifier.testTag(BLOCKED_LINK_NOTICE_DISMISS_TAG)) {
            Text(stringResource(R.string.dismiss))
        }
        TextButton(onClick = onDetails, modifier = Modifier.testTag(BLOCKED_LINK_NOTICE_DETAILS_TAG)) {
            Text(stringResource(R.string.details))
        }
    }
}

/**
 * Why the request was blocked and when its sign-in appeared, if this device knows. Then what to do when the device is
 * the user's, and the steps for a stolen key when it is not.
 */
@Composable
internal fun BlockedLinkRequestDialog(
    profileName: String?,
    appearedAtSeconds: Long?,
    onReviewDevices: () -> Unit,
    onRead: () -> Unit,
    onClose: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag(BLOCKED_LINK_DETAILS_TAG),
        title = { Text(blockedLinkTitle(profileName)) },
        text = {
            Column(
                Modifier.fadingVerticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                Text(stringResource(R.string.link_request_blocked_reason))
                appearedAtSeconds?.let { linkActivityTime(it.toULong()) }?.takeIf(String::isNotEmpty)?.let {
                    Text(stringResource(R.string.sign_in_appeared, it))
                }
                Text(stringResource(R.string.link_request_blocked_if_yours))
                Text(stringResource(R.string.link_request_blocked_if_not) + "\n" + compromiseWarningSteps())
            }
        },
        confirmButton = {
            TextButton(onClick = onRead, modifier = Modifier.testTag(BLOCKED_LINK_DETAILS_CLOSE_TAG)) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onReviewDevices, modifier = Modifier.testTag(BLOCKED_LINK_DETAILS_DEVICES_TAG)) {
                Text(stringResource(R.string.link_request_review_devices))
            }
        },
    )
}

/** The notice's title, naming the profile when it is not the one on screen. */
@Composable
private fun blockedLinkTitle(profileName: String?): String =
    if (profileName == null) {
        stringResource(R.string.link_request_blocked_title)
    } else {
        stringResource(R.string.link_request_blocked_title_other_profile, profileName)
    }

/** The name of [request]'s profile, or null when that profile is the active one. */
private fun WhiteNoiseAppState.otherProfileName(request: DeviceLinkRequest): String? =
    request.accountRef.takeUnless { it == activeAccountRef }?.let(::profileName)
