@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import android.app.Activity
import android.media.AudioManager
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.DeviceLinkRequest
import dev.ipf.whitenoise.android.state.DeviceLinkRequestWatcher
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.ProtectDialogInput
import dev.ipf.whitenoise.android.ui.common.SecretSurfaceProtection
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.common.rememberPasscodeChallengeHost
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive

internal const val DEVICE_LINK_WITH_ME_TAG = "device_link.consent.with_me"
internal const val DEVICE_LINK_DID_NOT_START_TAG = "device_link.consent.did_not_start"
internal const val DEVICE_LINK_SOMEONE_ASKED_TAG = "device_link.consent.someone_asked"
private const val CALL_CONSENT_DELAY_MS = 10_000L
private const val CALL_MODE_CHECK_MS = 1_000L

internal data class DeviceLinkConsentProfile(
    val name: String,
    val seed: String,
    val avatarUrl: String?,
)

@Suppress("LongParameterList")
@Composable
internal fun DeviceLinkConsentDialog(
    appState: WhiteNoiseAppState,
    watcher: DeviceLinkRequestWatcher,
    request: DeviceLinkRequest,
    prompt: DeviceLinkPromptFfi,
    canRespond: () -> Boolean,
    onReport: () -> Unit,
    content: @Composable (canApprove: () -> Boolean) -> Unit,
) {
    val shownAt = rememberShownUptime()
    DeviceFullScreenDialog(
        onDismiss = watcher::close,
        securePolicy = SecureFlagPolicy.SecureOn,
    ) {
        SecretSurfaceProtection()
        ProtectDialogInput {
            Box(Modifier.ignoringTouchesBefore(shownAt)) {
                if (request.repeated) {
                    content { false }
                } else {
                    val accountId = appState.accounts.firstOrNull { it.label == request.accountRef }?.accountIdHex
                    DeviceLinkConsentGate(
                        prompt = prompt,
                        profile =
                            DeviceLinkConsentProfile(
                                appState.profileName(request.accountRef),
                                accountId ?: request.accountRef,
                                accountId?.let(appState::avatarUrl),
                            ),
                        stillCurrent = {
                            canRespond() &&
                                watcher.queue.presented?.repeated == false &&
                                watcher.presentedPrompt?.state == prompt.state
                        },
                        onClose = watcher::close,
                        onReport = onReport,
                        appLock = appState.appLock,
                        content = content,
                    )
                }
            }
        }
    }
}

/**
 * Presents the anti-scam consent step before revealing the emoji comparison, requiring fresh biometric-or-PIN
 * verification when a screen lock is configured (failing closed on prompt/Keystore errors and re-locking on `ON_STOP`),
 * while allowing phones without a screen lock to proceed.
 */
@Suppress("LongParameterList")
@Composable
internal fun DeviceLinkConsentGate(
    prompt: DeviceLinkPromptFfi,
    profile: DeviceLinkConsentProfile,
    stillCurrent: () -> Boolean,
    onClose: () -> Unit,
    onReport: () -> Unit,
    createPrompt: (Activity?) -> DeviceLinkCredentialPrompt = ::DeviceLinkCredentialPrompt,
    appLock: AppLockController? = null,
    content: @Composable (canApprove: () -> Boolean) -> Unit,
) {
    val comparing = prompt.state as? DeviceLinkPromptStateFfi.Comparing
    if (comparing == null) {
        content { false }
        return
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val activity = context.findActivity()
    val device = remember(activity, prompt.promptId, comparing.code) { createPrompt(activity) }
    val passcodeHost = appLock?.let { rememberPasscodeChallengeHost(it) }
    DisposableEffect(device) { onDispose(device::cancel) }
    var verified by remember(prompt.promptId, comparing.code) { mutableStateOf(false) }
    var error by remember(prompt.promptId, comparing.code) { mutableStateOf<Int?>(null) }
    val audio = context.getSystemService(AudioManager::class.java)
    var call by rememberLinkCallWarning(audio, lifecycle, verified, prompt.promptId)
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        device.cancel()
        passcodeHost?.cancel()
        verified = false
        call = LinkCallWarning(onCall = false, warnedAt = 0L, canContinue = true)
    }
    val canReveal = {
        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && stillCurrent()
    }
    if (verified) {
        content { verified && canReveal() }
    } else {
        DeviceLinkConsentPage(
            profile = profile,
            time = IdentityFormatter.clockTime(prompt.requestedAt),
            onCall = call.onCall,
            canContinue = call.canContinue,
            error = error,
            onContinue = {
                val currentCall = linkCallWarning(audio, call)
                call = currentCall
                if (currentCall.canContinue && canReveal()) {
                    if (appLock?.usesPasscodeCover == true && passcodeHost != null) {
                        passcodeHost.request(
                            titleRes = R.string.app_lock_passcode_auth_title,
                            allowBiometricShortcut = true,
                        ) {
                            if (canReveal()) {
                                verified = true
                                error = null
                            }
                        }
                    } else {
                        device.request { outcome ->
                            if (canReveal() && appLock?.usesPasscodeCover != true) {
                                verified = outcome.allowsAction
                                error =
                                    when (outcome) {
                                        CredentialOutcome.Unavailable -> R.string.link_device_action_failed
                                        CredentialOutcome.Verified,
                                        CredentialOutcome.NoCredentialConfigured,
                                        CredentialOutcome.Cancelled,
                                        -> null
                                    }
                            }
                        }
                    }
                }
            },
            onClose = onClose,
            onReport = onReport,
        )
    }
}

@Composable
private fun rememberLinkCallWarning(
    audio: AudioManager?,
    lifecycle: Lifecycle,
    verified: Boolean,
    promptId: String,
): MutableState<LinkCallWarning> {
    val call = remember(promptId) { mutableStateOf(linkCallWarning(audio)) }
    LaunchedEffect(audio, lifecycle, verified, promptId) {
        if (!verified) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    call.value = linkCallWarning(audio, call.value)
                    delay(CALL_MODE_CHECK_MS)
                }
            }
        }
    }
    return call
}

/** Keeps a report in flight across dialog recreation. */
internal fun launchLinkReport(
    appState: WhiteNoiseAppState,
    watcher: DeviceLinkRequestWatcher,
    request: DeviceLinkRequest,
    generation: Int,
    reporting: MutableState<Boolean>,
) {
    if (reporting.value) return
    reporting.value = true
    appState.launchMutation {
        try {
            reportLinkRequest(appState, watcher, request, generation)
        } finally {
            reporting.value = false
        }
    }
}

/**
 * Declines the exact native prompt. MDK needs a prompt-scoped Reject action before Android can safely record
 * which sign-in was unrecognized, so send the user to Devices for that separate review (MDK #3684).
 */
private suspend fun reportLinkRequest(
    appState: WhiteNoiseAppState,
    watcher: DeviceLinkRequestWatcher,
    request: DeviceLinkRequest,
    generation: Int,
) {
    fun ownsAccount() = appState.activeAccountRef == request.accountRef && appState.runtimeGeneration == generation
    val blocked = watcher.blocked || appState.appLock.screenVisible || appState.appLock.evaluationPending
    if (blocked || !ownsAccount() || watcher.queue.presented?.id != request.id) return
    val previous = watcher.snapshots[request.accountRef]
    val result =
        runCatchingCancellable { appState.marmotIo { declineDeviceLink(request.accountRef, request.promptId) } }
    if (!ownsAccount()) return
    result.fold(
        onSuccess = { snapshot ->
            watcher.accept(request.accountRef, snapshot, beforeCommand = previous)
            val current = watcher.queue.presented
            if (current == null || current.id == request.id) {
                appState.signInAlerts.requestDevices(request.accountRef, linkReportGeneration = generation)
            }
            watcher.reread(request.accountRef)
        },
        onFailure = {
            if (appState.awaitLinkReportVisibility(watcher, request, generation)) {
                appState.presentFailure(R.string.link_device_action_failed, "DEVICE_LINK", it)
            }
        },
    )
}

/** Keeps a failed report in the app-owned coroutine while its dialog is hidden. Drops it when the request goes away. */
private suspend fun WhiteNoiseAppState.awaitLinkReportVisibility(
    watcher: DeviceLinkRequestWatcher,
    request: DeviceLinkRequest,
    generation: Int,
): Boolean =
    snapshotFlow {
        val visibleRequest = watcher.queue.presented?.takeIf { it.open }
        when {
            activeAccountRef != request.accountRef || runtimeGeneration != generation -> false
            visibleRequest?.id != request.id -> false
            watcher.blocked || appLock.screenVisible || appLock.evaluationPending -> null
            else -> true
        }
    }.filterNotNull().first()

/** Full-screen consent step shown before emoji comparison: profile card, access summary, scam callout, and actions. */
@Suppress("LongParameterList")
@Composable
internal fun DeviceLinkConsentPage(
    profile: DeviceLinkConsentProfile,
    time: String,
    onCall: Boolean,
    canContinue: Boolean,
    error: Int?,
    onContinue: () -> Unit,
    onClose: () -> Unit,
    onReport: () -> Unit,
) {
    WhiteNoiseScaffold(
        topBar = {
            WhiteNoiseTopBar(
                title = stringResource(R.string.link_request_title),
                onBack = onClose,
                navigation = WhiteNoiseTopBarNavigation.Close,
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .whiteNoiseVerticalScroll()
                    .padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section),
        ) {
            DeviceLinkConsentProfileCard(profile = profile, time = time)
            Text(
                text = stringResource(R.string.link_consent_access),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            WhiteNoiseCallout(
                text = stringResource(R.string.link_consent_scam),
                icon = R.drawable.ic_warning,
            )
            if (onCall) {
                WhiteNoiseCallout(
                    text = stringResource(R.string.link_consent_on_call),
                    icon = R.drawable.ic_warning,
                    isError = true,
                )
            }
            error?.let {
                WhiteNoiseCallout(
                    text = stringResource(it),
                    icon = R.drawable.ic_error,
                    isError = true,
                )
            }
            DeviceLinkConsentActions(
                canContinue = canContinue,
                onContinue = onContinue,
                onReport = onReport,
            )
        }
    }
}

/** Summarizes the profile and request timestamp on a quiet card at the top of consent. */
@Composable
private fun DeviceLinkConsentProfileCard(
    profile: DeviceLinkConsentProfile,
    time: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = amoledOutlineBorder(),
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(WhiteNoiseSpacing.CompactScreenMargin),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Avatar(
                title = profile.name,
                seed = profile.seed,
                size = 44.dp,
                pictureUrl = profile.avatarUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.link_consent_requested_at, time),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Primary proceed action above the two anti-scam report actions. */
@Composable
private fun DeviceLinkConsentActions(
    canContinue: Boolean,
    onContinue: () -> Unit,
    onReport: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        WhiteNoiseButton(
            onClick = onContinue,
            enabled = canContinue,
            modifier = Modifier.fillMaxWidth().testTag(DEVICE_LINK_WITH_ME_TAG),
        ) { Text(stringResource(R.string.link_consent_with_me), textAlign = TextAlign.Center) }
        WhiteNoiseOutlinedButton(
            onClick = onReport,
            modifier = Modifier.fillMaxWidth().testTag(DEVICE_LINK_DID_NOT_START_TAG),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_block),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.link_consent_did_not_start), textAlign = TextAlign.Center)
        }
        WhiteNoiseOutlinedButton(
            onClick = onReport,
            modifier = Modifier.fillMaxWidth().testTag(DEVICE_LINK_SOMEONE_ASKED_TAG),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_record_voice_over),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.link_consent_someone_asked), textAlign = TextAlign.Center)
        }
    }
}

private data class LinkCallWarning(
    val onCall: Boolean,
    val warnedAt: Long,
    val canContinue: Boolean,
)

private fun linkCallWarning(
    audio: AudioManager?,
    previous: LinkCallWarning? = null,
): LinkCallWarning {
    val onCall = audio.isInCall()
    val now = SystemClock.elapsedRealtime()
    val warnedAt = previous?.takeIf { onCall && it.onCall }?.warnedAt ?: now
    return LinkCallWarning(onCall, warnedAt, !onCall || now - warnedAt >= CALL_CONSENT_DELAY_MS)
}

/** Reports whether the device is currently in a voice or VoIP call. */
private fun AudioManager?.isInCall(): Boolean =
    when (this?.mode) {
        AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> true
        else -> false
    }
