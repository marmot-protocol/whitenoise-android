package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.LocalComposerPlaceholder
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config

/** Full-screen conversation chrome showing the unified, de-cluttered agent UI in single- and multi-agent chats. */
@Config(qualifiers = "en-w360dp-h780dp-xhdpi")
class AgentConversationChromeScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appState = ChatRowPortFixtures.state(context)

    /** Single-agent DM: clean top bar (no top-right sparkles icon) + single bottom-left agent icon & compact popup. */
    @Test fun singleAgentChromeLight() {
        renderConversation(
            title = "Codex",
            subtitle = null,
            entries = listOf(codex),
            popup = {
                AgentSelectorMenuContent(
                    entries = listOf(codex),
                    onSetting = { _, _ -> },
                    onDetails = {},
                )
            },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_single_light.png")
    }

    /** Multi-agent group (untargeted): clean top bar, the working Codex's mark with no badge, compact 3-row list. */
    @Test fun multiAgentChromeLight() {
        renderConversation(
            title = "Engineering",
            subtitle = "5 members",
            entries = listOf(codex, claude, gemini),
            popup = {
                AgentSelectorMenuContent(
                    entries = listOf(codex, claude, gemini),
                    onSetting = { _, _ -> },
                    onDetails = {},
                    onTarget = {},
                )
            },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_multi_light.png")
    }

    /** Multi-agent group (targeted): the button keeps the working Codex; drill-in shows Mention + Model. */
    @Test fun multiAgentTargetedDrillInLight() {
        val targetedClaude = claude.copy(targeted = true)
        renderConversation(
            title = "Engineering",
            subtitle = "5 members",
            entries = listOf(codex, targetedClaude, gemini),
            popup = {
                AgentSelectorAgentPageContent(
                    entry = targetedClaude,
                    onBack = {},
                    onSetting = {},
                    onDetails = {},
                    onTarget = {},
                )
            },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_multi_targeted_light.png")
    }

    /** Two agents working at once: the button keeps one agent's mark with the other behind it; the list names both. */
    @Test fun multiAgentTwoWorkingLight() {
        val entries = listOf(codex, claude.copy(status = AgentStatus.Working), gemini.copy(status = AgentStatus.Idle))
        renderConversation(
            title = "Engineering",
            subtitle = "5 members",
            entries = entries,
            popup = { AgentSelectorMenuContent(entries, onSetting = { _, _ -> }, onDetails = {}, onTarget = {}) },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_two_working_light.png")
    }

    /** The first menu view names the agent the viewer's messages go to, checked, while another agent works. */
    @Test fun multiAgentTargetedRootLight() = recordTargetedRoot(dark = false, "light")

    /** The same targeted first menu view in the AMOLED theme. */
    @Test fun multiAgentTargetedRootDark() = recordTargetedRoot(dark = true, "dark")

    /** A group with one agent the viewer's messages mention: the button marks the choice without a corner badge. */
    @Test fun singleAgentGroupTargetedLight() {
        val entries = listOf(claude.copy(targeted = true))
        renderConversation(
            title = "Design review",
            subtitle = "3 members",
            entries = entries,
            popup = { AgentSelectorMenuContent(entries, onSetting = { _, _ -> }, onDetails = {}, onTarget = {}) },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_single_group_targeted_light.png")
    }

    /** A group whose agent answers only mentions and replies says how to ask it in the empty composer. */
    @Test fun mentionHintLight() = recordMentionHint(dark = false, "light")

    /** The mention hint in the AMOLED theme. */
    @Test fun mentionHintDark() = recordMentionHint(dark = true, "dark")

    /** Without a hint the empty composer keeps its usual Message placeholder. */
    @Test fun noHintKeepsTheMessagePlaceholder() {
        renderConversation(title = "Design review", subtitle = "3 members", entries = listOf(claude), popup = {})
        rule.onNodeWithText("Message", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Mention Claude Code to ask it", useUnmergedTree = true).assertDoesNotExist()
    }

    /** Records the group chat with Claude Code targeted and the agent menu open at its root. */
    private fun recordTargetedRoot(
        dark: Boolean,
        suffix: String,
    ) {
        val entries = listOf(codex, claude.copy(targeted = true), gemini)
        renderConversation(
            title = "Engineering",
            subtitle = "5 members",
            entries = entries,
            popup = { AgentSelectorMenuContent(entries, onSetting = { _, _ -> }, onDetails = {}, onTarget = {}) },
            dark = dark,
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_targeted_root_$suffix.png")
    }

    /** Records a group chat whose only agent answers mentions, with the composer showing the mention hint. */
    private fun recordMentionHint(
        dark: Boolean,
        suffix: String,
    ) {
        renderConversation(
            title = "Design review",
            subtitle = "3 members",
            entries = listOf(claude),
            popup = {},
            dark = dark,
            placeholder = "Mention Claude Code to ask it",
        )
        rule.onNodeWithText("Mention Claude Code to ask it", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Message", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_mention_hint_$suffix.png")
    }

    /** Shows the conversation chrome with [entries] on the Agent button, [popup] open, and [placeholder] in the composer. */
    private fun renderConversation(
        title: String,
        subtitle: String?,
        entries: List<AgentSelectorEntry>,
        popup: @Composable () -> Unit,
        dark: Boolean = false,
        placeholder: String? = null,
    ) {
        rule.setContent {
            ShotsTheme(darkTheme = dark, amoled = dark) {
                CompositionLocalProvider(LocalComposerPlaceholder provides placeholder) {
                    ConversationChromePreview(
                        title = title,
                        subtitle = subtitle,
                        entries = entries,
                        popup = popup,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ConversationChromePreview(
        title: String,
        subtitle: String?,
        entries: List<AgentSelectorEntry>,
        popup: @Composable () -> Unit,
    ) {
        val slot: ComposerAgentSlot =
            remember(entries) {
                { modifier, enabled, canActivate ->
                    AgentComposerSelector(
                        entries = entries,
                        onSet = { _, _, _ -> },
                        onDetails = {},
                        modifier = modifier,
                        enabled = enabled,
                        canActivate = canActivate,
                        onTarget = if (subtitle != null) ({}) else null,
                    )
                }
            }
        Scaffold(
            modifier = Modifier.fillMaxSize().testTag(ROOT_TAG),
            topBar = { ChromeTopBar(title, subtitle) },
            bottomBar = {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> },
                    initialDraft = TextFieldValue(""),
                    appState = appState,
                    onPickFromGallery = {},
                    agentSelector = slot,
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = WhiteNoiseSpacing.Section, vertical = WhiteNoiseSpacing.Related),
                    verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                ) {
                    SampleBubble("Can you check the latest benchmark results?", outgoing = true)
                    SampleBubble(
                        "Cold startup is down 39% and conversation open is 3× faster on Pixel 6a.",
                        outgoing = false,
                    )
                }
                Box(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 10.dp)) {
                    popup()
                }
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun ChromeTopBar(
        title: String,
        subtitle: String?,
    ) {
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = {}) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back")
                }
            },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Avatar(title = title, seed = title, size = 36.dp)
                    Column {
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        subtitle?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
        )
    }

    @Composable
    private fun SampleBubble(
        text: String,
        outgoing: Boolean,
    ) {
        Box(Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier.align(if (outgoing) Alignment.CenterEnd else Alignment.CenterStart),
                shape = RoundedCornerShape(18.dp),
                color =
                    if (outgoing) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
            ) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }

    private companion object {
        const val ROOT_TAG = "agent-chrome-root"

        fun setting(
            id: String,
            label: String,
            value: String,
            options: List<String>,
            enabled: Boolean = true,
        ) = AgentSelectorSetting(AgentSessionSetting(id, label, value, options), enabled)

        val codex =
            AgentSelectorEntry(
                pubkeyHex = "a1".repeat(32),
                name = "Codex",
                pictureUrl = null,
                status = AgentStatus.Working,
                session = "session-1",
                lab = AgentLab.OpenAi,
                settings =
                    listOf(
                        setting("model", "Model", "gpt-5.1", listOf("gpt-5.1", "gpt-5.1-codex")),
                        setting("effort", "Reasoning effort", "medium", listOf("low", "medium", "high")),
                        setting("sandbox", "Sandbox", "read-only", listOf("read-only"), enabled = false),
                    ),
            )
        val claude =
            AgentSelectorEntry(
                pubkeyHex = "b2".repeat(32),
                name = "Claude Code",
                pictureUrl = null,
                status = AgentStatus.Idle,
                session = "session-1",
                lab = AgentLab.Anthropic,
                settings =
                    listOf(
                        setting("model", "Model", "claude-sonnet-4-5", listOf("claude-sonnet-4-5", "claude-opus-4-1")),
                        setting("sandbox", "Sandbox", "workspace-write", listOf("read-only"), enabled = false),
                    ),
            )
        val gemini =
            AgentSelectorEntry(
                pubkeyHex = "c3".repeat(32),
                name = "Gemini CLI",
                pictureUrl = null,
                status = AgentStatus.WaitingForYou,
                session = "session-1",
                lab = AgentLab.Google,
                settings =
                    listOf(
                        setting("model", "Model", "gemini-2.5-pro", listOf("gemini-2.5-pro", "gemini-2.5-flash")),
                    ),
            )
    }
}
