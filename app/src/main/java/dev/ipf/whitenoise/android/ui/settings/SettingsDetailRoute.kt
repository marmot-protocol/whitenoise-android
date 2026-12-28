package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.profile.ProfileEditScreen

/**
 * Every Settings detail destination; each returns through [onBack] to the page that opened it. [arg] is the item a
 * one-item page shows, and [onOpenItem] opens such a page for an item.
 */
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun SettingsDetailRoute(
    appState: WhiteNoiseAppState,
    detail: SettingsDetail,
    arg: String?,
    onOpenSupportChat: (ChatListItem) -> Unit,
    onOpenDiagnostics: () -> Unit,
    onDetailChange: (SettingsDetail?) -> Unit,
    onOpenItem: (SettingsDetail, String) -> Unit,
    onBack: () -> Unit,
    openProfilePictureActionsOnEntry: Boolean,
    onProfilePictureActionsOpened: () -> Unit,
    relayReview: List<RelayListChange>?,
) {
    val signedIn = LocalFirstRunSettings.current == null
    when (detail) {
        SettingsDetail.ShareConnect -> ShareConnectScreen(appState, onBack = onBack)
        SettingsDetail.Account -> AccountScreen(appState, onBack = onBack, onOpenDetail = onDetailChange)
        SettingsDetail.Chats -> ChatsScreen(appState, onBack = onBack, onOpenDetail = onDetailChange)
        SettingsDetail.VoiceLanguage -> VoiceLanguageScreen(appState, onBack, onDetailChange)
        SettingsDetail.HelpSupport -> HelpSupportScreen(appState, onBack, onDetailChange)
        SettingsDetail.Appearance ->
            AppearanceScreen(
                appState = appState,
                onBack = onBack,
                onOpenActionColor = if (signedIn) ({ onDetailChange(SettingsDetail.ActionColor) }) else null,
                onOpenChatBubbleColors = if (signedIn) ({ onDetailChange(SettingsDetail.ChatBubbleColors) }) else null,
            )
        SettingsDetail.Composer -> ComposerSettingsScreen(appState, onBack = onBack)
        SettingsDetail.ChatHeader -> ChatHeaderSettingsScreen(appState, onBack = onBack)
        SettingsDetail.ActionColor -> ActionColorScreen(appState, onBack = onBack)
        SettingsDetail.ChatBubbleColors -> ChatBubbleColorsScreen(appState, onBack = onBack)
        SettingsDetail.Language -> LanguageScreen(appState, onBack = onBack)
        SettingsDetail.CustomEmoji ->
            CustomEmojiScreen(appState, onOpenSets = { onDetailChange(SettingsDetail.EmojiSets) }, onBack = onBack)
        SettingsDetail.EmojiSets ->
            EmojiSetsScreen(
                appState,
                onBack = onBack,
                onOpenPreview = { onOpenItem(SettingsDetail.EmojiSetPreview, it) },
            )
        SettingsDetail.EmojiSetPreview -> EmojiSetsScreen(appState, onBack = onBack, previewCoordinate = arg)
        SettingsDetail.Data ->
            DataUsageDetailRoute(appState, onBack = onBack, onDetailChange = onDetailChange)
        SettingsDetail.TrustedPeople -> TrustedPeopleScreen(appState, onBack = onBack)
        SettingsDetail.ManageStorage ->
            ManageStorageScreen(
                appState,
                onBack = onBack,
                onOpenList = { onOpenItem(SettingsDetail.StoredAttachments, it) },
            )
        SettingsDetail.StoredAttachments -> ManageStorageScreen(appState, onBack = onBack, openList = arg)
        SettingsDetail.Profile ->
            ProfileEditScreen(
                appState = appState,
                onBack = onBack,
                openPictureActionsOnEntry = openProfilePictureActionsOnEntry,
                onPictureActionsOpened = onProfilePictureActionsOpened,
            )
        SettingsDetail.AccountKeys -> AccountKeysScreen(appState, onBack = onBack)
        SettingsDetail.Relays, SettingsDetail.SupportRelays ->
            RelaysScreen(
                appState,
                onBack = onBack,
                destination = detail,
                onOpenRelay = { onOpenItem(SettingsDetail.RelayDetails, it) },
                review = relayReview.takeIf { detail == SettingsDetail.Relays },
            )
        SettingsDetail.RelayDetails -> RelaysScreen(appState, onBack = onBack, selectedUrl = arg)
        SettingsDetail.Support ->
            SupportScreen(
                appState = appState,
                onBack = onBack,
                onOpenSupportChat = onOpenSupportChat,
                onRelays = { onDetailChange(SettingsDetail.SupportRelays) },
            )
        SettingsDetail.KeyPackages -> KeyPackagesScreen(appState, onBack = onBack)
        SettingsDetail.QuarantinedGroups -> {
            if (appState.developerMode) {
                QuarantinedGroupsScreen(appState, onBack = onBack)
            } else {
                LaunchedEffect(detail) { onBack() }
            }
        }
        SettingsDetail.Notifications ->
            NotificationsScreen(
                appState,
                onBack = onBack,
                onOpenSounds = { onDetailChange(SettingsDetail.NotificationSounds) },
                onOpenDelivery = { onDetailChange(SettingsDetail.NotificationDelivery) },
                onOpenProfiles = { onDetailChange(SettingsDetail.NotificationProfiles) },
            )
        SettingsDetail.NotificationProfiles -> NotificationProfilesScreen(appState, onBack = onBack)
        SettingsDetail.NotificationSounds -> NotificationSoundsScreen(appState, onBack = onBack)
        SettingsDetail.NotificationDelivery -> NotificationDeliveryScreen(appState, onBack = onBack)
        SettingsDetail.DevicePrivacy,
        SettingsDetail.NetworkProxy,
        SettingsDetail.BlockedUsers,
        SettingsDetail.DiagnosticsImprovements,
        -> PrivacySettingsDetailRoute(appState, detail, onDetailChange, onBack)
        SettingsDetail.AiAgents -> AiAgentsScreen(appState, onBack) { onDetailChange(SettingsDetail.AgentKeyReview) }
        SettingsDetail.AgentKeyReview -> AgentKeyReviewRoute(appState, onBack = onBack)
        SettingsDetail.Donate -> DonateScreen(onBack = onBack)
        SettingsDetail.VoiceNotes -> VoiceNoteSettingsScreen(appState, onBack)
        SettingsDetail.TextToSpeech -> TextToSpeechScreen(appState, onBack = onBack)
        SettingsDetail.Translation -> TranslationSettingsScreen(appState, onBack = onBack)
        SettingsDetail.Dictation -> DictationSettingsScreen(appState, onBack = onBack)
        SettingsDetail.Gestures -> GestureSettingsScreen(appState, onBack = onBack)
        SettingsDetail.ChatFolders -> ChatFoldersScreen(appState, onBack = onBack)
        SettingsDetail.LearnWhiteNoise -> LearnWhiteNoiseRoute(onBack, onDetailChange)
        SettingsDetail.Help ->
            HelpScreen(onBack, { onDetailChange(SettingsDetail.BugReport) }) { onDetailChange(SettingsDetail.About) }
        SettingsDetail.BugReport -> BugReportScreen(onBack = onBack)
        SettingsDetail.About ->
            AboutScreen(
                appState = appState,
                onOpenDeveloper = { onDetailChange(SettingsDetail.Developer) },
                onOpenLicenses = { onDetailChange(SettingsDetail.Licenses) },
                versionName = BuildConfig.VERSION_NAME,
                buildNumber = BuildConfig.VERSION_CODE.toString(),
                mdkShortSha = BuildConfig.MDK_SHORT_SHA,
                onBack = onBack,
            )
        SettingsDetail.Licenses ->
            OpenSourceLicensesScreen(onBack = onBack, onSelect = { onOpenItem(SettingsDetail.LicenseNotice, it.id) })
        SettingsDetail.LicenseNotice -> OpenSourceLicensesScreen(onBack = onBack, selectedId = arg)
        SettingsDetail.LinkedDevices -> LinkedDevicesRoute(appState, onBack = onBack, onOpenChat = onOpenSupportChat)
        SettingsDetail.ChatDefaults -> ChatDefaultsScreen(appState, onBack = onBack)
        SettingsDetail.Developer ->
            DeveloperScreen(
                appState = appState,
                onBack = onBack,
                onOpenDiagnostics = onOpenDiagnostics,
                onOpenKeyPackages = { onDetailChange(SettingsDetail.KeyPackages) },
                onOpenQuarantinedGroups = { onDetailChange(SettingsDetail.QuarantinedGroups) },
                onOpenDemoChat = onOpenSupportChat,
            )
    }
}

/** Routes Privacy & security and its child destinations (`NetworkProxy`, `BlockedUsers`, `DiagnosticsImprovements`). */
@Composable
private fun PrivacySettingsDetailRoute(
    appState: WhiteNoiseAppState,
    detail: SettingsDetail,
    onDetailChange: (SettingsDetail?) -> Unit,
    onBack: () -> Unit,
) {
    when (detail) {
        SettingsDetail.DevicePrivacy ->
            DevicePrivacyScreen(
                appState,
                onBack = onBack,
                onOpenDiagnostics = { onDetailChange(SettingsDetail.DiagnosticsImprovements) },
                onOpenBlockedUsers = { onDetailChange(SettingsDetail.BlockedUsers) },
                onOpenNetworkProxy = { onDetailChange(SettingsDetail.NetworkProxy) },
            )
        SettingsDetail.NetworkProxy -> NetworkProxyScreen(appState, onBack = onBack)
        SettingsDetail.BlockedUsers -> BlockedUsersScreen(appState, onBack = onBack)
        SettingsDetail.DiagnosticsImprovements -> DiagnosticsImprovementsScreen(appState, onBack = onBack)
        else -> Unit
    }
}
