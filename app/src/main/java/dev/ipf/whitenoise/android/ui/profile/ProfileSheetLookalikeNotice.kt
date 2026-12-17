package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.state.LookalikeMatchRequest
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.dismissLookalikeWarning
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatErrorCard
import dev.ipf.whitenoise.android.ui.chats.newchat.StartChatErrorUiState
import dev.ipf.whitenoise.android.ui.common.LookalikeWarningBanner
import dev.ipf.whitenoise.android.ui.common.isOfficialOrBrandImpersonator
import dev.ipf.whitenoise.android.ui.common.rememberLookalikeMatch
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Target identity inputs evaluated for a profile-sheet lookalike warning. */
@Stable
internal data class ProfileSheetLookalikeTarget(
    val targetHex: String?,
    val targetIsSelf: Boolean,
    val candidateLabels: List<String>,
    val nip05: String?,
)

/** Chat-start error state and callbacks rendered below the profile identity block. */
@Stable
internal data class ProfileSheetChatErrorActions(
    val startChatError: StartChatErrorUiState?,
    val onRetryChat: (String?) -> Unit,
    val onInviteChat: () -> Unit,
    val onCopyError: (String) -> Unit,
)

/** Renders lookalike impersonation warnings and any chat-start error below the profile identity block. */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileSheetStatusBanners(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    target: ProfileSheetLookalikeTarget,
    errors: ProfileSheetChatErrorActions,
) {
    val targetHex = target.targetHex?.takeUnless { target.targetIsSelf }
    if (targetHex != null) {
        dev.ipf.whitenoise.android.ui.common
            .PeerKeyWarning(appState, accountRef, peer = targetHex)
    }
    val brandTrustHandled =
        isOfficialOrBrandImpersonator(targetHex, target.candidateLabels.firstOrNull(), target.nip05)
    val lookalikeMatch =
        if (targetHex != null && !brandTrustHandled) {
            rememberLookalikeMatch(
                LookalikeMatchRequest(
                    appState = appState,
                    accountRef = accountRef,
                    candidateHex = targetHex,
                    candidateLabels = target.candidateLabels,
                    candidateNip05 = target.nip05,
                ),
            )
        } else {
            null
        }
    lookalikeMatch?.let { match ->
        LookalikeWarningBanner(
            match = match,
            modifier =
                Modifier.padding(
                    horizontal = WhiteNoiseSpacing.CompactScreenMargin,
                    vertical = WhiteNoiseSpacing.Related,
                ),
            onDismiss = {
                appState.dismissLookalikeWarning(
                    accountRef = accountRef,
                    candidateHex = targetHex,
                    matchedHex = match.matchedAccountIdHex,
                )
            },
        )
    }
    errors.startChatError?.let { error ->
        StartChatErrorCard(
            error = error,
            onRetry = { errors.onRetryChat(error.retryGroupIdHex) },
            onInvite = errors.onInviteChat,
            onCopy = errors.onCopyError,
        )
    }
}
