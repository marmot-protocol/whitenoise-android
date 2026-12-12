package dev.ipf.whitenoise.android.ui

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.ChatLinkParse
import dev.ipf.whitenoise.android.core.SensitiveQrUriGuard
import dev.ipf.whitenoise.android.notifications.InboundRouteGenerations
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ProductObservation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.recordProductObservation

/** Whether this inbound payload replaces the shell with the root loading screen: any link except a chat link. */
internal fun String?.showsRootLoading(): Boolean = this != null && !ChatLink.isChatLink(this)

/** Returns an anti-phishing notice resource when [payload] targets a reserved privileged app URI, or null otherwise. */
@StringRes
internal fun inboundPrivilegedLinkWarningRes(payload: String): Int? =
    if (SensitiveQrUriGuard.isReservedPrivilegedUri(payload)) {
        R.string.toast_blocked_privileged_link
    } else {
        null
    }

/** Settles the Activity's current link after startup and reports unsupported links once. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun InboundLinkEffect(
    inboundProfilePayload: String?,
    appState: WhiteNoiseAppState,
    profileEntryTicket: Long?,
    onProfilePayloadHandled: (String) -> Unit,
    onChatLinkResolved: (String?, NotificationTarget?) -> Unit,
    showChatLinkOutcome: (ChatLinkOutcome) -> Unit,
    routeGenerations: InboundRouteGenerations? = null,
) {
    // The delivery this link arrived with. A newer route or in-app link moves the generation on, and a repeated
    // delivery of the same link restarts the lookup under its own ID (#4186).
    val acceptedAt = routeGenerations?.linkRequestId
    LaunchedEffect(
        inboundProfilePayload,
        acceptedAt,
        appState.phase,
        appState.appLock.screenVisible,
        appState.appLock.evaluationPending,
    ) {
        val payload = inboundProfilePayload ?: return@LaunchedEffect
        if (appState.phase != AppPhase.Ready) return@LaunchedEffect
        val chatLink = ChatLink.parse(payload)
        if (chatLink != ChatLinkParse.NotChatLink) {
            // A chat link reads which accounts hold the chat and may say so; neither happens under app lock (#3658).
            // A key change cancels this read, so a late result cannot act on a newer link or a locked app.
            if (appState.appLock.screenVisible || appState.appLock.evaluationPending) return@LaunchedEffect
            // A route or link accepted while this read ran wins, and this link is only consumed (#4186).
            val resolved = resolveChatLinkOutcome(chatLink, appState)
            val outcome = resolved.ifStillCurrent(routeGenerations, acceptedAt)
            outcome?.let(showChatLinkOutcome)
            // A newer delivery of this link restarted the lookup, and that lookup acknowledges it.
            if (routeGenerations?.linkRequestId != acceptedAt) return@LaunchedEffect
            onProfilePayloadHandled(payload)
            // A settled link stays consumed, so a recreated Activity does not look it up again.
            routeGenerations?.settleLink(payload)
            return@LaunchedEffect onChatLinkResolved(payload, (outcome as? ChatLinkOutcome.Open)?.target)
        }
        val privilegedWarning = inboundPrivilegedLinkWarningRes(payload)
        when {
            privilegedWarning != null -> appState.present(privilegedWarning)
            appState.presentProfilePayload(payload) ->
                appState.recordProductObservation(ProductObservation.PROFILE_ENTRY, profileEntryTicket)
            else -> appState.present(R.string.toast_unsupported_link)
        }
        routeGenerations?.settleLink(payload)
        onProfilePayloadHandled(payload)
    }
}
