package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellPlaybackHost

/**
 * The shell entries for [section] above the chat list, built from the Settings pages as the stack holds them, so Back
 * retraces the pages that were actually opened (#4095). Diagnostics sits above the Settings page it was opened from.
 */
internal fun settingsSectionEntries(
    section: MainSection,
    settingsStack: List<ShellRoute.Settings>,
): List<ShellRoute> =
    when (section) {
        MainSection.Chats -> emptyList()
        MainSection.Settings -> settingsStack
        MainSection.Diagnostics -> settingsStack + ShellRoute.Diagnostics
    }

/**
 * The event that moves Settings to [next], the full stack the Settings screen asks for: its top page and argument,
 * with the pages between home and that top as the real opener chain.
 */
internal fun settingsStackChange(next: List<ShellRoute.Settings>): ShellNavEvent.ChangeSettingsDetail {
    val top = next.last()
    return ShellNavEvent.ChangeSettingsDetail(top.detail, top.arg, next.drop(1).dropLast(1))
}

/** Both Settings and Support can open the same relay list and reuse the same relay detail route. */
internal fun relayRecoverySettingsDetail(parents: List<ShellRoute.Settings>?): SettingsDetail =
    parents?.lastOrNull { it.detail == SettingsDetail.Relays || it.detail == SettingsDetail.SupportRelays }?.detail
        ?: SettingsDetail.Relays

/** Opens Relays only after the current Settings editor yields, with its real opener chain for Back. */
internal fun ShellPlaybackHost.openRelayRecoveryAfterEditorExit(
    holder: MainShellStateHolder,
    originStillCurrent: () -> Boolean,
    navigate: (List<ShellRoute.Settings>?) -> Unit,
) {
    val navigator = holder.shellNavigator
    val destinationRevision = navigator.destinationRevision
    val account = appState.activeAccountRef
    val runtime = appState.runtimeGeneration
    var navigated = false
    runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { discard ->
        val routeStillOwnsRequest = navigator.destinationRevision == destinationRevision && originStillCurrent()
        val accountStillOwnsRequest = account == appState.activeAccountRef && runtime == appState.runtimeGeneration
        val ownsRequest = routeStillOwnsRequest && accountStillOwnsRequest
        val privacyBlocksNavigation =
            appState.appLock.screenVisible || appState.signOutInProgress || appState.wipeInProgress
        if (!navigated && ownsRequest && !privacyBlocksNavigation) {
            navigated = true
            discard()
            navigate(holder.sectionState.settingsStack.takeIf { it.isNotEmpty() })
        }
    }
}
