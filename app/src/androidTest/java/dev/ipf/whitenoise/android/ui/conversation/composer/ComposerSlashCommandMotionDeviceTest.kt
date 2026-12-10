package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.os.SystemClock
import android.view.WindowManager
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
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
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-device verification of the slash-command button opening the keyboard and command palette
 * smoothly together without a Frame-1 pop-big -> Frame-2 snap-small jump on AMOLED.
 */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ComposerSlashCommandMotionDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<BackOptInFixtureActivity>()

    @Before
    @Suppress("DEPRECATION")
    fun configureWindow() {
        composeRule.runOnUiThread {
            composeRule.activity.enableEdgeToEdge()
            composeRule.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    @Test
    fun slashCommandButtonOpensKeyboardAndPaletteSmoothly() {
        renderSlashComposer()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        pauseForInspection()

        val shortcutTag = "composer.shortcut.${ComposerShortcut.Commands.id}"
        composeRule.onNodeWithTag(shortcutTag).assertIsDisplayed()
        tapInRealTime(device, shortcutTag)
        composeRule.waitUntil(TIMEOUT_MS) { imeVisible() && paletteCount() == 1 }
        assertTrue("keyboard should open alongside slash command palette", imeVisible())
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        composeRule.onNode(hasSetTextAction()).performTextInput("co")
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        tapInRealTime(device, "composer.agent_command.compact")
        composeRule.waitUntil(TIMEOUT_MS) { paletteCount() == 0 }
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        device.pressBack()
        SystemClock.sleep(INSPECTION_PAUSE_MS)
        composeRule.waitUntil(TIMEOUT_MS) { !imeVisible() }

        tapInRealTime(device, shortcutTag)
        composeRule.waitUntil(TIMEOUT_MS) { paletteCount() == 1 }
        SystemClock.sleep(INSPECTION_PAUSE_MS)

        tapInRealTime(device, shortcutTag)
        composeRule.waitUntil(TIMEOUT_MS) { paletteCount() == 0 }
        SystemClock.sleep(INSPECTION_PAUSE_MS)
    }

    private fun tapInRealTime(
        device: UiDevice,
        tag: String,
    ) {
        val bounds = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow
        device.click(bounds.center.x.toInt(), bounds.center.y.toInt())
        SystemClock.sleep(INSPECTION_PAUSE_MS)
    }

    private fun renderSlashComposer() {
        val appState = createSlashComposerAppState()
        var draft = TextFieldValue("")
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = true, amoled = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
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
        composeRule.waitForIdle()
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

    private fun paletteCount(): Int =
        composeRule
            .onAllNodesWithTag(AGENT_COMMAND_SUGGESTIONS_TEST_TAG, useUnmergedTree = true)
            .fetchSemanticsNodes()
            .size

    private fun imeVisible(): Boolean =
        composeRule.runOnUiThread {
            checkNotNull(ViewCompat.getRootWindowInsets(composeRule.activity.window.decorView))
                .isVisible(WindowInsetsCompat.Type.ime())
        }

    private fun pauseForInspection() {
        SystemClock.sleep(INSPECTION_PAUSE_MS)
        composeRule.waitForIdle()
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val INSPECTION_PAUSE_MS = 850L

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
