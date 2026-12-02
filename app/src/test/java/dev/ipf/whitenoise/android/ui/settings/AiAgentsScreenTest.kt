package dev.ipf.whitenoise.android.ui.settings

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MemberRefFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.BoundedNpubCache
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Contract of AI agents: the prompt is reviewable before it is copied, it carries only the active public key,
 * and without that key every setup action is disabled and explained.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class AiAgentsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val copies = mutableListOf<Pair<String, String>>()
    private var documentationOpens = true
    private var documentationHandOffs = 0
    private var backCount = 0
    private var copySucceeds = true

    /** A checked key must match the current input before it can open a profile. */
    @Test
    fun replacingCheckedAgentKeyRequiresCheckingTheNewInput() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            WhiteNoiseTheme {
                AgentKeyReviewScreen(
                    ownAccountId = "own",
                    normalizeReference = { if (it == TEST_NPUB) MemberRefFfi("agent", "agent", TEST_NPUB) else null },
                    onBack = {},
                    onOpenProfile = { opened += it },
                )
            }
        }
        val input = composeRule.onNodeWithTag("ai_agents.key_input")
        val action = composeRule.onNodeWithTag("ai_agents.key_action")
        action.assertIsNotEnabled()
        input.performTextReplacement(TEST_NPUB)
        action.performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agent_open_profile)).assertExists()

        input.performTextReplacement("npub1invalid")
        action.performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agent_key_invalid)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agent_open_profile)).assertDoesNotExist()
        composeRule.runOnIdle { assertTrue(opened.isEmpty()) }

        input.performTextReplacement(TEST_NPUB)
        action.performClick()
        action.performClick()
        composeRule.runOnIdle { assertEquals(listOf(TEST_NPUB), opened) }
    }

    /** Only a valid public reference for another account can continue to the profile. */
    @Test
    fun checkAgentKeyRejectsOwnAndNonPublicReferences() {
        val hex = "1".repeat(64)
        val normalize: (String) -> MemberRefFfi? = { input ->
            when (input) {
                TEST_NPUB -> MemberRefFfi("OWN", "OWN", TEST_NPUB)
                "nprofile1agent", "marmot://profile/nprofile1agent" -> MemberRefFfi("agent", "agent", TEST_NPUB)
                "nsec1secret", hex, "marmot://profile/$hex" -> error("Unexpected private input to the decoder")
                else -> null
            }
        }
        assertEquals(AgentKeyCheck.OwnKey, checkAgentKey(TEST_NPUB, "own", normalize))
        assertEquals(AgentKeyCheck.Invalid, checkAgentKey("nsec1secret", "own", normalize))
        assertEquals(AgentKeyCheck.Invalid, checkAgentKey(hex, "own", normalize))
        assertEquals(AgentKeyCheck.Invalid, checkAgentKey("marmot://profile/$hex", "own", normalize))
        assertEquals(AgentKeyCheck.Valid(TEST_NPUB), checkAgentKey(" NOSTR:nprofile1agent ", "own", normalize))
        assertEquals(AgentKeyCheck.Valid(TEST_NPUB), checkAgentKey("marmot://profile/nprofile1agent", "own", normalize))
    }

    /** Claude Code joins the existing connectors without changing the Codex row's position. */
    @Test
    fun agentConnectorsAppendClaudeAfterCodex() {
        assertEquals(7, agentConnectors.size)
        assertEquals("codex", agentConnectors[3].id)
        assertEquals("claude", agentConnectors[4].id)
        assertEquals("pi", agentConnectors[5].id)
        assertEquals("goose", agentConnectors[6].id)
    }

    /** Every connector prompt carries the account's npub and links to the current documentation. */
    @Test
    fun everyConnectorPromptIncludesPublicKeyAndMarmotAgentsGuide() {
        agentConnectors.forEach { connector ->
            val prompt = app.getString(connector.promptRes, TEST_NPUB)
            assertEquals(1, prompt.windowed(TEST_NPUB.length).count { it == TEST_NPUB })
            assertFalse(prompt.contains("<USER_NPUB>"))
            assertTrue(prompt.contains(WhiteNoiseUrls.AGENT_CONNECTOR_DOCS))
            assertTrue(prompt.contains("Choose an unused --name."))
        }
    }

    /** The Codex prompt interpolates the key once and still points at the harness guide and its checks. */
    @Test
    fun codexPromptInterpolatesNpubOnceAndReferencesHarnessGuide() {
        val prompt = app.getString(R.string.agent_connector_codex_prompt, TEST_NPUB)

        assertEquals(1, prompt.windowed(TEST_NPUB.length).count { it == TEST_NPUB })
        assertFalse(prompt.contains("<USER_NPUB>"))
        assertTrue(prompt.contains("install/codex.sh --from-source --owner"))
        assertTrue(prompt.contains("git rev-parse HEAD"))
        assertTrue(prompt.contains("--cwd"))
        assertTrue(prompt.contains("--name"))
        assertFalse(prompt.contains("install-codex-marmot.sh"))
        assertTrue(prompt.contains("send a test message"))
        assertTrue(prompt.contains("Do not report setup complete until the agent replies through White Noise"))
        assertTrue(prompt.contains("device verification required"))
    }

    /** Profile binding and a phone round trip must be explicit before Hermes pairing is complete. */
    @Test
    fun hermesPromptRequiresProfileConfirmationAndPhoneVerification() {
        val prompt = app.getString(R.string.agent_connector_hermes_prompt, TEST_NPUB)

        assertTrue(prompt.contains("confirm the intended Hermes profile"))
        assertTrue(prompt.contains("do not assume the default profile or overwrite another installation"))
        assertTrue(prompt.contains("Distinguish invite authorization from message-sender authorization"))
        assertTrue(
            prompt.contains("verify that the selected profile replies in White Noise before calling pairing complete"),
        )
    }

    /** Claude setup is available in-app and copying carries the active public key and harness guide. */
    @Test
    fun claudeSetupCopiesTheExactActiveAccountPrompt() {
        render()
        openSetupSheet("claude")

        val name = app.getString(R.string.agent_connector_claude_name)
        val prompt = app.getString(R.string.agent_connector_claude_prompt, TEST_NPUB)
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_setup_title, name)).assertExists()
        composeRule.onNodeWithTag("ai_agents.copy.claude").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(app.getString(R.string.ai_agents_setup_title, name) to prompt), copies)
        }
        assertEquals(1, prompt.windowed(TEST_NPUB.length).count { it == TEST_NPUB })
        composeRule.onNodeWithTag("ai_agents.copy_feedback").assertExists()
    }

    /** First-time setup identifies the real host and preserves approval and pairing boundaries. */
    @Test
    fun claudePromptExplainsHostPrerequisitesAndSourceSetup() {
        val prompt = app.getString(R.string.agent_connector_claude_prompt, TEST_NPUB)

        assertTrue(prompt.contains("Claude Code in a terminal on the computer where the agent will run"))
        assertTrue(prompt.contains("cloud sessions cannot install the connector on that computer"))
        assertTrue(prompt.contains("https://code.claude.com/docs/en/setup"))
        val prerequisiteApproval = prompt.indexOf("ask for my approval before any host changes")
        assertTrue(prerequisiteApproval > prompt.indexOf("https://code.claude.com/docs/en/setup"))
        assertTrue(prerequisiteApproval < prompt.indexOf("including installing Claude Code"))
        assertTrue(prompt.contains("changing PATH or sign-in setup"))
        assertTrue(prompt.contains("check on my phone"))
        assertFalse(prompt.contains("this machine uses the same public relay set as my phone"))
        val approval = prompt.indexOf("ask for my approval before making any changes")
        val install = prompt.indexOf("install/claude-code.sh --from-source --owner")
        val invite = prompt.indexOf("invite it and send a test message from White Noise")
        assertTrue(approval > prerequisiteApproval)
        assertTrue(install > approval)
        assertTrue(invite > install)
        assertTrue(prompt.contains("--cwd to the project folder we chose"))
        assertTrue(prompt.contains("Do not report setup complete until the agent replies through White Noise"))
    }

    /** Pi copies the exact active-account prompt and names its installer and the no-confirmation limit. */
    @Test
    fun piSetupCopiesTheExactActiveAccountPrompt() {
        render()
        openSetupSheet("pi")
        val name = app.getString(R.string.agent_connector_pi_name)
        val prompt = app.getString(R.string.agent_connector_pi_prompt, TEST_NPUB)
        composeRule.onNodeWithTag("ai_agents.copy.pi").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf(app.getString(R.string.ai_agents_setup_title, name) to prompt), copies)
        }
        assertEquals(1, prompt.windowed(TEST_NPUB.length).count { it == TEST_NPUB })
        assertTrue(prompt.contains("install/pi.sh --from-source --owner"))
        assertTrue(prompt.contains("--cwd"))
        assertTrue(prompt.contains("asks nobody before it runs a tool"))
        assertTrue(prompt.contains("anything I can do on this machine, not only in the project folder"))
        assertTrue(prompt.contains("--container"))
        assertFalse(prompt.contains("acts with my rights in the project folder"))
        assertFalse(prompt.contains("install-pi-marmot.sh"))
        assertTrue(prompt.contains("Do not report setup complete until the agent replies through White Noise"))
    }

    /** Goose copies only the active public key and explains the harness's execution limitations. */
    @Test
    fun gooseSetupCopiesTheExactActiveAccountPrompt() {
        render()
        openSetupSheet("goose")
        composeRule.onNodeWithTag("ai_agents.copy.goose").performClick()
        val prompt = app.getString(R.string.agent_connector_goose_prompt, TEST_NPUB)
        composeRule.runOnIdle { assertEquals(prompt, copies.single().second) }
        assertEquals(1, prompt.windowed(TEST_NPUB.length).count { it == TEST_NPUB })
        assertTrue(prompt.contains("Check the current installation guide for prerequisites"))
        assertFalse(Regex("""\b\d+\.\d+(?:\.\d+)?\b""").containsMatchIn(prompt))
        val approval = prompt.indexOf("ask for approval before changing anything")
        val install = prompt.indexOf("install/goose.sh --from-source --owner")
        assertTrue(approval >= 0)
        assertTrue(install > approval)
        assertTrue(prompt.contains("--goose-mode approve"))
        assertTrue(prompt.contains("Do not report setup complete until the agent replies through White Noise"))
    }

    /** An account change closes the old setup sheet before its public-key prompt can be copied. */
    @Test
    fun accountChangeClosesClaudeSetupBeforeCopy() {
        val npub = mutableStateOf(TEST_NPUB)
        composeRule.setContent {
            WhiteNoiseTheme {
                AiAgentsContent(
                    npub = npub.value,
                    onBack = {},
                    onCopy = { label, value ->
                        copies += label to value
                        copySucceeds
                    },
                    onOpenDocs = { true },
                )
            }
        }
        openSetupSheet("claude")
        val replacement = "npub1" + "b".repeat(58)
        composeRule.runOnIdle { npub.value = replacement }
        composeRule.onNodeWithTag("ai_agents.setup_content").assertDoesNotExist()
        openSetupSheet("claude")
        composeRule.onNodeWithTag("ai_agents.copy.claude").performClick()
        composeRule.runOnIdle {
            assertEquals(app.getString(R.string.agent_connector_claude_prompt, replacement), copies.single().second)
        }
    }

    /** A connector row opens its setup sheet, which names the agent and shows the formatted prompt. */
    @Test
    fun connectorRowOpensASetupSheetWithTheFormattedPrompt() {
        render()

        openSetupSheet("codex")

        composeRule.onNodeWithText(app.getString(R.string.ai_agents_setup_title, "Codex")).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_setup_instruction, "Codex")).assertExists()
        composeRule.onNodeWithTag("ai_agents.prompt.codex").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.agent_connector_codex_prompt, TEST_NPUB)).assertExists()
        composeRule.onNodeWithTag("ai_agents.copy_feedback").assertDoesNotExist()
    }

    /** Copy hands the exact prompt to the caller under the sheet's own title and announces the result. */
    @Test
    fun copyPromptWritesTheExactPromptAndAnnouncesIt() {
        render()

        openSetupSheet("hermes")
        composeRule.onNodeWithTag("ai_agents.copy.hermes").performClick()

        val prompt = app.getString(R.string.agent_connector_hermes_prompt, TEST_NPUB)
        composeRule.runOnIdle {
            assertEquals(listOf(app.getString(R.string.ai_agents_setup_title, "Hermes") to prompt), copies)
        }
        composeRule.onNodeWithTag("ai_agents.copy_feedback").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_prompt_copied)).assertExists()
    }

    /** A refused retry clears the earlier Copied label while still attempting the copy. */
    @Test
    fun failedPromptCopyAfterSuccessClearsTheCopiedLabel() {
        render()

        openSetupSheet("codex")
        composeRule.onNodeWithTag("ai_agents.copy.codex").performClick()
        composeRule.onNodeWithTag("ai_agents.copy_feedback").assertExists()

        copySucceeds = false
        composeRule.onNodeWithTag("ai_agents.copy.codex").performClick()

        composeRule.onNodeWithTag("ai_agents.copy_feedback").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(2, copies.size) }
    }

    /** A refused public key copy clears the earlier Public key copied confirmation. */
    @Test
    fun failedPublicKeyCopyAfterSuccessClearsTheCopiedConfirmation() {
        render()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_public_key"))
        composeRule.onNodeWithTag("ai_agents.copy_public_key").performClick()
        composeRule.onNodeWithText(app.getString(R.string.public_key_copied)).assertExists()

        copySucceeds = false
        composeRule.onNodeWithTag("ai_agents.copy_public_key").performClick()

        composeRule.onNodeWithText(app.getString(R.string.public_key_copied)).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(2, copies.size) }
    }

    /** The prompt card is itself a copy button: one tap hands over the exact prompt and shows the same feedback. */
    @Test
    fun tappingThePromptCopiesItWithTheSameFeedbackAsTheButton() {
        render()

        openSetupSheet("codex")
        val card = composeRule.onNodeWithTag("ai_agents.prompt.codex")
        assertEquals(Role.Button, card.fetchSemanticsNode().config[SemanticsProperties.Role])
        card.performClick()

        val prompt = app.getString(R.string.agent_connector_codex_prompt, TEST_NPUB)
        composeRule.runOnIdle {
            assertEquals(listOf(app.getString(R.string.ai_agents_setup_title, "Codex") to prompt), copies)
        }
        composeRule.onNodeWithTag("ai_agents.copy_feedback").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_prompt_copied)).assertExists()
    }

    /** Manual setup copies the complete key while the row itself only shows its abbreviation. */
    @Test
    fun copyPublicKeyWritesTheCompleteKeyWhileTheRowStaysShort() {
        render()

        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_public_key"))
        composeRule.onNodeWithText(ABBREVIATED_NPUB).assertExists()
        composeRule.onNodeWithTag("ai_agents.copy_public_key").performClick()

        composeRule.runOnIdle {
            assertEquals(listOf(app.getString(R.string.public_key) to TEST_NPUB), copies)
        }
        composeRule.onNodeWithText(app.getString(R.string.public_key_copied)).assertExists()
    }

    /** The documentation row is a button that states whether the hand-off started or failed. */
    @Test
    fun documentationHandOffStatesBothOutcomes() {
        render()

        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.docs"))
        val docs = composeRule.onNodeWithTag("ai_agents.docs").fetchSemanticsNode()
        assertEquals(Role.Button, docs.config[SemanticsProperties.Role])
        assertEquals(
            listOf(
                app.getString(R.string.ai_agents_connector_docs_title),
                app.getString(R.string.ai_agents_connector_docs_subtitle),
            ),
            docs.config[SemanticsProperties.Text].map { it.text },
        )

        composeRule.onNodeWithTag("ai_agents.docs").performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_docs_opened)).assertExists()

        documentationOpens = false
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.docs"))
        composeRule.onNodeWithTag("ai_agents.docs").performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_docs_failed)).assertExists()
        composeRule.runOnIdle { assertEquals(2, documentationHandOffs) }
    }

    /** Without a usable public key the screen explains recovery and no setup action can run. */
    @Test
    fun withoutAPublicKeySetupIsExplainedAndDisabled() {
        render(npub = null)

        composeRule.onNodeWithTag("ai_agents.public_key_unavailable").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_public_key_unavailable)).assertExists()
        composeRule.onNodeWithTag("ai_agents.connector.hermes").assertIsNotEnabled().performClick()
        composeRule.onNodeWithTag("ai_agents.setup_content").assertDoesNotExist()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.connector.claude"))
        composeRule.onNodeWithTag("ai_agents.connector.claude").assertIsNotEnabled().performClick()
        composeRule.onNodeWithTag("ai_agents.setup_content").assertDoesNotExist()

        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_public_key"))
        composeRule.onNodeWithTag("ai_agents.copy_public_key").assertIsNotEnabled().performClick()
        composeRule.runOnIdle { assertTrue(copies.isEmpty()) }
        composeRule.onNodeWithTag("ai_agents.feedback").assertDoesNotExist()
    }

    /** Back returns to Settings through the caller, once per tap. */
    @Test
    fun backInvokesTheCallerOncePerTap() {
        render()

        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()

        composeRule.runOnIdle { assertEquals(1, backCount) }
    }

    /** Connector subtitles stay fully readable at the narrowest supported width. */
    @Test
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun connectorSubtitlesAreFullyVisibleAtCompactWidth() {
        render()

        agentConnectors.forEach { connector ->
            val subtitle = app.getString(connector.subtitleRes)
            composeRule
                .onNodeWithTag("settings.list")
                .performScrollToNode(hasTestTag("ai_agents.connector.${connector.id}"))
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule
                .onNodeWithText(subtitle, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }

            val layout = layouts.single()
            assertFalse(
                "Connector subtitle is ellipsized: $subtitle",
                (0 until layout.lineCount).any(layout::isLineEllipsized),
            )
        }
    }

    /** The setup sheet copies the active account prompt, then asks Settings to open the key review page. */
    @Test
    fun screenCopiesTheReviewedPromptToTheSystemClipboard() {
        clearClipboard()
        var reviewRequests = 0
        composeRule.setContent {
            WhiteNoiseTheme {
                AiAgentsScreen(appState = appStateWithNpub(TEST_NPUB), onBack = {}, onReviewKey = { reviewRequests++ })
            }
        }

        openSetupSheet("codex")
        composeRule.onNodeWithTag("ai_agents.copy.codex").performClick()
        composeRule.waitForIdle()

        assertEquals(app.getString(R.string.agent_connector_codex_prompt, TEST_NPUB), clipboardText())
        composeRule.onNodeWithTag("ai_agents.continue_setup").performClick()
        composeRule.runOnIdle { assertEquals(1, reviewRequests) }
    }

    /** Composes the surface under test with the given fixture. */
    private fun render(npub: String? = TEST_NPUB) {
        composeRule.setContent {
            WhiteNoiseTheme {
                AiAgentsContent(
                    npub = npub,
                    onBack = { backCount++ },
                    onCopy = { label, value ->
                        copies += label to value
                        copySucceeds
                    },
                    onOpenDocs = {
                        documentationHandOffs++
                        documentationOpens
                    },
                )
            }
        }
    }

    /** Opens setup sheet. */
    private fun openSetupSheet(connectorId: String) {
        composeRule
            .onNodeWithTag("settings.list")
            .performScrollToNode(hasTestTag("ai_agents.connector.$connectorId"))
        composeRule.onNodeWithTag("ai_agents.connector.$connectorId").performClick()
        composeRule.waitForIdle()
    }

    private fun appStateWithNpub(npub: String): WhiteNoiseAppState {
        val appState =
            WhiteNoiseAppState(
                context = app,
                draftStore = DraftStore.forContext(app),
                accountIdHexResolver = { null },
                accounts = listOf(activeAccount()),
                activeAccountRef = ACCOUNT_REF,
            )
        seedNpub(appState, ACCOUNT_HEX, npub)
        return appState
    }

    /** Builds the running, locally signing test account summary. */
    private fun activeAccount() =
        AccountSummaryFfi(
            label = ACCOUNT_REF,
            accountIdHex = ACCOUNT_HEX,
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    /** Puts [npub] in the app state's private npub cache for [accountIdHex], bypassing native encoding. */
    private fun seedNpub(
        appState: WhiteNoiseAppState,
        accountIdHex: String,
        npub: String,
    ) {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("npubs")
        field.isAccessible = true
        val cache = field.get(appState) as BoundedNpubCache
        cache.put(accountIdHex, npub)
    }

    /** Reads the clipboard's first item as text, or null when it is empty. */
    private fun clipboardText(): String? =
        (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(app)
            ?.toString()

    /** Clears the clipboard so a later copy assertion starts empty. */
    private fun clearClipboard() {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.clearPrimaryClip()
    }

    companion object {
        private const val ACCOUNT_REF = "test-account"
        private val ACCOUNT_HEX = "ab".repeat(32)
        private val TEST_NPUB = "npub1" + "a".repeat(58)
        private val ABBREVIATED_NPUB = TEST_NPUB.take(12) + "…" + TEST_NPUB.takeLast(5)
    }
}
