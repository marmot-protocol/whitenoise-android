@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.ipf.marmotkit.DeviceLinkEmojiFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DeviceLinkRequest
import dev.ipf.whitenoise.android.state.DeviceLinkRequestWatcher
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isOpen
import dev.ipf.whitenoise.android.state.signInAlerts
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.delay

private val NoticeIconSize = 20.dp

internal const val DEVICE_LINK_REQUEST_NOTICE_TAG = "device_link.request_notice"
internal const val DEVICE_LINK_REQUEST_NOTICE_REVIEW_TAG = "device_link.request_notice.review"
internal const val DEVICE_LINK_REQUEST_NOTICE_DISMISS_TAG = "device_link.request_notice.dismiss"

/**
 * The chat list's notice for a link request, the only way a request reaches the screen: Review opens it over the app
 * and Not now puts it off, answering nothing. However many requests arrive there is one notice; a profile with
 * repeated requests turns it into a warning. A request on another profile names that profile, and Review starts its
 * usual profile switch. The shell's lock or another protected flow keeps Review from opening anything. A blocked
 * request has its own notice, which only says why.
 */
@Composable
internal fun DeviceLinkRequestNotice(appState: WhiteNoiseAppState) {
    if (!linkedDevicesAvailable()) return
    val watcher = appState.deviceLinkRequests
    val notice = watcher.queue.notice
    BlockedLinkRequestNotice(appState, notice?.takeIf { it.blockedSlot != null })
    val request = notice?.takeIf { it.open } ?: return
    val profileName = request.accountRef.takeUnless { it == appState.activeAccountRef }?.let(appState::profileName)
    DeviceLinkRequestBanner(
        repeated = request.repeated,
        profileName = profileName,
        onReview = { watcher.open(request) },
        onNotNow = { watcher.dismiss(request) },
    )
}

/**
 * Says a device is asking to link, to this profile or to [profileName]'s, or warns that a profile's requests are
 * [repeated], above Not now and Review. Screen readers hear it when it appears or turns into the warning.
 */
@Composable
internal fun DeviceLinkRequestBanner(
    repeated: Boolean,
    profileName: String?,
    onReview: () -> Unit,
    onNotNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val text =
        when {
            repeated && profileName != null ->
                stringResource(R.string.link_request_repeated_notice_other_profile, profileName)
            repeated -> stringResource(R.string.link_request_repeated_notice)
            profileName != null -> stringResource(R.string.link_request_notice_other_profile, profileName)
            else -> stringResource(R.string.link_request_notice)
        }
    DeviceLinkNoticeBanner(
        text = if (repeated) stringResource(R.string.link_request_repeated_title) else text,
        detail = text.takeIf { repeated },
        modifier = modifier.testTag(DEVICE_LINK_REQUEST_NOTICE_TAG),
        icon = if (repeated) R.drawable.ic_warning else null,
        announce = true,
    ) {
        TextButton(onClick = onNotNow, modifier = Modifier.testTag(DEVICE_LINK_REQUEST_NOTICE_DISMISS_TAG)) {
            Text(stringResource(R.string.link_request_not_now))
        }
        TextButton(onClick = onReview, modifier = Modifier.testTag(DEVICE_LINK_REQUEST_NOTICE_REVIEW_TAG)) {
            Text(stringResource(R.string.link_request_review))
        }
    }
}

/**
 * The chat list's linked-device notice: [text], after a warning [icon] in the error colour when there is one, above
 * its [actions], which wrap below the text at any width or font size. With a [detail], [text] reads as its title.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeviceLinkNoticeBanner(
    text: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int? = null,
    announce: Boolean = false,
    detail: String? = null,
    actions: (@Composable () -> Unit)? = null,
) {
    val containerColor =
        if (isAmoledSurfaceTheme()) {
            MaterialTheme.colorScheme.surface
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    val border = amoledOutlineBorder()
    val outerModifier =
        modifier
            .fillMaxWidth()
            .padding(
                horizontal = WhiteNoiseSpacing.NoticeHorizontalInset,
                vertical = WhiteNoiseSpacing.NoticeVerticalInset,
            )
    Surface(
        modifier = outerModifier,
        color = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
        border = border,
    ) {
        val columnPadding =
            if (actions != null) {
                Modifier.padding(
                    start = WhiteNoiseSpacing.CompactScreenMargin,
                    top = Dimens.spaceMd,
                    end = Dimens.spaceXs,
                    bottom = Dimens.spaceXs,
                )
            } else {
                Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = Dimens.spaceMd)
            }
        Column(Modifier.fillMaxWidth().then(columnPadding)) {
            DeviceLinkNoticeBody(text, detail, icon, announce, hasActions = actions != null)
            if (actions != null) {
                FlowRow(
                    modifier = Modifier.align(Alignment.End),
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spaceXs, Alignment.End),
                ) { actions() }
            }
        }
    }
}

@Composable
private fun DeviceLinkNoticeBody(
    text: String,
    detail: String?,
    @DrawableRes icon: Int?,
    announce: Boolean,
    hasActions: Boolean,
) {
    val textModifier = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    val rowModifier = if (hasActions) Modifier.fillMaxWidth().padding(end = Dimens.spaceMd) else Modifier.fillMaxWidth()
    Row(
        modifier = rowModifier,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
        verticalAlignment = Alignment.Top,
    ) {
        if (icon != null) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(NoticeIconSize),
            )
        }
        if (detail == null) {
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = textModifier)
        } else {
            Column(textModifier, verticalArrangement = Arrangement.spacedBy(Dimens.spaceXxs)) {
                Text(text, style = MaterialTheme.typography.titleSmall)
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Devices over the whole window. Back closes it, and the chat list's overlay closes before its selected chat opens.
 */
@Composable
internal fun DeviceLinkDevicesWindow(
    appState: WhiteNoiseAppState,
    onClose: () -> Unit,
    onOpenChat: ((ChatListItem) -> Unit)? = null,
) {
    val currentOnClose = rememberUpdatedState(onClose)
    val signInAlerts = appState.signInAlerts
    LaunchedEffect(signInAlerts.devicesRequest, signInAlerts.signInReviewRequest) {
        if (signInAlerts.devicesRequest != null || signInAlerts.signInReviewRequest != null) {
            currentOnClose.value()
        }
    }
    DeviceFullScreenDialog(onDismiss = onClose) {
        LinkedDevicesScreen(
            appState,
            onBack = onClose,
            onOpenChat =
                onOpenChat?.let { openChat ->
                    { chat: ChatListItem ->
                        onClose()
                        openChat(chat)
                    }
                },
            consumeSignInReviewRequest = false,
        )
    }
}

/** How long Link stays disabled after the comparison code first appears, so a tap already under way cannot land. */
internal const val DEVICE_LINK_ARM_DELAY_MS = 1_000L

/**
 * Whether Link may be tapped yet: only once the code has been on screen for [DEVICE_LINK_ARM_DELAY_MS] in this
 * showing of the request. The wait starts again whenever the request is shown again, after closing or a lock.
 */
@Composable
internal fun rememberLinkArmed(
    code: List<DeviceLinkEmojiFfi>,
    codeVisible: Boolean,
): Boolean {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val started = lifecycle.isAtLeast(Lifecycle.State.STARTED)
    var armed by remember(code, started) { mutableStateOf(false) }
    LaunchedEffect(code, codeVisible, started) {
        if (code.isNotEmpty() && codeVisible && started) {
            delay(DEVICE_LINK_ARM_DELAY_MS)
            armed = true
        }
    }
    return armed
}

/** Whether a touch that went down at [downUptimeMs] began before the window was shown at [shownUptimeMs]. */
internal fun touchBeganBefore(
    downUptimeMs: Long,
    shownUptimeMs: Long,
): Boolean = downUptimeMs < shownUptimeMs

/** When this content was first composed, on the [SystemClock.uptimeMillis] clock that touch events carry. */
@Composable
internal fun rememberShownUptime(): Long = remember { SystemClock.uptimeMillis() }

/**
 * Consumes, before any child sees it, each gesture whose first touch went down before [shownUptimeMs], so a tap or
 * press begun on the screen below never reaches a button of the request that appeared under it. Later touches pass
 * through untouched.
 */
internal fun Modifier.ignoringTouchesBefore(shownUptimeMs: Long): Modifier =
    pointerInput(shownUptimeMs) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!touchBeganBefore(down.uptimeMillis, shownUptimeMs)) return@awaitEachGesture
            down.consume()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }

/**
 * The step for a request whose profile had repeated requests: it warns that someone may have the key and offers no
 * Link and no code to compare. Review devices opens the account's devices; Don't link declines this request. A
 * request already being linked or settled keeps its own step, since its answer was already given.
 */
internal fun repeatedLinkRequestStep(state: DeviceLinkPromptStateFfi): DeviceLinkStep? =
    if (state.isOpen() && state != DeviceLinkPromptStateFfi.Linking) {
        DeviceLinkStep(
            title = R.string.link_request_repeated_title,
            detail = R.string.link_request_repeated_detail,
            primary = DeviceLinkAction.ReviewDevices,
            secondary = DeviceLinkAction.DontLink,
        )
    } else {
        null
    }

/**
 * Switches to [request]'s profile before refreshing a link request on another profile; if the switch fails, closes
 * only [request] if it is still presented so a late failure never dismisses a newer request.
 */
internal suspend fun reviewLinkRequestOnOtherProfile(
    watcher: DeviceLinkRequestWatcher,
    request: DeviceLinkRequest,
    accounts: () -> List<String>,
    activateAccount: suspend (String) -> Boolean,
) {
    if (activateAccount(request.accountRef)) {
        watcher.refresh(accounts())
    } else {
        watcher.closeIfPresented(request)
    }
}
