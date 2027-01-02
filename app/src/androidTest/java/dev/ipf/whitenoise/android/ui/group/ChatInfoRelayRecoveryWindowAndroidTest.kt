package dev.ipf.whitenoise.android.ui.group

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NetworkProxyUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.LocalShellPlaybackHost
import dev.ipf.whitenoise.android.ui.conversation.ShellLeaveDestination
import dev.ipf.whitenoise.android.ui.conversation.ShellPlaybackHost
import dev.ipf.whitenoise.android.ui.settings.NetworkProxyRelayRecoveryGuard
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatInfoRelayRecoveryWindowAndroidTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /**
     * Checks the warning's accessibility semantics and target size, then verifies that Back dismisses the dialog
     * and confirming invokes the Relays callback once.
     */
    @Test fun warningIsAccessibleAndOnlyTheRelaysActionNavigates() {
        var relayOpens = 0
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                ChatEncryptionStatusSection(
                    status = ChatEncryptionStatus.UPGRADED_NOT_RECEIVED,
                    onOpenAccountRelays = { relayOpens++ },
                )
            }
        }

        val warning = composeRule.onNodeWithTag("chat_info.relay_recovery")
        val label = composeRule.activity.getString(R.string.chats_check_relays)
        val relays = composeRule.onNodeWithTag("confirmation.confirm")
        warning
            .assertIsDisplayed()
            .assertHasClickAction()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertContentDescriptionEquals(label)
            .assertWidthIsEqualTo(48.dp)
            .assertHeightIsEqualTo(48.dp)
            .performClick()
        relays.assertIsDisplayed()
        Espresso.pressBack()
        relays.assertDoesNotExist()
        warning.assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, relayOpens) }

        warning.performClick()
        relays.assertIsDisplayed().performClick()
        relays.assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(1, relayOpens) }
    }

    /** Keep editing cancels the real dialog's pending Relays request even when its exit animation is still running. */
    @Test fun keepEditingCancelsRelayRecoveryWhileAProxySaveFinishes() {
        val host =
            composeRule.runOnUiThread {
                val context = composeRule.activity.applicationContext
                ShellPlaybackHost(
                    WhiteNoiseAppState(
                        context = context,
                        draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                        accountIdHexResolver = { null },
                        accounts = emptyList(),
                        activeAccountRef = null,
                    ),
                ) {}
            }
        var relayOpens = 0
        var proxy by mutableStateOf(NetworkProxyUiState(loaded = true, saving = true))
        var hasChanges by mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(LocalShellPlaybackHost provides host) {
                    NetworkProxyRelayRecoveryGuard(proxy, hasChanges, onDiscard = {})
                }
            }
        }
        composeRule.runOnIdle { host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { relayOpens++ } }
        val keepEditing = composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        try {
            keepEditing.performClick()
            composeRule.runOnIdle {
                proxy = proxy.copy(saving = false)
                hasChanges = false
            }
            composeRule.mainClock.advanceTimeBy(800)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        keepEditing.assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(0, relayOpens)
            host.runAfterLeaveGuards(ShellLeaveDestination.AccountRelays) { relayOpens++ }
            assertEquals(1, relayOpens)
        }
    }
}
