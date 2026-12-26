@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DeviceLinkController
import dev.ipf.whitenoise.android.state.DeviceLinkOfferStage
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isSignedInSigningAccount
import dev.ipf.whitenoise.android.ui.common.ProtectDialogInput
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog

internal const val DEVICE_LINK_OFFER_TAG = "device_link.offer"
internal const val DEVICE_LINK_OFFER_LINK_TAG = "device_link.offer.link"
internal const val DEVICE_LINK_REMINDER_TAG = "device_link.reminder"
internal const val DEVICE_LINK_REMINDER_LINK_TAG = "device_link.reminder.link"
internal const val DEVICE_LINK_REMINDER_DISMISS_TAG = "device_link.reminder.dismiss"

/**
 * The account this device may offer to link: the active one, signed in, signing with a key held here or through an
 * external signer app.
 */
private fun WhiteNoiseAppState.linkOfferAccount(): String? {
    val account = activeAccount?.takeIf { it.isSignedInSigningAccount() }
    return account?.accountIdHex
}

/** Each host observes changes on its own snapshot, including stages written by another screen. */
@Composable
private fun DeviceLinkOffers.observedStage(accountIdHex: String): DeviceLinkOfferStage? {
    val revision by stageRevision.collectAsState()
    return remember(this, accountIdHex, revision) { stage(accountIdHex) }
}

/**
 * Offers to link this device once after a sign-in that found the account on another installation, and shows the
 * linking steps over the app when the offer or the chat list's reminder asks for them. [blocked] holds both back
 * while the app is locked or another protected flow is on screen. Why the steps' last unlock did not go through is
 * kept here, above that lock, for the same account and the same opening of the steps only (#6219).
 */
@Composable
internal fun DeviceLinkOfferHost(
    appState: WhiteNoiseAppState,
    blocked: Boolean,
) {
    val offers = remember { DeviceLinkOffers.shared(appState.appContext) }
    val accountIds = appState.accounts.map { it.accountIdHex }
    val setupAccount = appState.accountSetup.controller?.account
    val retainedIds = if (setupAccount != null) accountIds + setupAccount else accountIds
    // Only prune once the account list is authoritative and Ready, keeping any account still finishing setup.
    val canPrune = appState.accountListLoaded && appState.phase == AppPhase.Ready
    LaunchedEffect(retainedIds, canPrune) { if (canPrune) offers.retainAccounts(retainedIds) }
    val account = appState.linkOfferAccount()
    val linkingFor by offers.linkingAccount.collectAsState()
    val unlockFailure = rememberSaveable(account, linkingFor) { mutableStateOf<CredentialOutcome?>(null) }
    val accountIdHex = account?.takeUnless { blocked } ?: return
    if (linkingFor == accountIdHex) {
        DeviceLinkOfferSteps(appState, offers, unlockFailure)
    } else if (offers.observedStage(accountIdHex) == DeviceLinkOfferStage.Offer) {
        DeviceLinkOfferDialog(
            onLink = { offers.openLinking(accountIdHex) },
            onNotNow = { offers.postpone(accountIdHex) },
        )
    }
}

/**
 * This device's linking steps over the whole window. The tap that opens them re-reads MDK and starts a request
 * only when the read succeeded and none is under way. Steps redrawn later, after a lock or a rotation, start
 * nothing: an ended link stays ended until the user chooses Try again. Closing only hides the steps. An unlock
 * that does not go through shows its reason on the steps until the next attempt. The reason is kept in
 * [unlockFailureState], which the host holds while App Lock hides the steps; the unlock gate is not, so a start
 * after the lock asks again.
 */
@Composable
private fun DeviceLinkOfferSteps(
    appState: WhiteNoiseAppState,
    offers: DeviceLinkOffers,
    unlockFailureState: MutableState<CredentialOutcome?>,
) {
    val controller = rememberDeviceLinkController(appState) ?: return
    val scope = rememberCoroutineScope()
    // The steps cover the app's notices, so an unlock that did not go through is told on them. The host saves it, so
    // a reason given as the activity stops still shows once it is recreated.
    var unlockFailure by unlockFailureState
    val auth =
        rememberLinkedDevicesAuth(appState, controller, controller.accountRef to appState.runtimeGeneration) {
            unlockFailure = it
        }
    val startNewLink = {
        unlockFailure = null
        authorizeDeviceLinkStart(scope, controller, auth)
    }
    val failureMessage = rememberLinkFailureMessage(controller)
    DeviceLinkOfferSettled(appState, controller)
    LaunchedEffect(controller) {
        controller.refreshLink()
        val state = controller.link?.newDevice
        val startable = !controller.linkReadFailed && !state.inProgress() && state !is NewDeviceLinkStateFfi.Linked
        // Only the tap that opened the steps starts a request. Redrawn steps show MDK's state, ended or not.
        if (offers.takeStartRequest() && startable) startNewLink()
    }
    DeviceFullScreenDialog(
        onDismiss = offers::closeLinking,
        securePolicy = SecureFlagPolicy.SecureOn,
    ) {
        ProtectDialogInput {
            LinkThisDeviceRoute(
                controller = controller,
                onClose = offers::closeLinking,
                failureMessage = unlockFailure?.failureMessage ?: failureMessage,
                externalSigner = appState.signsExternally(controller.accountRef),
                closeNavigation = true,
                onStartNewLink = startNewLink,
            )
        }
    }
}

/** Shared full-screen edge-to-edge modal dialog used by linked-device alerts and flows. */
@Composable
internal fun DeviceFullScreenDialog(
    onDismiss: () -> Unit,
    securePolicy: SecureFlagPolicy = SecureFlagPolicy.Inherit,
    content: @Composable () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                securePolicy = securePolicy,
            ),
        content = content,
    )
}

/**
 * Ends the active account's offer and reminder once MDK says this device is linked or lists another device. When
 * the link completes while this is on screen, it also starts the chat list's hint that chats are still arriving.
 */
@Composable
internal fun DeviceLinkOfferSettled(
    appState: WhiteNoiseAppState,
    controller: DeviceLinkController,
) {
    val state = controller.link?.newDevice
    val linked = state is NewDeviceLinkStateFfi.Linked
    val settled = linked || controller.roster.roster?.hasOtherDevices == true
    val accountIdHex = appState.activeAccount?.accountIdHex
    LaunchedEffect(settled, accountIdHex) {
        val offers = DeviceLinkOffers.shared(appState.appContext)
        if (settled && accountIdHex != null) offers.clear(accountIdHex)
    }
}

/**
 * Asks, once after sign-in, whether to link this device to the account's other devices. Closing the dialog is the
 * same as Not now: nothing is requested and the chat list keeps a reminder.
 */
@Composable
internal fun DeviceLinkOfferDialog(
    onLink: () -> Unit,
    onNotNow: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onNotNow,
        modifier = Modifier.testTag(DEVICE_LINK_OFFER_TAG),
        title = { Text(stringResource(R.string.link_offer_title)) },
        text = { Text(stringResource(R.string.link_offer_detail)) },
        confirmButton = {
            TextButton(
                onClick = { closeNow(onLink) },
                enabled = acceptsInput,
                modifier = Modifier.testTag(DEVICE_LINK_OFFER_LINK_TAG),
            ) {
                Text(stringResource(R.string.link_device_this_title))
            }
        },
        dismissButton = {
            TextButton(onClick = { closeNow(onNotNow) }, enabled = acceptsInput) {
                Text(stringResource(R.string.link_request_not_now))
            }
        },
    )
}

/**
 * A comparison belongs to the active account even if linking started in Settings or the reminder was dismissed.
 * Resume through the protected link screen, which reads the current state and shows the emoji only there.
 */
@Composable
internal fun DeviceLinkReminder(appState: WhiteNoiseAppState) {
    val accountIdHex = appState.linkOfferAccount()?.takeIf { linkedDevicesAvailable() } ?: return
    val offers = remember { DeviceLinkOffers.shared(appState.appContext) }
    val linkingFor by offers.linkingAccount.collectAsState()
    if (linkingFor == accountIdHex) return
    val watcher = appState.deviceLinkRequests
    val account = appState.activeAccountRef
    if (account != null && watcher.snapshots[account]?.newDevice is NewDeviceLinkStateFfi.Comparing) {
        DeviceLinkComparisonBanner {
            val stillActive = appState.activeAccountRef == account && appState.linkOfferAccount() == accountIdHex
            if (stillActive && !watcher.blocked && appState.deviceLinkRequests === watcher) {
                offers.openLinking(accountIdHex, startIfNeeded = false)
            }
        }
    } else if (offers.observedStage(accountIdHex) == DeviceLinkOfferStage.Reminder) {
        DeviceLinkReminderBanner(
            onLink = { offers.openLinking(accountIdHex) },
            onDismiss = { offers.clear(accountIdHex) },
        )
    }
}

/** Announces the next step without exposing the comparison code on Chats. */
@Composable
internal fun DeviceLinkComparisonBanner(onCompare: () -> Unit) {
    DeviceLinkNoticeBanner(
        text = stringResource(R.string.link_device_comparison_ready),
        announce = true,
    ) {
        TextButton(onClick = onCompare) {
            Text(stringResource(R.string.link_device_compare_title))
        }
    }
}

/** The reminder's text above its two actions, which wrap below the text at any width or font size. */
@Composable
internal fun DeviceLinkReminderBanner(
    onLink: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DeviceLinkNoticeBanner(
        text = stringResource(R.string.link_offer_reminder),
        modifier = modifier.testTag(DEVICE_LINK_REMINDER_TAG),
    ) {
        TextButton(onClick = onDismiss, modifier = Modifier.testTag(DEVICE_LINK_REMINDER_DISMISS_TAG)) {
            Text(stringResource(R.string.dismiss))
        }
        TextButton(onClick = onLink, modifier = Modifier.testTag(DEVICE_LINK_REMINDER_LINK_TAG)) {
            Text(stringResource(R.string.link_device_this_title))
        }
    }
}
