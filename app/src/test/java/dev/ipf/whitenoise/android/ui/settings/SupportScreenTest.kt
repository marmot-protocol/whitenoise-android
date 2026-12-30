package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.chats.ChatRelayNoticesOwner
import dev.ipf.whitenoise.android.ui.chats.LocalChatRelayNotices
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.navigation.settingsChain
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Support's real owner only reads configuration and waits for an explicit user action; all external
 * boundaries are local fakes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class SupportScreenTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val owner = mutableStateOf(supportTestAccount(context, "alice"))
    private val presented = mutableListOf<String>()
    private val opened = mutableListOf<ChatListItem>()
    private var relaysOpened = 0

    /** A pending native read never guesses a new account is ready or opens the support profile automatically. */
    @Test fun loadingWaitsForExplicitAction() {
        val load = CompletableDeferred<AccountRelayListsFfi?>()
        show(load = { load.await() })
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        assertEquals(emptyList<String>(), presented)
        load.complete(relayLists(emptyList(), listOf("wss://inbox.example.com")))
        composeRule.onNodeWithTag("support.start").assertIsEnabled().performClick()
        assertEquals(listOf(SupportContact.NPUB), presented)
        assertEquals(emptyList<ChatListItem>(), opened)
    }

    /** Posting/bootstrap relays do not stand in for the active account's receiving relay list. */
    @Test fun missingInboxOffersRelaysAndKeepsStartDisabled() {
        show(load = { relayLists(listOf("wss://posting.example.com"), emptyList()) })
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("support.relays").performScrollTo().performClick()
        assertEquals(1, relaysOpened)
        assertEquals(emptyList<String>(), presented)
    }

    /** A new account's relays are still being set up (#6094), so Support waits instead of asking for a repair. */
    @Test fun newAccountCanStartOnceItsRelaysAreSetUp() {
        var publishing = true
        val inbox = listOf("wss://inbox.example.com")
        show(
            load = { relayLists(emptyList(), if (publishing) emptyList() else inbox) },
            publishingSetup = { publishing },
        )
        composeRule.onNodeWithText(context.getString(R.string.support_relays_loading)).assertExists()
        composeRule.onNodeWithText(context.getString(R.string.support_relays_attention)).assertDoesNotExist()
        composeRule.onNodeWithTag("support.relays").assertDoesNotExist()
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        publishing = false
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
        assertEquals(emptyList<String>(), presented)
    }

    /**
     * MDK can stop setup and still call it unfinished. Support then offers the relays after a minute, offers them at
     * once when its user comes back from that page, and allows the chat when the list arrives after all.
     */
    @Test fun stoppedSetupOffersRelaysAndAcceptsALateInboxList() {
        val inbox = mutableListOf<String>()
        val notices = ChatRelayNoticesOwner()
        var supportShown by mutableStateOf(true)
        composeRule.setUiOtherContent {
            CompositionLocalProvider(LocalChatRelayNotices provides notices) {
                if (supportShown) Support({ relayLists(emptyList(), inbox.toList()) }, publishingSetup = { true })
            }
        }
        composeRule.mainClock.advanceTimeBy(30_000)
        composeRule.onNodeWithTag("support.relays").assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(40_000)
        composeRule.onNodeWithTag("support.relays").performScrollTo().performClick()
        assertEquals(1, relaysOpened)
        composeRule.runOnIdle { supportShown = false }
        composeRule.onNodeWithTag("support.relays").assertDoesNotExist()
        composeRule.runOnIdle { supportShown = true }
        composeRule.onNodeWithTag("support.relays").assertExists()
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        inbox += "wss://inbox.example.com"
        composeRule.mainClock.advanceTimeBy(10_000)
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
    }

    /** Reads that fail after the warning keep the link to the relays, and a list that arrives later allows the chat. */
    @Test fun failedReadsAfterTheWarningKeepTheRelaysUntilTheListArrives() {
        val inbox = mutableListOf<String>()
        var failing = false
        show(load = { if (failing) null else relayLists(emptyList(), inbox.toList()) }, publishingSetup = { true })
        composeRule.mainClock.advanceTimeBy(70_000)
        composeRule.onNodeWithTag("support.relays").assertExists()
        failing = true
        composeRule.mainClock.advanceTimeBy(20_000)
        composeRule.onNodeWithTag("support.retry").assertDoesNotExist()
        composeRule.onNodeWithTag("support.relays").assertExists()
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        failing = false
        inbox += "wss://inbox.example.com"
        composeRule.mainClock.advanceTimeBy(10_000)
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
    }

    /** Unavailable projections have Retry, and a successful explicit retry updates only this account's state. */
    @Test fun failedReadCanRetryWithoutStartingAChat() {
        var calls = 0
        show(load = { if (++calls == 1) null else relayLists(emptyList(), listOf("wss://inbox.example.com")) })
        composeRule.onNodeWithTag("support.retry").performScrollTo().performClick()
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
        assertEquals(2, calls)
        assertEquals(emptyList<String>(), presented)
    }

    /** Existing canonical DMs remain reachable while relay configuration is unavailable or still loading. */
    @Test fun existingCanonicalChatBypassesRelayReadAndOpensOnlyOnTap() {
        val chat = supportChat()
        show(load = { awaitCancellation() }, existing = {
            assertEquals(SupportContact.NPUB, it)
            chat
        })
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
        assertEquals(emptyList<ChatListItem>(), opened)
        composeRule.onNodeWithTag("support.start").performClick()
        assertSame(chat, opened.single())
        assertEquals(emptyList<String>(), presented)
    }

    /** A DM that appears after composition is chosen again at the tap boundary instead of opening a duplicate flow. */
    @Test fun canonicalChatSelectionIsReadAgainAtTap() {
        var chat: ChatListItem? = null
        show(load = { relayLists(emptyList(), listOf("wss://inbox.example.com")) }, existing = { chat })
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsEnabled()
        composeRule.runOnIdle { chat = supportChat() }
        composeRule.onNodeWithTag("support.start").performClick()
        assertSame(chat, opened.single())
        assertEquals(emptyList<String>(), presented)
    }

    /** A completed old-account native read cannot unlock the new account's Start action. */
    @Test fun accountSwitchIgnoresOldRelayCompletion() {
        val old = CompletableDeferred<AccountRelayListsFfi?>()
        show(load = { if (it == "alice") old.await() else awaitCancellation() })
        composeRule.runOnIdle { owner.value = supportTestAccount(context, "bob") }
        old.complete(relayLists(emptyList(), listOf("wss://old.example.com")))
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        assertEquals(emptyList<String>(), presented)
    }

    /** Recovery returns to the Support destination before returning to the Settings hub. */
    @Test fun recoveryParentPreservesSupportDestination() {
        assertEquals(SettingsDetail.Support, settingsDetailParent(SettingsDetail.SupportRelays))
        assertEquals(SettingsDetail.HelpSupport, settingsDetailParent(SettingsDetail.Support))
        assertNull(settingsDetailParent(SettingsDetail.HelpSupport))
        assertEquals(SettingsDetail.Account, settingsDetailParent(SettingsDetail.Relays))
    }

    /** Missing publication and unsafe imported URLs never qualify a new support-chat profile handoff. */
    @Test fun configurationUsesNativeInboxEvidence() {
        assertEquals(SupportRelayState.Unavailable, supportRelayState(null))
        assertEquals(
            SupportRelayState.Missing,
            supportRelayState(
                relayLists(
                    emptyList(),
                    listOf("wss://inbox.example.com"),
                    missing = listOf(MissingRelayListKindFfi.INBOX),
                ),
            ),
        )
        assertEquals(
            SupportRelayState.Missing,
            supportRelayState(relayLists(emptyList(), listOf("ws://legacy.example.com"))),
        )
        assertEquals(
            SupportRelayState.Configured,
            supportRelayState(relayLists(emptyList(), listOf("wss://inbox.example.com"))),
        )
    }

    /** Teardown and a missing account both disable the visible action even when cached readiness says configured. */
    @Test fun accountAndTeardownGatesDisableStart() {
        val hasAccount = mutableStateOf(false)
        val busy = mutableStateOf(false)
        composeRule.setUiOtherContent {
            SupportContent(
                hasAccount.value,
                false,
                SupportRelayState.Configured,
                busy.value,
                {},
                { presented.add("unexpected") },
                {},
                {},
            )
        }
        composeRule.onNodeWithTag("support.start").performScrollTo().assertIsNotEnabled()
        composeRule.runOnIdle {
            hasAccount.value = true
            busy.value = true
        }
        composeRule.onNodeWithTag("support.start").assertIsNotEnabled()
        assertEquals(emptyList<String>(), presented)
    }

    /** Shows the surface under test. */
    private fun show(
        load: suspend (String) -> AccountRelayListsFfi?,
        existing: (String) -> ChatListItem? = { null },
        publishingSetup: suspend (String) -> Boolean = { false },
    ) {
        composeRule.setUiOtherContent { Support(load, existing, publishingSetup) }
    }

    /** The screen under test for the current [owner], recording what it opens. */
    @Composable
    private fun Support(
        load: suspend (String) -> AccountRelayListsFfi?,
        existing: (String) -> ChatListItem? = { null },
        publishingSetup: suspend (String) -> Boolean = { false },
    ) = SupportScreen(
        owner.value,
        {},
        { opened.add(it) },
        { relaysOpened++ },
        load,
        existingChat = existing,
        presentProfile = { presented.add(it) },
        isPublishingSetup = publishingSetup,
    )

    /** Both toolbar backs return through Support and restore the original Settings home viewport. */
    @Test fun recoveryReturnsThroughSupportToTheSameHubPosition() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState = supportTestAccount(context, "alice")
        val support = context.getString(R.string.chat_with_support)
        val hub = context.getString(R.string.settings_help_support)
        var current: SettingsDetail? = null
        composeRule.setContent {
            var stack by remember { mutableStateOf(settingsChain(null)) }
            var viewport by remember { mutableStateOf(SettingsHomeViewport.Top) }
            WhiteNoiseTheme {
                SettingsScreen(
                    appState,
                    {},
                    {},
                    {},
                    stack,
                    onStackChange = {
                        stack = it
                        current = it.last().detail
                    },
                    homeViewport = viewport,
                    onHomeViewportChange = { viewport = it },
                )
            }
        }
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(hub))
        val original = composeRule.onNodeWithText(hub).fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithText(hub).performClick()
        assertEquals(SettingsDetail.HelpSupport, current)
        composeRule.onNodeWithText(support).performClick()
        assertEquals(SettingsDetail.Support, current)
        // The relays row is only emitted once the support relay state has left
        // Loading, which resolves asynchronously after the screen opens. Wait for
        // the row itself rather than racing that resolution.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("support.relays").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("support.relays").performScrollTo().performClick()
        assertEquals(SettingsDetail.SupportRelays, current)
        val back = context.getString(R.string.back)
        composeRule.onNodeWithContentDescription(back).performClick()
        assertEquals(SettingsDetail.Support, current)
        composeRule.onNodeWithContentDescription(back).performClick()
        assertEquals(SettingsDetail.HelpSupport, current)
        composeRule.onNodeWithContentDescription(back).performClick()
        assertNull(current)
        composeRule.waitForIdle()
        val restored = composeRule.onNodeWithText(hub).fetchSemanticsNode().boundsInRoot
        assertTrue("expected $original but was $restored", kotlin.math.abs(original.top - restored.top) <= 1f)
    }

    /** Developer opened from Help & support returns there, and Licenses and a notice page Back through About. */
    @Test fun pagesReturnToThePageThatOpenedThem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState = supportTestAccount(context, "alice")
        composeRule.runOnUiThread { appState.updateDeveloperMode(true) }
        var stack by mutableStateOf(settingsChain(SettingsDetail.HelpSupport))
        composeRule.setUiOtherContent {
            SettingsScreen(
                appState,
                {},
                {},
                {},
                stack,
                onStackChange = { stack = it },
                homeViewport = SettingsHomeViewport.Top,
                onHomeViewportChange = {},
            )
        }
        val back = context.getString(R.string.back)
        val developerTools = context.getString(R.string.developer_tools)
        composeRule.onNodeWithText(developerTools).performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(SettingsDetail.Developer, stack.last().detail) }
        composeRule.onNodeWithContentDescription(back).performClick()
        composeRule.runOnIdle { assertEquals(settingsChain(SettingsDetail.HelpSupport), stack) }
        composeRule.runOnIdle { stack = settingsChain(SettingsDetail.About) }
        composeRule.onNodeWithTag("about.licenses").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(settingsChain(SettingsDetail.Licenses), stack) }
        // Cache the bundled notices first, so the notice page resolves at once instead of after a read off Main.
        readOpenSourceNotices(context.resources)
        composeRule.runOnIdle { stack = stack + ShellRoute.Settings(SettingsDetail.LicenseNotice, "missing") }
        // A notice this build does not bundle returns to the list, then Back leaves the list for About. The redirect
        // runs when the page composes, so idle the main looper rather than poll: when an earlier class in the same
        // JVM already cached the notices, no notices load is left to drive the looper.
        composeRule.runOnIdle { assertEquals(settingsChain(SettingsDetail.Licenses), stack) }
        composeRule.onNodeWithContentDescription(back).performClick()
        composeRule.runOnIdle { assertEquals(settingsChain(SettingsDetail.About), stack) }
    }
}

/** Synthetic metadata only; no identity creation, secret material or native runtime is required. */
internal fun supportTestAccount(
    context: Context,
    label: String,
): WhiteNoiseAppState =
    UiOtherFixtures.appState(
        context,
        label,
        accounts = listOf(UiOtherFixtures.account(label, if (label == "alice") "a".repeat(64) else "b".repeat(64))),
        draftStore = DraftStore.forContext(context),
    )

/** A local canonical-DM fixture for navigation identity assertions; no message content or native publication. */
private fun supportChat(): ChatListItem =
    ChatListItem(
        group =
            UiOtherFixtures.groupRecord("support-group", "support-nostr").copy(
                endpoint = "support-endpoint",
                encryptedMedia = UiOtherFixtures.encryptedMedia("https://example.invalid"),
            ),
        latest = null,
        otherMemberAccount = "c".repeat(64),
        memberCount = 2,
        memberSnapshot = null,
    )
