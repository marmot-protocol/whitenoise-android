package dev.ipf.whitenoise.android.ui.account

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.quickAccountSwitching
import dev.ipf.whitenoise.android.state.requestQuickAccountSwitchTo
import dev.ipf.whitenoise.android.state.updateAccountUnreadCount
import dev.ipf.whitenoise.android.state.updateQuickAccountSwitching
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.ChatListTopBar
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.ChatsScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Quick account switching shows the other accounts themselves beside the active avatar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class QuickAccountSwitchingUiTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The whole-row Appearance control defaults on and can opt out without changing the active account. */
    @Test fun appearanceOptOutDoesNotChangeTheActiveAccount() {
        val app = state(listOf(A, B))
        composeRule.setContent { WhiteNoiseTheme { ChatsScreen(app, {}, {}) } }
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("appearance.quick_account_switching"))
        composeRule.onNodeWithTag("appearance.quick_account_switching").performClick()
        composeRule.runOnIdle {
            assertFalse(app.quickAccountSwitching)
            assertEquals(A.label, app.activeAccountRef)
        }
    }

    /** One signed-in account opens Settings; a retained sign-out never earns an avatar in the row. */
    @Test fun oneAccountAvatarOpensSettingsAndShowsNoOtherAccounts() {
        val app = state(listOf(A, B.copy(signedOut = true)))
        app.updateQuickAccountSwitching(true)
        var settings = 0
        render(app, onSettings = { settings++ })
        composeRule.onNodeWithTag(OTHER_ACCOUNT_STACK_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("chats.switchProfile").performClick()
        assertEquals(1, settings)
        composeRule.onNodeWithTag(ACCOUNT_SELECTOR_CONTENT_TAG).assertDoesNotExist()
    }

    /** Off leaves the row absent while the active avatar still opens the native account selector. */
    @Test fun offWithSeveralAccountsRetainsTheNormalSelector() {
        val app = state(listOf(A, B))
        app.updateQuickAccountSwitching(false)
        render(app, onSettings = { error("Multiple profiles open selector") })
        composeRule.onNodeWithTag(OTHER_ACCOUNT_STACK_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag("chats.switchProfile").performClick()
        composeRule.onNodeWithTag(ACCOUNT_SELECTOR_CONTENT_TAG).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.add_profile)).assertExists()
    }

    /** On, the other account is its own avatar: named, carrying its unread, and switching straight to it. */
    @Test fun otherAccountAvatarNamesItsAccountAndSwitchesDirectly() {
        val app = state(listOf(A, B))
        app.updateQuickAccountSwitching(true)
        app.updateAccountUnreadCount(B.label, 3uL)
        val switches = mutableListOf<String>()
        render(app, onSwitchTo = { switches += it })
        composeRule
            .onNodeWithTag(OTHER_ACCOUNT_STACK_TAG)
            .assertContentDescriptionContains(
                "${context.getString(R.string.switch_profile)}: ${app.accountDisplayNameCached(B.accountIdHex)}, " +
                    context.getString(R.string.account_unread_indicator),
            )
        composeRule.onNodeWithTag(otherAccountAvatarTag(B.label), useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag(otherAccountUnreadDotTag(B.label), useUnmergedTree = true).assertExists()
        // The row owns one tap handler across the whole stack, so name the avatar rather than relying on a
        // single other account making the container's centre the right slice.
        composeRule.onNodeWithTag(otherAccountAvatarTag(B.label), useUnmergedTree = true).performTouchInput { click() }
        assertEquals(listOf(B.label), switches)
    }

    /** The active avatar opens Settings even with another account in the quick-switch row. */
    @Test fun activeAvatarOpensSettingsAlongsideTheRow() {
        val app = state(listOf(A, B))
        app.updateQuickAccountSwitching(true)
        var settings = 0
        render(app, onSettings = { settings++ })
        composeRule.onNodeWithTag(OTHER_ACCOUNT_STACK_TAG).assertExists()
        composeRule
            .onNodeWithTag("chats.switchProfile")
            .assertContentDescriptionContains(context.getString(R.string.open_settings), substring = true)
            .performClick()
        assertEquals(1, settings)
        composeRule.onNodeWithTag(ACCOUNT_SELECTOR_CONTENT_TAG).assertDoesNotExist()
    }

    /** Native search mode suppresses all account chrome without replacing its search/voice controls. */
    @Test fun searchModeKeepsAccountActionsHidden() {
        val app = state(listOf(A, B))
        app.updateQuickAccountSwitching(true)
        render(app, search = true)
        composeRule.onNodeWithTag("chats.switchProfile").assertDoesNotExist()
        composeRule.onNodeWithTag(OTHER_ACCOUNT_STACK_TAG).assertDoesNotExist()
    }

    /** Composes the surface under test with the given fixture. */
    private fun render(
        app: WhiteNoiseAppState,
        search: Boolean = false,
        onSettings: () -> Unit = {},
        onSwitchTo: (String) -> Unit = {},
    ) {
        composeRule.setUiOtherContent {
            ChatListTopBar(
                app,
                search,
                "",
                remember { FocusRequester() },
                {},
                {},
                {},
                {},
                onSettings,
                {},
                onSwitchToAccount = onSwitchTo,
            )
        }
    }

    /** Builds the state fixture for the test. */
    private fun state(accounts: List<AccountSummaryFfi>): WhiteNoiseAppState {
        val preferences = context.getSharedPreferences("quick-switch-ui-test", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        return WhiteNoiseAppState(
            context,
            DraftStore.forContext(context),
            { null },
            accounts,
            A.label,
            profileReader = { null },
            profileRefreshRequest = {},
            preferences = preferences,
        )
    }

    private companion object {
        val A = UiOtherFixtures.account("a", "aa".repeat(32))
        val B = UiOtherFixtures.account("b", "bb".repeat(32))
    }

    /** The top bar's own fallback switch lands on the tapped account without a success toast. */
    @Test
    fun fallbackSwitchReachesOneDestinationWithoutToast() = assertRepeatedTapSwitchesSilently(callerHandler = false)

    /** A caller-supplied switch handler, as the main shell passes, lands on the tapped account without a toast. */
    @Test
    fun callerHandlerSwitchReachesOneDestinationWithoutToast() = assertRepeatedTapSwitchesSilently(callerHandler = true)

    /** Native generation fencing keeps a repeated pending tap to one destination; neither path shows a toast. */
    @Suppress("LongMethod")
    private fun assertRepeatedTapSwitchesSilently(callerHandler: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val fixture =
            NotificationBootstrapTestFixture(
                context,
                accounts =
                    listOf(
                        UiOtherFixtures.account("a", "aa".repeat(32)),
                        UiOtherFixtures.account("b", "bb".repeat(32)),
                    ),
                emitStartupNotification = false,
                onPresentedChatList = { account ->
                    if (account == "b") {
                        reads.incrementAndGet()
                        release.await()
                    }
                    emptyList()
                },
            )
        try {
            runBlocking { fixture.bootstrap() }
            val app = fixture.appState
            app.updateQuickAccountSwitching(true)
            ShadowToast.reset()
            composeRule.setUiOtherContent {
                ChatListTopBar(
                    app,
                    false,
                    "",
                    remember { FocusRequester() },
                    {},
                    {},
                    {},
                    {},
                    {},
                    {},
                    onSwitchToAccount = if (callerHandler) { label -> callerSwitch(app, label) } else null,
                    selfUpdateEnabled = false,
                )
            }
            composeRule.onNodeWithTag(otherAccountAvatarTag("b"), useUnmergedTree = true).performTouchInput { click() }
            composeRule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                reads.get() == 1
            }
            composeRule.onNodeWithTag(otherAccountAvatarTag("b"), useUnmergedTree = true).performTouchInput { click() }
            composeRule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                reads.get() >= 2
            }
            assertEquals("a", app.activeAccountRef)
            release.countDown()
            composeRule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                app.activeAccountRef == "b"
            }
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("b", app.activeAccountRef)
            assertEquals(0, ShadowToast.shownToastCount())
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    /** Mirrors the main shell: re-resolve the target, then hand it to the native activation owner. */
    private fun callerSwitch(
        app: WhiteNoiseAppState,
        targetLabel: String,
    ) {
        app.requestQuickAccountSwitchTo(targetLabel) { target ->
            app.launchMutation {
                app.setActiveAccount(target, preloadPolicy = AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS)
            }
        }
    }
}
