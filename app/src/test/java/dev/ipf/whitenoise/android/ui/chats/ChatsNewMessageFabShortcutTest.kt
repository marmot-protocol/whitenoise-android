package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.whitenoise.android.ui.keyboard.ChatsReturnRoute
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutCommand
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.LocalHardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingControlShown
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Ctrl+N follows the New message button: shown, relay check finished, and New message offered (#4005). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatsNewMessageFabShortcutTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app = chatOrganizationAppState(context)
    private val router = HardwareShortcutRouter()
    private var opens = 0

    /** Ctrl+N waits for the relay check, then opens New message once through the button's own callback. */
    @Test fun newMessageWaitsForTheRelayCheck() {
        val relays = CompletableDeferred<AccountRelayListsFfi?>()
        show { relays.await() }
        assertFalse(dispatchNewMessage())
        relays.complete(chatOrganizationRelays(configured = true))
        composeRule.waitForIdle()
        assertTrue(dispatchNewMessage())
        assertEquals(1, opens)
    }

    /** While the button shows Check relays, Ctrl+N is unavailable and opens nothing. */
    @Test fun checkRelaysStateWithholdsNewMessage() {
        show { chatOrganizationRelays(configured = false) }
        assertFalse(dispatchNewMessage())
        assertEquals(emptyList<HardwareShortcutCommand>(), composeRule.runOnIdle { router.availableCommands() })
        assertEquals(0, opens)
    }

    /** A leaving button withdraws Ctrl+N with it. */
    @Test fun hiddenButtonWithholdsNewMessage() {
        var shown by mutableStateOf(true)
        show(shown = { shown }) { chatOrganizationRelays(configured = true) }
        assertTrue(dispatchNewMessage())
        shown = false
        composeRule.waitForIdle()
        assertFalse(dispatchNewMessage())
        assertEquals(1, opens)
    }

    /** A key that arrives after the account changed in the same frame opens nothing, as a captured tap does. */
    @Test fun keyAfterSameFrameAccountReplacementOpensNothing() {
        show { chatOrganizationRelays(configured = true) }
        composeRule.runOnIdle {
            replaceChatOrganizationAccount(app, "bob")
            router.dispatch(HardwareShortcutCommand.NewMessage)
        }
        composeRule.waitForIdle()
        assertEquals(0, opens)
    }

    /** Ctrl+N carried out of a compact conversation during the relay check opens New message once the check returns. */
    @Test fun carriedNewMessageWaitsForTheRelayCheck() {
        val relays = CompletableDeferred<AccountRelayListsFfi?>()
        show { relays.await() }
        carryNewMessageFromConversation()
        relays.complete(chatOrganizationRelays(configured = true))
        composeRule.waitForIdle()
        assertEquals(1, opens)
    }

    /** Ctrl+N follows the button of a new account whose relays are still being set up (#6094). */
    @Test fun newMessageWorksWhileANewAccountsRelaysAreSetUp() {
        show(publishingSetup = { true }) { chatOrganizationRelays(configured = false) }
        assertTrue(dispatchNewMessage())
        assertEquals(1, opens)
    }

    /**
     * A selector sheet that opens during the relay check takes window focus, so the carried Ctrl+N is cancelled and
     * New message never opens behind it when the check returns.
     */
    @Test fun carriedNewMessageIsCancelledWhenASheetTakesFocusDuringTheRelayCheck() {
        val relays = CompletableDeferred<AccountRelayListsFfi?>()
        show { relays.await() }
        carryNewMessageFromConversation()
        composeRule.runOnIdle { router.onWindowFocusChanged(hasFocus = false) }
        relays.complete(chatOrganizationRelays(configured = true))
        composeRule.waitForIdle()
        assertEquals(0, opens)
    }

    /** Presses Ctrl+N in a compact conversation, which leaves for this Chats screen while its relay check runs. */
    private fun carryNewMessageFromConversation() {
        composeRule.runOnIdle {
            val leave = router.registerChatsReturn(ChatsReturnRoute({ true }) {})
            assertTrue(router.dispatch(HardwareShortcutCommand.NewMessage))
            leave()
        }
        composeRule.waitForIdle()
        assertEquals(0, opens)
    }

    /** Runs Ctrl+N through the router on the main thread and reports whether something took it. */
    private fun dispatchNewMessage(): Boolean {
        val handled = composeRule.runOnIdle { router.dispatch(HardwareShortcutCommand.NewMessage) }
        composeRule.waitForIdle()
        return handled
    }

    /** Shows the FAB under this test's router, with [shown] as the floating control's visibility. */
    private fun show(
        shown: () -> Boolean = { true },
        publishingSetup: suspend (String) -> Boolean = { false },
        load: suspend (String) -> AccountRelayListsFfi?,
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalHardwareShortcutRouter provides router,
                LocalFloatingControlShown provides shown(),
            ) {
                WhiteNoiseTheme { ChatsNewMessageFab(app, { opens++ }, load, isPublishingSetup = publishingSetup) }
            }
        }
    }
}
