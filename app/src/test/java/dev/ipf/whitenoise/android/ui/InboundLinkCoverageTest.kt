package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.ui.common.STARTUP_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class InboundLinkCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun personalInviteWaitsForOnboardingAndUnlockThenOnlyQueuesTheProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = readyAccountFixture(context)
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        val handled = mutableListOf<String>()
        val pending = mutableStateOf<String?>(INVITE)
        setPhase(app, AppPhase.Onboarding)
        try {
            composeRule.setContent {
                InboundLinkEffect(
                    pending.value,
                    app,
                    profileEntryTicket = null,
                    onProfilePayloadHandled = {
                        handled += it
                        pending.value = null
                    },
                    onChatLinkResolved = { _, _ -> error("An invite must never open a chat") },
                    showChatLinkOutcome = { error("An invite must never resolve a chat") },
                )
            }
            composeRule.runOnIdle {
                assertNull(app.pendingProfileNpub)
                assertEquals(emptyList<String>(), handled)
                app.setAppLockScreenVisibleForTest(true)
                setPhase(app, AppPhase.Ready)
            }
            composeRule.runOnIdle {
                assertNull(app.pendingProfileNpub)
                assertEquals(emptyList<String>(), handled)
                app.setAppLockScreenVisibleForTest(false)
            }
            composeRule.runOnIdle {
                assertEquals(INVITER, app.pendingProfileNpub)
                assertEquals(listOf(INVITE), handled)
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun personalInviteForAReplacedAccountIsConsumedWithoutOpeningAProfile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = readyAccountFixture(context)
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        val handled = mutableListOf<String>()
        try {
            composeRule.setContent {
                InboundLinkEffect(
                    INVITE,
                    app,
                    profileEntryTicket = null,
                    onProfilePayloadHandled = { handled += it },
                    onChatLinkResolved = { _, _ -> error("An invite must never open a chat") },
                    showChatLinkOutcome = { error("An invite must never resolve a chat") },
                    personalInviteAccountRef = "previous-account",
                )
            }
            composeRule.runOnIdle {
                assertNull(app.pendingProfileNpub)
                assertEquals(listOf(INVITE), handled)
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun unknownAndMalformedLinksAreConsumedAndLeaveTheAppUsable() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fixture = readyAccountFixture(context)
        runBlocking { fixture.bootstrap() }
        val app = fixture.appState
        app.markDefaultNotificationsEnableAttempted()
        val shell = MainShellStateHolder(app, SavedStateHandle())
        val pending = mutableStateOf<String?>("marmot://foo")
        val handled = mutableListOf<String>()
        val visible = mutableStateOf(true)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    if (visible.value) {
                        WhiteNoiseApp(
                            app,
                            shell,
                            0,
                            0,
                            inboundProfilePayload = pending.value,
                            onProfilePayloadHandled = { link ->
                                handled += link
                                if (pending.value == link) pending.value = null
                            },
                        )
                    }
                }
            }
            composeRule.runOnIdle { assertEquals(listOf("marmot://foo"), handled) }
            composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertDoesNotExist()
            composeRule.onNodeWithText(context.getString(R.string.toast_unsupported_link)).assertExists()
            composeRule.onNodeWithText("Existing chat").assertExists()

            composeRule.runOnIdle { pending.value = "marmot://profile/not-an-npub" }
            composeRule.runOnIdle { assertEquals(listOf("marmot://foo", "marmot://profile/not-an-npub"), handled) }
            composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertDoesNotExist()
        } finally {
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
            composeRule.waitForIdle()
            fixture.close()
        }
    }

    private fun setPhase(
        app: WhiteNoiseAppState,
        phase: AppPhase,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(app, phase)
    }

    private fun readyAccountFixture(context: Context): NotificationBootstrapTestFixture {
        val account =
            AccountSummaryFfi(
                label = "fixture",
                accountIdHex = "a".repeat(64),
                localSigning = true,
                externalSigning = false,
                signedOut = false,
                running = true,
                unlinked = false,
            )
        val row = chatRow("b".repeat(64)).copy(title = "Existing chat", groupName = "Existing chat")
        return NotificationBootstrapTestFixture(
            context,
            accounts = listOf(account),
            chatListRows = listOf(row),
            emitStartupNotification = false,
        )
    }

    private companion object {
        const val INVITER = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkwsyjh6w6"
        const val INVITE = "https://www.whitenoise.chat/invite#$INVITER"
    }
}
