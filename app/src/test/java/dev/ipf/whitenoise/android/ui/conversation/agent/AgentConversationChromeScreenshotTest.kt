package dev.ipf.whitenoise.android.ui.conversation.agent

import android.content.Context
import android.content.res.Configuration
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAgentSlot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.LocalComposerPlaceholder
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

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
                    onPickTarget = {},
                )
            },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_multi_light.png")
    }

    /** Multi-agent group (targeted): the button badges Claude beside the working Codex; drill-in shows Model. */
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
            popup = {
                AgentSelectorMenuContent(
                    entries,
                    onSetting = { _, _ -> },
                    onDetails = {},
                    onTarget = {},
                    onPickTarget = {},
                )
            },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_two_working_light.png")
    }

    /** The first menu view names the agent the viewer's messages go to, checked, while another agent works. */
    @Test fun multiAgentTargetedRootLight() = recordTargetedRoot(dark = false, "light")

    /** The same targeted first menu view in the AMOLED theme. */
    @Test fun multiAgentTargetedRootDark() = recordTargetedRoot(dark = true, "dark")

    /** A group with one agent the viewer's messages mention shows its badge and checked menu action. */
    @Test fun singleAgentGroupTargetedLight() {
        val entries = listOf(claude.copy(targeted = true))
        renderConversation(
            title = "Design review",
            subtitle = "3 members",
            entries = entries,
            popup = {
                AgentSelectorMenuContent(
                    entries,
                    onSetting = { _, _ -> },
                    onDetails = {},
                    onTarget = {},
                    onPickTarget = {},
                )
            },
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_single_group_targeted_light.png")
    }

    /** A group whose agent answers only mentions and replies says how to ask it in the empty composer. */
    @Test fun mentionHintLight() = recordMentionHint(false, "light", listOf(claude), requiredVisiblePrefix = "@ to ask")

    /** The mention hint in the AMOLED theme. */
    @Test fun mentionHintDark() = recordMentionHint(true, "dark", listOf(claude), requiredVisiblePrefix = "@ to ask")

    /** Records the recipient names and split-caption cue in the light theme. */
    @Test fun recipientPreviewLight() = recordRecipientPreview(dark = false, fontScale = 1f, suffix = "light")

    /** Checks recipient names and Send at large font scale in RTL AMOLED. */
    @Test fun recipientPreviewAmoledRtl() = recordRecipientPreview(true, 1.8f, "amoled_rtl_large", rtl = true)

    /** A group with several mention-only agents keeps the full instruction visible at 360 dp. */
    @Test fun mentionHintMultiAgentLight() =
        recordMentionHint(
            dark = false,
            suffix = "multi_light",
            entries = listOf(claude, codex),
            requiredVisiblePrefix = "@ to ask agents",
            requireFullText = true,
        )

    /** German keeps the instruction before the agent's name at 360 dp. */
    @Config(qualifiers = "de-w360dp-h780dp-xhdpi")
    @Test
    fun mentionHintGermanLight() =
        recordMentionHint(
            dark = false,
            suffix = "de",
            entries = listOf(claude),
            requiredVisiblePrefix = "Mit @ fragen",
        )

    /** Turkish keeps the instruction before the agent's name at 360 dp. */
    @Config(qualifiers = "tr-w360dp-h780dp-xhdpi")
    @Test
    fun mentionHintTurkishLight() =
        recordMentionHint(
            dark = false,
            suffix = "tr",
            entries = listOf(claude),
            requiredVisiblePrefix = "@ ile sor",
        )

    /** At a large font scale, the mention hint keeps the full instruction visible and cuts only the trailing name. */
    @Test fun mentionHintLargeFontLight() =
        recordMentionHint(
            dark = false,
            suffix = "large_font",
            entries = listOf(claude),
            fontScale = 1.3f,
            requiredVisiblePrefix = "@ to ask",
        )

    /** Every shipped locale keeps the singular ask instruction and full plural hint visible at 360 dp. */
    @Test fun allShippedLocalesFitMentionHintInstructionAt360dp() {
        val localeTags = listOf("en", "de", "es", "fi", "fr", "it", "pt", "ru", "tr", "zh", "zh-Hant")
        val placeholderState = mutableStateOf<String?>(null)
        renderConversation(
            title = "Design review",
            subtitle = "3 members",
            entries = listOf(claude, codex),
            popup = {},
            placeholderProvider = { placeholderState.value },
        )
        val failures = mutableListOf<String>()
        for (tag in localeTags) {
            val config = Configuration(context.resources.configuration)
            config.setLocale(Locale.forLanguageTag(tag))
            val localized = context.createConfigurationContext(config)
            val plural = localized.getString(R.string.composer_hint_mention_agents)
            placeholderState.value = plural
            rule.waitForIdle()
            runCatching {
                assertMentionHintVisible(plural, requiredVisiblePrefix = plural, requireFullText = true)
            }.onFailure { failures += "$tag plural: ${it.message}" }

            val singular = localized.getString(R.string.composer_hint_mention_agent, claude.name)
            val instructionPrefix = singular.substringBefore(claude.name).trimEnd()
            assertTrue(
                "Locale $tag must put ask instruction before agent name: '$singular'",
                instructionPrefix.isNotEmpty(),
            )
            placeholderState.value = singular
            rule.waitForIdle()
            runCatching {
                assertMentionHintVisible(singular, requiredVisiblePrefix = instructionPrefix, requireFullText = false)
            }.onFailure { failures += "$tag singular: ${it.message}" }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** Without a hint the empty composer keeps its usual Message placeholder. */
    @Test fun noHintKeepsTheMessagePlaceholder() {
        renderConversation(title = "Design review", subtitle = "3 members", entries = listOf(claude), popup = {})
        rule.onNodeWithText("Message", useUnmergedTree = true).assertExists()
        val expectedHint = context.getString(R.string.composer_hint_mention_agent, claude.name)
        rule.onNodeWithText(expectedHint, useUnmergedTree = true).assertDoesNotExist()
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
            popup = {
                AgentSelectorMenuContent(
                    entries,
                    onSetting = { _, _ -> },
                    onDetails = {},
                    onTarget = {},
                    onPickTarget = {},
                )
            },
            dark = dark,
        )
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_targeted_root_$suffix.png")
    }

    /** Records a group chat whose mention-only agents compute the composer hint through [agentComposerHint]. */
    @Suppress("LongParameterList") // Screenshot helper covering theme, locale, font scale and layout visibility.
    private fun recordMentionHint(
        dark: Boolean,
        suffix: String,
        entries: List<AgentSelectorEntry>,
        fontScale: Float = 1f,
        requiredVisiblePrefix: String,
        requireFullText: Boolean = false,
    ) {
        val slots = entries.map(::mentionOnlySlot)
        val expectedHint =
            if (entries.size == 1) {
                context.getString(R.string.composer_hint_mention_agent, entries.single().name)
            } else {
                context.getString(R.string.composer_hint_mention_agents)
            }
        renderConversation(
            title = "Design review",
            subtitle = "3 members",
            entries = entries,
            popup = {},
            dark = dark,
            fontScale = fontScale,
            placeholderProvider = {
                agentComposerHint(slots, VIEWER_HEX) { key -> entries.first { it.pubkeyHex == key }.name }
            },
        )
        assertMentionHintVisible(expectedHint, requiredVisiblePrefix, requireFullText)
        rule.onNodeWithText(context.getString(R.string.message), useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_mention_hint_$suffix.png")
    }

    /** Verifies via [SemanticsActions.GetTextLayoutResult] that the rendered line shows [requiredVisiblePrefix]. */
    private fun assertMentionHintVisible(
        expectedHint: String,
        requiredVisiblePrefix: String,
        requireFullText: Boolean,
    ) {
        val node = rule.onNodeWithText(expectedHint, useUnmergedTree = true).assertExists()
        val layouts = mutableListOf<TextLayoutResult>()
        val invoked =
            node
                .fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult]
                .action
                ?.invoke(layouts) == true
        assertTrue("Expected GetTextLayoutResult on composer hint '$expectedHint'", invoked && layouts.isNotEmpty())
        val layout = layouts.single()
        val ellipsized = layout.isLineEllipsized(0)
        val visibleEnd = layout.getLineEnd(0, visibleEnd = true)
        val visibleText = expectedHint.substring(0, visibleEnd)
        if (requireFullText) {
            assertFalse("Expected full hint '$expectedHint' without ellipsis, saw '$visibleText'", ellipsized)
        }
        assertTrue(
            "Expected rendered hint '$visibleText' (ellipsized=$ellipsized) to show '$requiredVisiblePrefix'",
            visibleText.startsWith(requiredVisiblePrefix),
        )
    }

    /** Captures the recipient cue, attachment preview, composer and Send together. */
    private fun recordRecipientPreview(
        dark: Boolean,
        fontScale: Float,
        suffix: String,
        rtl: Boolean = false,
    ) {
        renderConversation(
            title = "Agent group",
            subtitle = "3 members",
            entries = listOf(codex, claude),
            popup = {},
            dark = dark,
            fontScale = fontScale,
            recipientNames = listOf(codex.name, claude.name),
            recipientLayoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            captionedCollection = rtl,
        )
        rule.onNodeWithText("Addressed to", substring = true, useUnmergedTree = true).assertIsDisplayed()
        val splitCaption = context.getString(R.string.composer_agent_split_caption)
        val captionScope = rule.onNodeWithText(splitCaption, useUnmergedTree = true)
        if (rtl) {
            captionScope.assertIsDisplayed()
            val layouts = mutableListOf<TextLayoutResult>()
            assertTrue(
                captionScope
                    .fetchSemanticsNode()
                    .config[SemanticsActions.GetTextLayoutResult]
                    .action
                    ?.invoke(layouts) == true,
            )
            assertEquals(ResolvedTextDirection.Ltr, layouts.single().getParagraphDirection(0))
        } else {
            captionScope.assertDoesNotExist()
        }
        val root = rule.onNodeWithTag(ROOT_TAG).fetchSemanticsNode().boundsInRoot
        val send = rule.onNodeWithContentDescription(context.getString(R.string.send)).fetchSemanticsNode().boundsInRoot
        val sendAtTrailingEdge = if (rtl) send.center.x < root.center.x else send.center.x > root.center.x
        assertTrue("Send should be on the trailing edge", sendAtTrailingEdge)
        rule.onNodeWithTag(ROOT_TAG).captureRoboImage("src/test/snapshots/agent_chrome_recipients_$suffix.png")
    }

    /** Shows the conversation chrome with [entries] on the Agent button, [popup] open and optional hint provider. */
    @Suppress("LongParameterList") // Test fixture helper mirroring conversation chrome inputs.
    private fun renderConversation(
        title: String,
        subtitle: String?,
        entries: List<AgentSelectorEntry>,
        popup: @Composable () -> Unit,
        dark: Boolean = false,
        fontScale: Float = 1f,
        placeholderProvider: (@Composable () -> String?)? = null,
        recipientNames: List<String> = emptyList(),
        recipientLayoutDirection: LayoutDirection? = null,
        captionedCollection: Boolean = false,
    ) {
        rule.setContent {
            val baseDensity = LocalDensity.current
            ShotsTheme(darkTheme = dark, amoled = dark) {
                val placeholder = placeholderProvider?.invoke()
                CompositionLocalProvider(
                    LocalDensity provides Density(baseDensity.density, fontScale),
                    LocalComposerPlaceholder provides placeholder,
                    LocalLayoutDirection provides (recipientLayoutDirection ?: LocalLayoutDirection.current),
                ) {
                    ConversationChromePreview(
                        title = title,
                        subtitle = subtitle,
                        entries = entries,
                        popup = popup,
                        recipientNames = recipientNames,
                        captionedCollection = captionedCollection,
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
        recipientNames: List<String>,
        captionedCollection: Boolean,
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
                    initialDraft =
                        TextFieldValue(if (recipientNames.isEmpty()) "" else "Please review the latest results"),
                    appState = appState,
                    onPickFromGallery = {},
                    agentSelector = slot,
                    agentRecipientPreview = { text ->
                        if (recipientNames.isEmpty()) {
                            null
                        } else {
                            ComposerAgentRecipientPreview(text, recipientNames, captionedCollection) { true }
                        }
                    },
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
        val VIEWER_HEX = "ee".repeat(32)

        fun mentionOnlySlot(entry: AgentSelectorEntry): AgentSelectorSlot {
            val answers = AgentSessionSetting("answers", "Answers", "mentions", listOf("default", "mentions"))
            val body = AgentItemBody.Session(settings = entry.settings.map { it.setting } + answers)
            val item =
                AgentItem(
                    rowId = "row-${entry.pubkeyHex}",
                    agentPubkeyHex = entry.pubkeyHex,
                    version = 1,
                    state = AgentItemState.Running,
                    title = "",
                    text = "",
                    itemId = "item-${entry.pubkeyHex}",
                    session = entry.session ?: "session-1",
                    turn = null,
                    body = body,
                )
            return AgentSelectorSlot(
                entry.pubkeyHex,
                AgentSelectorAgent(AgentOverview(item, body, entry.status ?: AgentStatus.Idle), 1u),
                loading = false,
            )
        }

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
