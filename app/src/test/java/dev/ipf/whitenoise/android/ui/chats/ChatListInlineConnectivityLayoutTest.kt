package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateQuickAccountSwitching
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val CHAT_LIST_TOP_BAR_TAG = "chat-list-top-bar"
private const val QUICK_SWITCH_TAG = CHAT_LIST_OTHER_ACCOUNT_AVATARS_TAG
private const val CHAT_LIST_CONTENT_ANCHOR_TAG = "chat-list-content-anchor"

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListInlineConnectivityLayoutTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun connectingAndJustConnectedDoNotShiftContentBelowTopBar() {
        val connectivityState = mutableStateOf(ConnectivityBannerState.Hidden)
        composeRule.setUiOtherContent {
            ChatListTopBarConnectivityHarness(
                connectivityState = connectivityState.value,
                appState = remember { testAppState() },
            )
        }
        composeRule.waitForIdle()
        val hiddenY = contentAnchorTop()
        composeRule.runOnUiThread { connectivityState.value = ConnectivityBannerState.Connecting }
        composeRule.waitForIdle()
        val connectingY = contentAnchorTop()
        assertEquals(hiddenY, connectingY, POSITION_TOLERANCE)
        composeRule.onNodeWithText(context.getString(R.string.connectivity_connecting)).assertIsDisplayed()
        composeRule.runOnUiThread { connectivityState.value = ConnectivityBannerState.JustConnected }
        composeRule.waitForIdle()
        val justConnectedY = contentAnchorTop()
        assertEquals(hiddenY, justConnectedY, POSITION_TOLERANCE)
        composeRule.onNodeWithText(context.getString(R.string.connectivity_connected)).assertIsDisplayed()
    }

    @Test fun connectingIndicatorRendersInsideTopBarNotBelowIt() {
        composeRule.setUiOtherContent {
            ChatListTopBarConnectivityHarness(
                connectivityState = ConnectivityBannerState.Connecting,
                appState = remember { testAppState() },
            )
        }
        composeRule.waitForIdle()
        val topBarBounds = composeRule.onNodeWithTag(CHAT_LIST_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot
        val connectingBounds =
            composeRule.onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(connectingBounds.top >= topBarBounds.top - POSITION_TOLERANCE)
        assertTrue(connectingBounds.bottom <= topBarBounds.bottom + POSITION_TOLERANCE)
        composeRule.onNodeWithText(context.getString(R.string.connectivity_connecting)).assertIsDisplayed()
    }

    /** Each visible status centers its glyph and label together across the full bar. */
    @Test fun visibleConnectivityStatesCenterAcrossTheBarWithOneAccount() {
        val connectivityState = mutableStateOf(ConnectivityBannerState.Hidden)
        composeRule.setUiOtherContent {
            ChatListTopBarConnectivityHarness(
                connectivityState = connectivityState.value,
                appState = remember { testAppState() },
            )
        }
        val statusLabels =
            mapOf(
                ConnectivityBannerState.Connecting to R.string.connectivity_connecting,
                ConnectivityBannerState.CatchingUp to R.string.connectivity_catching_up,
                ConnectivityBannerState.JustConnected to R.string.connectivity_connected,
                ConnectivityBannerState.Offline to R.string.connectivity_offline,
            )
        val bar = composeRule.onNodeWithTag(CHAT_LIST_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot
        for ((state, label) in statusLabels) {
            composeRule.runOnUiThread { connectivityState.value = state }
            composeRule.onNodeWithText(context.getString(label)).assertIsDisplayed()
            val status = composeRule.onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG).fetchSemanticsNode().boundsInRoot
            assertEquals(state.name, bar.center.x, status.center.x, POSITION_TOLERANCE)
        }
    }

    @Test fun connectingIndicatorKeepsMinimumGapAfterSingleAccountAvatar() {
        renderConnectingTopBar(accountCount = 1)
        val activeAccountAvatar =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.open_settings), substring = true)
                .fetchSemanticsNode()
                .boundsInRoot
        assertMinimumAvatarConnectivityGap(activeAccountAvatar.right)
    }

    /** With other accounts the cluster ends at the stacked avatars, which keep the same clearance. */
    @Test fun connectingIndicatorKeepsMinimumGapWithOneOtherAccount() {
        renderConnectingTopBar(accountCount = 2)
        val otherAccounts =
            composeRule.onNodeWithTag(QUICK_SWITCH_TAG).fetchSemanticsNode().boundsInRoot
        assertMinimumAvatarConnectivityGap(otherAccounts.right)
    }

    /** Several other accounts stack into one row; the clearance is measured from its end. */
    @Test fun connectingIndicatorKeepsMinimumGapAfterEveryAccountAvatar() {
        renderConnectingTopBar(accountCount = 3)
        val otherAccounts =
            composeRule.onNodeWithTag(QUICK_SWITCH_TAG).fetchSemanticsNode().boundsInRoot
        assertMinimumAvatarConnectivityGap(otherAccounts.right)
    }

    @Test fun searchModeHidesInlineConnectivityChrome() {
        composeRule.setUiOtherContent {
            ChatListTopBarConnectivityHarness(
                connectivityState = ConnectivityBannerState.Connecting,
                appState = remember { testAppState() },
                searchOpen = true,
            )
        }
        composeRule.onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG).assertIsNotDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h780dp-mdpi")
    fun compactLargeTextKeepsAccountOverflowAndSearchUsable() {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 2f)) {
                WhiteNoiseTheme {
                    ChatListTopBarConnectivityHarness(
                        connectivityState = ConnectivityBannerState.Connecting,
                        appState = remember { testAppState(accountCount = 5) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val connectivityBounds =
            composeRule
                .onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val overflowBounds =
            composeRule
                .onNodeWithTag(QUICK_SWITCH_TAG)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val searchBounds =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.chat_list_search_open))
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue("account overflow must not overlap search", overflowBounds.right <= searchBounds.left)
        assertMinimumAvatarConnectivityGap(overflowBounds.right)
        assertTrue("connectivity must not overlap search", connectivityBounds.right <= searchBounds.left)
    }

    /** A narrow pane keeps the glyph accessible when its visible label no longer fits. */
    @Test
    @Config(qualifiers = "w220dp-h780dp-mdpi")
    fun narrowPaneShowsConnectivityGlyphWithAccessibleLabel() {
        renderConnectingTopBar(accountCount = 5)
        val label = context.getString(R.string.connectivity_connecting)
        composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
        composeRule.onNodeWithText(label).assertDoesNotExist()
        val avatars = composeRule.onNodeWithTag(QUICK_SWITCH_TAG).fetchSemanticsNode().boundsInRoot
        assertMinimumAvatarConnectivityGap(avatars.right)
    }

    @Test fun offlineStateRendersInlineWithoutShiftingContentBelowTopBar() {
        val connectivityState = mutableStateOf(ConnectivityBannerState.Hidden)
        composeRule.setUiOtherContent {
            ChatListTopBarConnectivityHarness(
                connectivityState = connectivityState.value,
                appState = remember { testAppState() },
            )
        }
        composeRule.waitForIdle()
        val hiddenY = contentAnchorTop()
        composeRule.runOnUiThread { connectivityState.value = ConnectivityBannerState.Offline }
        composeRule.waitForIdle()
        val offlineY = contentAnchorTop()
        assertEquals(hiddenY, offlineY, POSITION_TOLERANCE)
        composeRule.onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.connectivity_offline)).assertIsDisplayed()
        val topBarBounds = composeRule.onNodeWithTag(CHAT_LIST_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot
        val offlineBounds =
            composeRule.onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue(offlineBounds.top >= topBarBounds.top - POSITION_TOLERANCE)
        assertTrue(offlineBounds.bottom <= topBarBounds.bottom + POSITION_TOLERANCE)
    }

    @Test
    @Config(qualifiers = "w320dp-h780dp-mdpi")
    fun compactLargeTextRtlKeepsOfflineAndSearchUsable() {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(density = 1f, fontScale = 2f),
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                WhiteNoiseTheme {
                    ChatListTopBarConnectivityHarness(
                        connectivityState = ConnectivityBannerState.Offline,
                        appState = remember { testAppState(accountCount = 5) },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val offlineBounds =
            composeRule
                .onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val avatarBounds =
            composeRule
                .onNodeWithTag(QUICK_SWITCH_TAG)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val searchBounds =
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.chat_list_search_open))
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        composeRule.onNodeWithText(context.getString(R.string.connectivity_offline)).assertIsDisplayed()
        val minimumGap = with(composeRule.density) { 12.dp.toPx() }
        assertTrue("offline status must not overlap search", searchBounds.right <= offlineBounds.left)
        assertTrue(
            "RTL avatar cluster must keep at least 12.dp before connectivity status",
            avatarBounds.left - offlineBounds.right >= minimumGap - POSITION_TOLERANCE,
        )
    }

    @Test fun hidingConnectivityRetainsLastVisibleLabelWhileFadingOut() {
        val connectivityState = mutableStateOf(ConnectivityBannerState.JustConnected)
        composeRule.setUiOtherContent {
            ChatListInlineConnectivityIndicator(state = connectivityState.value)
        }
        val connectedLabel = context.getString(R.string.connectivity_connected)
        composeRule.onNodeWithText(connectedLabel).assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { connectivityState.value = ConnectivityBannerState.Hidden }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onNodeWithText(connectedLabel).assertExists()
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText(connectedLabel).assertDoesNotExist()
    }

    private fun renderConnectingTopBar(accountCount: Int) {
        composeRule.setUiOtherContent {
            ChatListTopBarConnectivityHarness(
                connectivityState = ConnectivityBannerState.Connecting,
                appState = remember { testAppState(accountCount) },
            )
        }
        composeRule.waitForIdle()
    }

    private fun assertMinimumAvatarConnectivityGap(avatarRight: Float) {
        val connectingLeft =
            composeRule
                .onNodeWithTag(CHAT_LIST_INLINE_CONNECTIVITY_TAG)
                .fetchSemanticsNode()
                .boundsInRoot
                .left
        val minimumGap = with(composeRule.density) { 12.dp.toPx() }
        assertTrue(
            "avatar cluster must keep at least 12.dp before connectivity status",
            connectingLeft - avatarRight >= minimumGap - POSITION_TOLERANCE,
        )
    }

    private fun contentAnchorTop(): Float =
        composeRule
            .onNodeWithTag(CHAT_LIST_CONTENT_ANCHOR_TAG)
            .fetchSemanticsNode()
            .boundsInRoot
            .top

    /** Builds the app state fixture with the given number of accounts. */
    private fun testAppState(accountCount: Int = 1): WhiteNoiseAppState =
        UiOtherFixtures
            .appState(
                context,
                "personal",
                accounts =
                    (1..accountCount).map { index ->
                        UiOtherFixtures.account(
                            if (index == 1) "personal" else "account-$index",
                            index.toString(16).padStart(2, '0').repeat(32),
                        )
                    },
            ).also { it.updateQuickAccountSwitching(true) }

    private companion object {
        const val POSITION_TOLERANCE = 1f
    }
}

@androidx.compose.runtime.Composable
private fun ChatListTopBarConnectivityHarness(
    connectivityState: ConnectivityBannerState,
    appState: WhiteNoiseAppState,
    searchOpen: Boolean = false,
) {
    val searchFocusRequester = remember { FocusRequester() }
    Column {
        Box(Modifier.testTag(CHAT_LIST_TOP_BAR_TAG)) {
            ChatListTopBar(
                appState = appState,
                searchOpen = searchOpen,
                searchQuery = "",
                searchFocusRequester = searchFocusRequester,
                onSearchQueryChange = {},
                onSearchOpen = {},
                onSearchClose = {},
                onMic = {},
                onOpenSettings = {},
                onSwitchAccount = {},
                connectivityState = connectivityState,
            )
        }
        Box(
            Modifier
                .testTag(CHAT_LIST_CONTENT_ANCHOR_TAG)
                .height(1.dp),
        )
    }
}
