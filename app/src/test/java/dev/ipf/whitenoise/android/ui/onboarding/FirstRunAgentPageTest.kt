package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.RecordingIdentityLoginCalls
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signInTestAppState
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.common.ExplanationHost
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Connect your agent on first launch: reading it creates nothing, and only Copy or Share starts account setup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class FirstRunAgentPageTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** Both Back paths return to the same suggested name without setup, a queued tap or a missing-key error. */
    @Test fun openingAndLeavingCreatesNothing() {
        val state = openAgentPage()
        rule.onNodeWithTag("ai_agents.setup_requirement").assertIsDisplayed()
        rule.onNodeWithText("The prompt shares only your public key.").assertIsDisplayed()
        rule.onNodeWithTag("ai_agents.public_key_unavailable").assertDoesNotExist()
        rule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
        rule.onNodeWithText("Hello, Cedar Wren").assertIsDisplayed()
        rule.onNodeWithTag("first_run.agent").performClick()
        rule.onNodeWithTag("ai_agents.copy_setup_prompt").assertIsEnabled()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithText("Hello, Cedar Wren").assertIsDisplayed()
        rule.runOnIdle {
            assertEquals("Cedar Wren", state.firstRunChats.nickname)
            assertFalse(state.firstRunChats.started)
            assertNull(state.firstRunChats.pendingAction)
        }
    }

    /** Copy needs a key, so it starts setup and waits. */
    @Test fun copyStartsSetup() = startsSetup("copy_setup_prompt", AgentPromptAction.Copy)

    /** Share needs a key, so it starts setup and waits. */
    @Test fun shareStartsSetup() = startsSetup("share_setup_prompt", AgentPromptAction.Share)

    /** The fixture has no runtime, so setup stays in progress with the tap queued for the created account. */
    private fun startsSetup(
        tag: String,
        expected: AgentPromptAction,
    ) {
        val state = openAgentPage()
        val setup = state.firstRunChats
        rule.onNodeWithTag("ai_agents.$tag").assertIsEnabled().performClick()
        rule.waitUntil(10_000) { setup.started }
        rule.runOnIdle { assertEquals(WelcomeAction.ConnectAgent.name, setup.pendingAction) }
        rule.onNodeWithTag("ai_agents.$tag").assertDoesNotExist()
        state.mutationsScope.cancel()
        assertEquals(expected, setup.promptTap.action)
    }

    /** Holding Copy says that the tap creates the account, never the Settings promise that nothing changes. */
    @Test fun copyHelpSaysTheTapCreatesTheAccount() {
        val state = appState()
        rule.setContent { WhiteNoiseTheme { ExplanationHost { OnboardingRoute(state) } } }
        rule.onNodeWithTag("first_run.agent").performClick()
        rule.onNodeWithTag("ai_agents.copy_setup_prompt").performTouchInput { longClick() }
        val app = ApplicationProvider.getApplicationContext<Context>()
        val help = app.getString(R.string.explanation_first_start_ai_setup_prompt)
        rule.onNodeWithTag("explanation.body", useUnmergedTree = true).assertTextEquals(help)
    }

    /** A failed setup names the agent under Retry and keeps the tap for the account that Retry creates. */
    @Test fun failedSetupOffersRetryForTheAgent() {
        val state = appState()
        val setup = state.firstRunChats
        setup.queue(WelcomeAction.ConnectAgent.name, prompt = AgentPromptAction.Copy)
        assertFalse(runBlocking { setup.connect { error("offline") } })
        rule.setContent { WhiteNoiseTheme { OnboardingRoute(state) } }
        rule.onNodeWithTag("first_run.retry").assertTextEquals("Retry", "Connect your agent")
        runBlocking { setup.connect { setup.recordCreated("first-run", it) } }
        assertEquals(AgentPromptAction.Copy, setup.promptTap.action)
    }

    /** Opens the page from the first-launch row, with no account. */
    private fun openAgentPage(): WhiteNoiseAppState {
        val state = appState()
        rule.setContent { WhiteNoiseTheme { OnboardingRoute(state) } }
        rule.onNodeWithTag("first_run.agent").performClick()
        return state
    }

    /** An app without accounts that has already suggested a name. */
    private fun appState(): WhiteNoiseAppState {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val state =
            signInTestAppState(app, RecordingIdentityLoginCalls(loginFails = { error("unexpected sign-in") }))
        state.firstRunChats.updateNickname("Cedar Wren")
        return state
    }
}
