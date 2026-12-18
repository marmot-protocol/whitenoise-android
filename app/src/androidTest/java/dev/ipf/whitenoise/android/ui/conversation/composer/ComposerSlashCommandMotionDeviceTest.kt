package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentCommandSet
import dev.ipf.whitenoise.android.core.agent.AgentSessionCommand
import dev.ipf.whitenoise.android.state.ComposerShortcut
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.emptyTimelinePage
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Clockless real-device verification that the slash-command button opens the command palette with the
 * keyboard left closed, and that picking a command raises the keyboard for its arguments.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ComposerSlashCommandMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    /** Exercises the closed-keyboard tap, Back, a command pick, and a second tap to dismiss. */
    @Test
    fun slashCommandButtonOpensPaletteWithKeyboardClosed() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        renderSlashComposer()
        val shortcutRes = "composer.shortcut.${ComposerShortcut.Commands.id}"
        val slash = checkNotNull(device.wait(Until.findObject(By.res(shortcutRes)), TIMEOUT_MS))
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        scenario.scenario.traceMotionFrames("slash") { mark ->
            mark("open")
            slash.click()
            assertNotNull(device.wait(Until.findObject(By.textContains("/compact")), TIMEOUT_MS))
            assertFalse("the slash command palette must leave the keyboard closed", waitForIme(visible = true))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            mark("back")
            device.pressBack()
            assertTrue("Back closes the palette", device.wait(Until.gone(By.textContains("/autocompact")), TIMEOUT_MS))
            assertFalse(waitForIme(visible = true))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            mark("reopen")
            checkNotNull(device.wait(Until.findObject(By.res(shortcutRes)), TIMEOUT_MS)).click()
            val compact = checkNotNull(device.wait(Until.findObject(By.textContains("/compact")), TIMEOUT_MS))
            mark("pick")
            compact.click()
            assertTrue(device.wait(Until.gone(By.textContains("/autocompact")), TIMEOUT_MS))
            assertTrue("picking a command raises the keyboard for its arguments", waitForIme(visible = true))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            mark("hide_ime")
            device.pressBack()
            assertTrue("Back should dismiss the keyboard", waitForIme(visible = false))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            mark("open_with_draft")
            checkNotNull(device.wait(Until.findObject(By.res(shortcutRes)), TIMEOUT_MS)).click()
            assertNotNull(device.wait(Until.findObject(By.textContains("/autocompact")), TIMEOUT_MS))
            SystemClock.sleep(INSPECTION_PAUSE_MS)

            mark("close_with_draft")
            checkNotNull(device.wait(Until.findObject(By.res(shortcutRes)), TIMEOUT_MS)).click()
            assertTrue(device.wait(Until.gone(By.textContains("/autocompact")), TIMEOUT_MS))
            SystemClock.sleep(INSPECTION_PAUSE_MS)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Suppress("DEPRECATION")
    private fun renderSlashComposer() {
        val appState = createSlashComposerAppState()
        var draft = TextFieldValue("")
        scenario.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            activity.setContent {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .semantics { testTagsAsResourceId = true },
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .align(Alignment.TopStart)
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 96.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.surfaceContainer,
                            ) {
                                Text(
                                    text = "Agent ready. Tap / to run a session command.",
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                )
                            }
                        }
                        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                            ComposerBar(
                                appState = appState,
                                replyingTo = null,
                                messageTextCopy = MessageTextCopy.Default,
                                onCancelReply = {},
                                onSend = { _, _ -> },
                                onPickFromGallery = {},
                                onPickDocument = {},
                                initialDraft = draft,
                                onDraftChange = { value, _ -> draft = value },
                                agentCommands = listOf(agentCommands),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun createSlashComposerAppState() =
        run {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val toolbar =
                ComposerToolbarSettings(
                    listOf(ComposerShortcut.More, ComposerShortcut.Emoji, ComposerShortcut.Commands),
                )
            context
                .getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .putString("composer_toolbar_v1", toolbar.encode())
                .commit()

            val group = conversationTimelineTestGroup()
            val scripted =
                ScriptedConversationLiveSubscriptions(
                    listOf(ScriptedConversationTimelineSubscription(emptyTimelinePage())),
                    group,
                )
            conversationTimelineTestAppState(scripted.subscriptions)
        }

    private fun waitForIme(visible: Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (imeVisible() == visible) return true
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        return imeVisible() == visible
    }

    private fun imeVisible(): Boolean {
        var shown = false
        scenario.scenario.onActivity { activity ->
            shown =
                ViewCompat
                    .getRootWindowInsets(activity.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return shown
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val INSPECTION_PAUSE_MS = 950L
        const val POLL_INTERVAL_MS = 50L

        val agentCommands =
            AgentCommandSet(
                agentPubkeyHex = "aa".repeat(32),
                agentName = "Claude",
                commands =
                    listOf(
                        AgentSessionCommand("compact", "", "Summarise the conversation to free context"),
                        AgentSessionCommand("model", "<name>", "Switch the model for this session"),
                        AgentSessionCommand("autocompact", "on|off", "Compact automatically when context runs low"),
                        AgentSessionCommand("plan", "[topic]", "Draft a step-by-step plan before editing"),
                        AgentSessionCommand("review", "[path]", "Review the current changes"),
                        AgentSessionCommand("clear", "", "Reset session history"),
                    ),
            )
    }
}
