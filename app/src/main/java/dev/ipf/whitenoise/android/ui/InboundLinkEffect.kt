package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.core.ChatLinkParse
import dev.ipf.whitenoise.android.core.PersonalInviteLink
import dev.ipf.whitenoise.android.notifications.InboundRouteGenerations
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ProductObservation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.recordProductObservation

/** Whether this inbound payload replaces the shell with the root loading screen: any link except a chat link. */
internal fun String?.showsRootLoading(): Boolean = this != null && !ChatLink.isChatLink(this)

internal fun personalInviteCancellation(
    payload: String?,
    onProfilePayloadHandled: (String) -> Unit,
): () -> Unit =
    {
        payload?.takeIf(PersonalInviteLink::isInviteUrl)?.let(onProfilePayloadHandled)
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
    personalInviteAccountRef: String? = null,
    routeGenerations: InboundRouteGenerations? = null,
) {
    // The delivery this link arrived with. A newer route or in-app link moves the generation on, and a repeated
    // delivery of the same link restarts the lookup under its own ID (#4186).
    val acceptedAt = routeGenerations?.linkRequestId
    val personalInvite = inboundProfilePayload?.let(PersonalInviteLink::isInviteUrl) == true
    val inviteAccount = appState.activeAccountRef.takeIf { personalInvite }
    val inviteSetupOpen =
        personalInvite && (appState.accountSetup.controller != null || appState.profileSignUpForPresentation != null)
    LaunchedEffect(
        inboundProfilePayload,
        acceptedAt,
        appState.phase,
        appState.appLock.screenVisible,
        appState.appLock.evaluationPending,
        inviteAccount,
        inviteSetupOpen,
        personalInviteAccountRef,
    ) {
        val payload = inboundProfilePayload ?: return@LaunchedEffect
        if (personalInvite) {
            if (settlePersonalInvite(payload, appState, personalInviteAccountRef, inviteSetupOpen)) {
                onProfilePayloadHandled(payload)
            }
            return@LaunchedEffect
        }
        if (appState.phase != AppPhase.Ready) return@LaunchedEffect
        val chatLink = ChatLink.parse(payload)
        if (chatLink != ChatLinkParse.NotChatLink) {
            // A chat link reads which accounts hold the chat and may say so; neither happens under app lock (#3658).
            // A key change cancels this read, so a late result cannot act on a newer link or a locked app.
            if (appState.appLock.screenVisible || appState.appLock.evaluationPending) return@LaunchedEffect
            // A route or link accepted while this read ran wins, and this link is only consumed (#4186).
            val resolved = resolveChatLinkOutcome(chatLink, appState, confirmAccountSwitch = true)
            val outcome = resolved.ifStillCurrent(routeGenerations, acceptedAt)
            outcome?.let(showChatLinkOutcome)
            // A newer delivery of this link restarted the lookup, and that lookup acknowledges it.
            if (routeGenerations?.linkRequestId != acceptedAt) return@LaunchedEffect
            onProfilePayloadHandled(payload)
            // A settled link stays consumed, so a recreated Activity does not look it up again.
            routeGenerations?.settleLink(payload)
            return@LaunchedEffect onChatLinkResolved(payload, (outcome as? ChatLinkOutcome.Open)?.target)
        }
        if (appState.presentProfilePayload(payload)) {
            appState.recordProductObservation(ProductObservation.PROFILE_ENTRY, profileEntryTicket)
        } else {
            appState.present(R.string.toast_unsupported_link)
        }
        routeGenerations?.settleLink(payload)
        onProfilePayloadHandled(payload)
    }
}

/** Returns true once the pending invitation was presented, rejected or discarded after an account change. */
private fun settlePersonalInvite(
    payload: String,
    appState: WhiteNoiseAppState,
    receivingAccount: String?,
    setupOpen: Boolean,
): Boolean {
    val activeAccount = appState.activeAccountRef
    return when {
        appState.phase == AppPhase.Bootstrapping -> false
        receivingAccount != null && activeAccount != receivingAccount -> true
        appState.phase != AppPhase.Ready || activeAccount == null || setupOpen -> false
        appState.appLock.screenVisible || appState.appLock.evaluationPending -> false
        else -> {
            if (!appState.presentProfilePayload(payload)) appState.present(R.string.toast_unsupported_link)
            true
        }
    }
}
