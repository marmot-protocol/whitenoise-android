package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.ProvideLookalikeRows
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** AI Agents and the pages it opens: the key review and one agent, whose public key is [arg]. */
@Composable
internal fun AiAgentsDetailRoute(
    appState: WhiteNoiseAppState,
    detail: SettingsDetail,
    arg: String?,
    onOpenChat: (ChatListItem) -> Unit,
    onDetailChange: (SettingsDetail) -> Unit,
    onOpenItem: (SettingsDetail, String) -> Unit,
    onBack: () -> Unit,
) {
    ProvideLookalikeRows(appState) {
        when (detail) {
            SettingsDetail.AgentKeyReview -> AgentKeyReviewRoute(appState, onBack = onBack)
            SettingsDetail.AgentDetails -> AgentDetailsRoute(appState, arg, onOpenChat, onBack)
            else ->
                AiAgentsScreen(
                    appState = appState,
                    onBack = onBack,
                    agents = rememberAgentsSection(appState) { onOpenItem(SettingsDetail.AgentDetails, it) },
                    onReviewKey = { onDetailChange(SettingsDetail.AgentKeyReview) },
                )
        }
    }
}
