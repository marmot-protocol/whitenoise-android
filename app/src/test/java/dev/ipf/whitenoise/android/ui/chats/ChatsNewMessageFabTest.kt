package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.navigation.ShellNavDisplay
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the actual account-scoped FAB loader and native recovery destination; no fake readiness counter. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatsNewMessageFabTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val app = chatOrganizationAppState(context)
    private var opens = 0

    @Test fun configuredKeepsTheExistingNewMessageCallbackAndPerformanceTag() {
        show { chatOrganizationRelays(configured = true) }
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        fab().performClick()
        assertEquals(1, opens)
        if (BuildConfig.ENABLE_PERFORMANCE_TEST_SELECTORS) {
            composeRule.onNodeWithTag(PerformanceTestTags.NEW_MESSAGE).assertIsDisplayed()
        } else {
            composeRule.onNodeWithTag(PerformanceTestTags.NEW_MESSAGE).assertDoesNotExist()
        }
    }

    @Test fun failedReadDoesNotInventAMissingRelayGate() {
        show { error("local native fixture failure") }
        fab().performClick()
        assertEquals(1, opens)
    }

    @Test fun knownMissingOpensActualRelaysOnlyAfterExplicitTap() {
        show { chatOrganizationRelays(configured = false) }
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.relays)).assertDoesNotExist()
        assertEquals(0, opens)
        fab().performClick()
        composeRule.onNodeWithText(context.getString(R.string.relays)).assertIsDisplayed()
        assertEquals(0, opens)
    }

    /** A new account's lists arrive after Chats opens (#6094); the button never sends its user to the relays. */
    @Test fun newAccountKeepsNewMessageWhileItsRelaysAreSetUp() {
        var publishing = true
        var reads = 0
        show(publishingSetup = { publishing }) {
            reads++
            chatOrganizationRelays(configured = !publishing)
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        fab().performClick()
        assertEquals(1, opens)
        publishing = false
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        val settled = reads
        composeRule.mainClock.advanceTimeBy(60_000)
        assertEquals(settled, reads)
    }

    /** Setup that stopped still reads as unfinished; the relays are offered after a minute until the list arrives. */
    @Test fun setupThatStoppedOffersRelaysUntilTheInboxListArrives() {
        var configured = false
        show(publishingSetup = { true }) { chatOrganizationRelays(configured) }
        composeRule.mainClock.advanceTimeBy(30_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        composeRule.mainClock.advanceTimeBy(40_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        configured = true
        composeRule.mainClock.advanceTimeBy(10_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
    }

    /** Search and selection remove the button; it comes back with the same warning, not with another quiet minute. */
    @Test fun theWarningSurvivesTheButtonLeavingTheScreen() {
        var visible by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                ChatsNewMessageFabSlot(
                    app,
                    visible,
                    { opens++ },
                    loadRelays = { chatOrganizationRelays(configured = false) },
                    isPublishingSetup = { true },
                )
            }
        }
        composeRule.mainClock.advanceTimeBy(70_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        visible = false
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertDoesNotExist()
        visible = true
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertDoesNotExist()
    }

    /** A read that fails after the warning keeps it, and a usable list that arrives later clears it. */
    @Test fun failedReadsAfterTheWarningKeepItUntilTheListArrives() {
        var lists: AccountRelayListsFfi? = chatOrganizationRelays(configured = false)
        show(publishingSetup = { true }) { lists }
        composeRule.mainClock.advanceTimeBy(70_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        lists = null
        composeRule.mainClock.advanceTimeBy(20_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        lists = chatOrganizationRelays(configured = true)
        composeRule.mainClock.advanceTimeBy(10_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
    }

    /** Settings replaces Chats in the shell. Coming back shows the account's own warning, not another quiet minute. */
    @Test fun theWarningSurvivesAnotherRouteAndBelongsToItsAccount() {
        val notices = ChatRelayNoticesOwner()
        var stack by mutableStateOf(listOf<ShellRoute>(ShellRoute.Chats))
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalChatRelayNotices provides notices) {
                    ShellNavDisplay(stack) { route ->
                        if (route == ShellRoute.Chats) {
                            ChatsNewMessageFabSlot(
                                app,
                                visible = true,
                                { opens++ },
                                loadRelays = { chatOrganizationRelays(configured = false) },
                                isPublishingSetup = { true },
                            )
                        }
                    }
                }
            }
        }

        /** Leaves Chats for Settings and returns. */
        fun visitSettings() {
            composeRule.runOnIdle { stack = listOf(ShellRoute.Chats, ShellRoute.Settings(null)) }
            composeRule.mainClock.advanceTimeBy(2_000)
            fab().assertDoesNotExist()
            composeRule.runOnIdle { stack = listOf(ShellRoute.Chats) }
            composeRule.mainClock.advanceTimeBy(2_000)
        }
        composeRule.mainClock.advanceTimeBy(70_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        visitSettings()
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
        composeRule.runOnIdle { replaceChatOrganizationAccount(app, "bob") }
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        visitSettings()
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        composeRule.runOnIdle { replaceChatOrganizationAccount(app, "alice") }
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
    }

    /** Setup that ends without a receiving list, or whose state needs recovery, still offers the relays. */
    @Test fun setupThatEndsWithoutAnInboxListOffersRelays() {
        var publishing = true
        show(publishingSetup = { publishing }) { chatOrganizationRelays(configured = false) }
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        publishing = false
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
    }

    /** Lists published between the first read and the setup check are read again, never reported as missing. */
    @Test fun setupThatEndsBetweenTwoReadsIsNotReportedAsMissing() {
        var published = false
        show(publishingSetup = { false.also { published = true } }) { chatOrganizationRelays(configured = published) }
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertDoesNotExist()
    }

    /** An account left during its setup cannot change the button of the account that replaced it. */
    @Test fun setupOfTheOldAccountCannotChangeTheNewAccountsFab() {
        var publishing = true
        show(publishingSetup = { it == "alice" && publishing }) { chatOrganizationRelays(configured = it == "bob") }
        composeRule.runOnIdle { replaceChatOrganizationAccount(app, "bob") }
        publishing = false
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertDoesNotExist()
    }

    @Test fun oldAccountResultCannotChangeTheNewAccountsFab() {
        val held = CompletableDeferred<AccountRelayListsFfi?>()
        show { if (it == "alice") held.await() else awaitCancellation() }
        composeRule.runOnIdle { replaceChatOrganizationAccount(app, "bob") }
        held.complete(chatOrganizationRelays(configured = false))
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertDoesNotExist()
    }

    @Test fun capturedCallbackCannotOpenAfterSameFrameAccountReplacement() {
        show { null }
        val action =
            fab().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        composeRule.runOnIdle {
            replaceChatOrganizationAccount(app, "bob")
            action()
        }
        assertEquals(0, opens)
    }

    @Test fun capturedCallbackCannotOpenDuringWipe() {
        show { null }
        val action =
            fab().fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        composeRule.runOnIdle {
            app.wipeInProgress = true
            action()
        }
        assertEquals(0, opens)
    }

    /** Only a list that is known to lack a usable receiving relay changes the button; a failed read does not. */
    @Test fun unavailableAndUnsafeListsFollowActualInboxEvidence() {
        val unsafe = RelayListFfi(10_050uL, listOf("ws://unsafe.example.com"))
        show { if (it == "alice") null else chatOrganizationRelays(true).copy(inbox = unsafe) }
        composeRule.onNodeWithContentDescription(context.getString(R.string.new_message)).assertIsDisplayed()
        composeRule.runOnIdle { replaceChatOrganizationAccount(app, "bob") }
        composeRule.onNodeWithContentDescription(context.getString(R.string.chats_check_relays)).assertIsDisplayed()
    }

    /** The FAB node under test. */
    private fun fab() =
        composeRule.onNode(
            hasClickAction() and (
                hasContentDescription(context.getString(R.string.new_message)) or
                    hasContentDescription(context.getString(R.string.chats_check_relays))
            ),
        )

    /** Shows the surface under test. */
    private fun show(
        publishingSetup: suspend (String) -> Boolean = { false },
        load: suspend (String) -> AccountRelayListsFfi?,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme { ChatsNewMessageFab(app, { opens++ }, load, isPublishingSetup = publishingSetup) }
        }
    }
}

/** Only public synthetic relay lists are represented in these local fixtures. */
internal fun chatOrganizationRelays(configured: Boolean): AccountRelayListsFfi =
    AccountRelayListsFfi(
        complete = configured,
        missing = if (configured) emptyList() else listOf(MissingRelayListKindFfi.INBOX),
        defaultRelays = emptyList(),
        bootstrapRelays = emptyList(),
        nip65 = RelayListFfi(kind = 10_002uL, relays = listOf("wss://posting.example.com")),
        inbox =
            RelayListFfi(
                kind = 10_050uL,
                relays = if (configured) listOf("wss://inbox.example.com") else emptyList(),
            ),
    )
