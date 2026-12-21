package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.search.GlobalSearchContentFilterSelection
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.search.GlobalSearchDateFilterSelection
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.notificationProfiles
import dev.ipf.whitenoise.android.state.updateAccountUnreadCount
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_SEARCH_FILTERS_ACTION_TAG
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.ConnectivityBannerState
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchChatFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchFilterControlsRow
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchSenderFilter
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import dev.ipf.whitenoise.android.ui.chats.NOTIFICATION_PROFILE_QUICK_ACTION_TAG
import dev.ipf.whitenoise.android.updates.AppUpdateInfo
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListTopBarScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun oneAccountConnectingDark() {
        render(accountCount = 1, dark = true, amoled = false)
        capture("chat_list_top_bar_one_account_connecting_dark.png")
    }

    @Test fun oneAccountOfflineDark() {
        render(accountCount = 1, dark = true, amoled = false, connectivityState = ConnectivityBannerState.Offline)
        capture("chat_list_top_bar_one_account_offline_dark.png")
    }

    @Test fun oneAccountCatchingUpDark() {
        render(accountCount = 1, dark = true, amoled = false, connectivityState = ConnectivityBannerState.CatchingUp)
        capture("chat_list_top_bar_one_account_catching_up_dark.png")
    }

    @Test fun oneAccountCatchingUpLight() {
        render(accountCount = 1, dark = false, amoled = false, connectivityState = ConnectivityBannerState.CatchingUp)
        capture("chat_list_top_bar_one_account_catching_up_light.png")
    }

    @Test fun oneAccountCatchingUpAmoled() {
        render(accountCount = 1, dark = true, amoled = true, connectivityState = ConnectivityBannerState.CatchingUp)
        capture("chat_list_top_bar_one_account_catching_up_amoled.png")
    }

    @Test fun oneAccountConnectedDark() {
        render(accountCount = 1, dark = true, amoled = false, connectivityState = ConnectivityBannerState.JustConnected)
        capture("chat_list_top_bar_one_account_connected_dark.png")
    }

    @Test fun threeAccountsOfflineAmoled() {
        render(accountCount = 3, dark = true, amoled = true, connectivityState = ConnectivityBannerState.Offline)
        capture("chat_list_top_bar_three_accounts_offline_amoled.png")
    }

    @Test fun threeAccountsCatchingUpRtlLargeText() {
        render(
            accountCount = 3,
            look = ShotsLook(darkTheme = true, rtl = true, fontScale = 2f),
            connectivityState = ConnectivityBannerState.CatchingUp,
        )
        capture("chat_list_top_bar_three_accounts_catching_up_rtl_large_text.png")
    }

    @Test fun searchFiltersActionLight() {
        renderSearch(ShotsLook(), filterActionWithCount = true)
        capture("chat_list_top_bar_search_filters_light.png")
    }

    /** Active search filter chips reflow at 200 % text. */
    @Test fun searchActiveChipsLargeText() {
        renderSearch(ShotsLook(fontScale = 2f), withActiveFilters = true)
        capture("chat_list_top_bar_search_active_chips_large_text.png")
    }

    @Test
    @Config(sdk = [36], qualifiers = "w240dp-h780dp-mdpi")
    fun searchActiveChipsNarrowWidth() {
        renderSearch(ShotsLook(), withActiveFilters = true, width = 240.dp)
        capture("chat_list_top_bar_search_active_chips_narrow.png")
    }

    @Test fun threeAccountsAdjacentUnreadLight() =
        captureUnreadAccounts(
            "chat_list_top_bar_three_accounts_adjacent_unread_light.png",
            accountCount = 3,
            unreadAccountRefs = setOf("account-2", "account-3"),
        )

    @Test fun threeAccountsAdjacentUnreadDark() =
        captureUnreadAccounts(
            "chat_list_top_bar_three_accounts_adjacent_unread_dark.png",
            accountCount = 3,
            look = ShotsLook(darkTheme = true),
            unreadAccountRefs = setOf("account-2", "account-3"),
        )

    @Test fun threeAccountsAdjacentUnreadAmoled() =
        captureUnreadAccounts(
            "chat_list_top_bar_three_accounts_adjacent_unread_amoled.png",
            accountCount = 3,
            look = ShotsLook(darkTheme = true, amoled = true),
            unreadAccountRefs = setOf("account-2", "account-3"),
        )

    @Test fun activeAccountUnreadLight() =
        captureUnreadAccounts(
            "chat_list_top_bar_active_account_unread_light.png",
            accountCount = 2,
            unreadAccountRefs = setOf("personal"),
        )

    @Test fun overflowUnreadLight() =
        captureUnreadAccounts(
            "chat_list_top_bar_overflow_unread_light.png",
            accountCount = 5,
            unreadAccountRefs = setOf("account-4"),
        )

    @Test fun threeAccountsAdjacentUnreadRtl() =
        captureUnreadAccounts(
            "chat_list_top_bar_three_accounts_adjacent_unread_rtl.png",
            accountCount = 3,
            look = ShotsLook(rtl = true),
            unreadAccountRefs = setOf("account-2", "account-3"),
        )

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h780dp-mdpi")
    fun profileQuickActionOffWithUpdate() {
        renderProfileQuickAction(active = false)
        capture("chat_list_top_bar_profile_off.png")
    }

    @Test fun profileQuickActionOnWithUpdate() {
        renderProfileQuickAction(active = true)
        capture("chat_list_top_bar_profile_on.png")
    }

    private fun capture(fileName: String) {
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$fileName")
    }

    private fun captureUnreadAccounts(
        fileName: String,
        accountCount: Int,
        unreadAccountRefs: Set<String>,
        look: ShotsLook = ShotsLook(),
    ) {
        composeRule.setScaledSurface(look) {
            Box(modifier = Modifier.fillMaxWidth().testTag(TAG)) {
                val state =
                    remember {
                        testAppState(accountCount).also { s ->
                            unreadAccountRefs.forEach { ref -> s.updateAccountUnreadCount(ref, 1uL) }
                        }
                    }
                InertChatListTopBar(appState = state, connectivityState = ConnectivityBannerState.Hidden)
            }
        }
        capture(fileName)
    }

    private fun renderProfileQuickAction(active: Boolean) {
        val appState = testAppState(accountCount = 3)
        val profile = NotificationProfile("screenshot-focus", "Focus", emptySet(), false, null, 0L)
        check(appState.notificationProfiles.save(profile))
        check(appState.notificationProfiles.setShowInChatList(true))
        if (active) check(appState.notificationProfiles.turnOn(profile.id, untilMs = null))
        render(
            accountCount = 3,
            dark = active,
            amoled = false,
            appState = appState,
            updateInfo = AppUpdateInfo("2026.1.1", "2026.1.2", null, null, 1),
        )
        composeRule.onNodeWithTag(NOTIFICATION_PROFILE_QUICK_ACTION_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("appUpdate.openSettings").assertIsDisplayed()
    }

    private fun render(
        accountCount: Int,
        dark: Boolean,
        amoled: Boolean,
        connectivityState: ConnectivityBannerState = ConnectivityBannerState.Connecting,
        appState: WhiteNoiseAppState? = null,
        updateInfo: AppUpdateInfo? = null,
    ) {
        render(
            accountCount = accountCount,
            look = ShotsLook(darkTheme = dark, amoled = amoled),
            connectivityState = connectivityState,
            appState = appState,
            updateInfo = updateInfo,
        )
    }

    private fun render(
        accountCount: Int,
        look: ShotsLook,
        connectivityState: ConnectivityBannerState = ConnectivityBannerState.Connecting,
        appState: WhiteNoiseAppState? = null,
        updateInfo: AppUpdateInfo? = null,
    ) {
        composeRule.setScaledSurface(look) {
            Box(modifier = Modifier.fillMaxWidth().testTag(TAG)) {
                val state = appState ?: remember { testAppState(accountCount) }
                InertChatListTopBar(
                    appState = state,
                    updateInfo = updateInfo ?: state.appUpdateInfo,
                    selfUpdateEnabled = updateInfo != null || BuildConfig.SELF_UPDATE_ENABLED,
                    connectivityState = connectivityState,
                )
            }
        }
    }

    private fun screenshotSearchState(
        withActiveFilters: Boolean,
        filterActionWithCount: Boolean,
    ): GlobalSearchState =
        GlobalSearchState(
            isOpen = true,
            query = if (withActiveFilters) "needle" else "search",
            chatFilters =
                if (withActiveFilters) setOf(GlobalSearchChatFilter("shell-chat-alice", "Alice")) else emptySet(),
            senderFilters =
                if (withActiveFilters) setOf(GlobalSearchSenderFilter("shell-npub-bob", "Bob")) else emptySet(),
            dateFilterSelection =
                when {
                    withActiveFilters -> GlobalSearchDateFilterSelection.Today
                    filterActionWithCount -> GlobalSearchDateFilterSelection.Last7Days
                    else -> GlobalSearchDateFilterSelection.AnyTime
                },
            contentFilterSelection =
                when {
                    withActiveFilters ->
                        GlobalSearchContentFilterSelection(
                            setOf(GlobalSearchContentKind.IMAGES_VIDEO, GlobalSearchContentKind.LINKS),
                        )
                    filterActionWithCount ->
                        GlobalSearchContentFilterSelection(setOf(GlobalSearchContentKind.TEXT))
                    else -> GlobalSearchContentFilterSelection.EMPTY
                },
        )

    private fun renderSearch(
        look: ShotsLook,
        withActiveFilters: Boolean = false,
        filterActionWithCount: Boolean = false,
        width: Dp = 360.dp,
    ) {
        val searchState = screenshotSearchState(withActiveFilters, filterActionWithCount)
        composeRule.setScaledSurface(look) {
            Column(modifier = Modifier.width(width).testTag(TAG)) {
                InertChatListTopBar(
                    appState = remember { testAppState(1) },
                    searchState = searchState,
                    connectivityState = ConnectivityBannerState.Hidden,
                )
                GlobalSearchFilterControlsRow(state = searchState, onRemoveFilter = {}, onClearAll = {})
            }
        }
        composeRule.onNodeWithTag(CHAT_LIST_SEARCH_FILTERS_ACTION_TAG).assertExists()
    }

    @Composable
    private fun InertChatListTopBar(
        appState: WhiteNoiseAppState,
        connectivityState: ConnectivityBannerState,
        updateInfo: AppUpdateInfo = appState.appUpdateInfo,
        selfUpdateEnabled: Boolean = BuildConfig.SELF_UPDATE_ENABLED,
        searchState: GlobalSearchState? = null,
    ) {
        if (searchState != null) {
            ChatListTopBar(
                appState = appState,
                searchOpen = searchState.isOpen,
                searchQuery = searchState.query,
                searchFocusRequester = remember { FocusRequester() },
                onSearchQueryChange = {},
                onSearchOpen = {},
                onSearchClose = {},
                onMic = {},
                onOpenSettings = {},
                onSwitchAccount = {},
                connectivityState = connectivityState,
                searchFilterState = searchState,
                onSearchFilterCategory = {},
            )
        } else {
            ChatListTopBar(
                appState = appState,
                updateInfo = updateInfo,
                selfUpdateEnabled = selfUpdateEnabled,
                searchOpen = false,
                searchQuery = "",
                searchFocusRequester = remember { FocusRequester() },
                onSearchQueryChange = {},
                onSearchOpen = {},
                onSearchClose = {},
                onMic = {},
                onOpenSettings = {},
                onSwitchAccount = {},
                connectivityState = connectivityState,
            )
        }
    }

    private fun testAppState(accountCount: Int): WhiteNoiseAppState =
        ShotsFixtures.appState(
            context = context,
            accounts =
                (1..accountCount).map { index ->
                    ShotsFixtures.account(
                        if (index == 1) "personal" else "account-$index",
                        index.toString(16).padStart(2, '0').repeat(32),
                    )
                },
            activeAccountRef = "personal",
        )

    private companion object {
        const val TAG = "chat-list-top-bar-screenshot"
    }
}
