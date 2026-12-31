package dev.ipf.whitenoise.android.ui.settings

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MemberRefFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Contract of AI agents: the one setup prompt carries only the active public key, the harness list is
 * informational, and without that key every setup action is disabled and explained.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h1600dp-mdpi")
class AiAgentsScreenTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val copies = mutableListOf<Pair<String, String>>()
    private val shares = mutableListOf<String>()
    private var documentationOpens = true
    private var documentationHandOffs = 0
    private var backCount = 0
    private var copySucceeds = true

    /** A checked key must match the current input before it can open a profile. */
    @Test fun replacingCheckedAgentKeyRequiresCheckingTheNewInput() {
        val opened = mutableListOf<String>()
        composeRule.setUiOtherContent {
            AgentKeyReviewScreen(
                ownAccountId = "own",
                normalizeReference = { if (it == TEST_NPUB) MemberRefFfi("agent", "agent", TEST_NPUB) else null },
                onBack = {},
                onOpenProfile = { opened += it },
            )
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
    @Test fun checkAgentKeyRejectsOwnAndNonPublicReferences() {
        val hex = "1".repeat(64)
        val normalize: (String) -> MemberRefFfi? = { input ->
            when (input) {
                TEST_NPUB -> MemberRefFfi("OWN", "OWN", TEST_NPUB)
                "nprofile1agent", "marmot://profile/nprofile1agent" -> MemberRefFfi("agent", "agent", TEST_NPUB)
                "nsec1secret", hex, "marmot://profile/$hex" -> error("Unexpected private input to the decoder")
                else -> null
            }
        }
        val valid = AgentKeyCheck.Valid(TEST_NPUB, "agent")
        assertEquals(AgentKeyCheck.OwnKey, checkAgentKey(TEST_NPUB, "own", normalize))
        assertEquals(AgentKeyCheck.Invalid, checkAgentKey("nsec1secret", "own", normalize))
        assertEquals(AgentKeyCheck.Invalid, checkAgentKey(hex, "own", normalize))
        assertEquals(AgentKeyCheck.Invalid, checkAgentKey("marmot://profile/$hex", "own", normalize))
        assertEquals(valid, checkAgentKey(" NOSTR:nprofile1agent ", "own", normalize))
        assertEquals(valid, checkAgentKey("marmot://profile/nprofile1agent", "own", normalize))
    }

    /** The primary button copies the one setup prompt, carrying the complete active public key, and announces it. */
    @Test fun copySetupPromptWritesThePromptWithTheActiveKey() {
        render()
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").assertIsEnabled().performClick()
        val prompt = app.getString(R.string.ai_agents_setup_prompt, TEST_NPUB, WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW)
        assertTrue(prompt.contains(TEST_NPUB))
        composeRule.runOnIdle { assertEquals(listOf(app.getString(R.string.ai_agents) to prompt), copies) }
        composeRule.onNodeWithTag("ai_agents.feedback").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_prompt_copied)).assertExists()
    }

    /** Share hands out exactly the text Copy writes, from a labeled button beside it. */
    @Test fun shareOffersTheCopiedPrompt() {
        render()
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").performClick()
        composeRule
            .onNodeWithContentDescription(app.getString(R.string.ai_agents_share_setup_prompt))
            .assertIsEnabled()
            .performClick()
        composeRule.runOnIdle { assertEquals(copies.map { it.second }, shares) }
        val copy = composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").getUnclippedBoundsInRoot()
        val share = composeRule.onNodeWithTag("ai_agents.share_setup_prompt").getUnclippedBoundsInRoot()
        assertTrue("$copy beside $share", copy.right <= share.left)
        assertTrue("$copy level with $share", copy.top < share.bottom && share.top < copy.bottom)
    }

    /** The Android share sheet carries the active account's prompt as plain text. */
    @Test fun screenOpensTheShareSheetWithThePrompt() {
        addShareTarget()
        composeRule.setUiOtherContent {
            AiAgentsScreen(appState = appStateWithNpub(TEST_NPUB), onBack = {}, onReviewKey = {})
        }
        composeRule.onNodeWithTag("ai_agents.share_setup_prompt").performClick()
        composeRule.waitForIdle()
        assertEquals(setupPrompt(), sharedText())
    }

    /** The Copy tap that created the account ends in one copy; the next visit copies nothing. */
    @Test fun theCopyThatCreatedTheAccountFinishesOnce() {
        clearClipboard()
        val state = appStateWithNpub(TEST_NPUB)
        runBlocking { state.firstRunChats.recordCreated(ACCOUNT_REF, "Cedar Wren") }
        state.firstRunChats.queue(null, prompt = AgentPromptAction.Copy)
        composeRule.setUiOtherContent { AiAgentsScreen(appState = state, onBack = {}, onReviewKey = {}) }
        composeRule.waitForIdle()
        assertEquals(setupPrompt(), clipboardText())
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_prompt_copied)).assertExists()
        assertNull(state.firstRunChats.promptTap.action)
    }

    /** In a short window at 200% text the automatic copy scrolls to its confirmation, which starts below the list. */
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(sdk = [36], qualifiers = "en-w360dp-h500dp-mdpi")
    fun theAutomaticCopyShowsItsConfirmationInAShortWindow() {
        clearClipboard()
        val state = appStateWithNpub(TEST_NPUB)
        runBlocking { state.firstRunChats.recordCreated(ACCOUNT_REF, "Cedar Wren") }
        state.firstRunChats.queue(null, prompt = AgentPromptAction.Copy)
        composeRule.setUiOtherContent(fontScale = 2f) {
            AiAgentsScreen(appState = state, onBack = {}, onReviewKey = {})
        }
        composeRule.waitForIdle()
        assertEquals(setupPrompt(), clipboardText())
        composeRule.onNodeWithTag("ai_agents.feedback").assertIsDisplayed()
    }

    /** The Share tap that created the account opens the share sheet. */
    @Test fun theShareThatCreatedTheAccountFinishes() {
        addShareTarget()
        visitWithShareTapFor(ACCOUNT_REF)
        assertEquals(setupPrompt(), sharedText())
    }

    /** An account that setup did not create never opens the share sheet for the waiting tap. */
    @Test fun aWaitingShareNeverRunsForAnotherAccount() {
        addShareTarget()
        visitWithShareTapFor("created-account")
        assertNull(shadowOf(app as Application).nextStartedActivity)
    }

    /** Opens the page of [ACCOUNT_REF] with a Share tap waiting for the account setup [created]. */
    private fun visitWithShareTapFor(created: String) {
        val state = appStateWithNpub(TEST_NPUB)
        runBlocking { state.firstRunChats.recordCreated(created, "Cedar Wren") }
        state.firstRunChats.queue(null, prompt = AgentPromptAction.Share)
        composeRule.setUiOtherContent { AiAgentsScreen(appState = state, onBack = {}, onReviewKey = {}) }
        composeRule.waitForIdle()
    }

    /** A refused retry clears the earlier Copied label while still attempting the copy. */
    @Test fun failedPromptCopyAfterSuccessClearsTheCopiedLabel() {
        render()
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").performClick()
        composeRule.onNodeWithTag("ai_agents.feedback").assertExists()
        copySucceeds = false
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").performClick()
        composeRule.onNodeWithTag("ai_agents.feedback").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(2, copies.size) }
    }

    @Test fun failedPublicKeyCopyAfterSuccessClearsTheCopiedConfirmation() {
        render()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_public_key"))
        composeRule.onNodeWithTag("ai_agents.copy_public_key").performClick()
        composeRule.onNodeWithText(app.getString(R.string.public_key_copied)).assertExists()
        copySucceeds = false
        composeRule.onNodeWithTag("ai_agents.copy_public_key").performClick()
        composeRule.onNodeWithText(app.getString(R.string.public_key_copied)).assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(2, copies.size) }
    }

    /** Copy public key writes the complete key while the row shows it once, abbreviated. */
    @Test fun copyPublicKeyWritesTheCompleteKeyWhileTheRowStaysShort() {
        render()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_public_key"))
        composeRule.onNodeWithText(ABBREVIATED_NPUB).assertExists()
        composeRule.onNodeWithText(TEST_NPUB, substring = true).assertDoesNotExist()
        composeRule.onNodeWithTag("ai_agents.copy_public_key").performClick()
        composeRule.runOnIdle { assertEquals(listOf(app.getString(R.string.public_key) to TEST_NPUB), copies) }
        composeRule.onNodeWithText(app.getString(R.string.public_key_copied)).assertExists()
    }

    /**
     * On a narrow screen at font scale 2.0 the setup prompt, its disclosure, then Review agent key come before
     * the separate copy-my-key row and the provider grid, and the two copy actions keep distinct labels.
     */
    @Test
    @Config(qualifiers = "en-w360dp-h2400dp-mdpi")
    fun reviewAgentKeyFollowsTheDisclosureBeforeCopyKeyAndGridAtLargeText() {
        render(fontScale = 2f)
        val prompt = composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").getUnclippedBoundsInRoot()
        val disclosure =
            composeRule
                .onNodeWithText(app.getString(R.string.ai_agents_setup_prompt_disclosure))
                .getUnclippedBoundsInRoot()
        val review = composeRule.onNodeWithTag("ai_agents.review_key").getUnclippedBoundsInRoot()
        val copyKey = composeRule.onNodeWithTag("ai_agents.copy_public_key").getUnclippedBoundsInRoot()
        val grid = composeRule.onNodeWithTag("ai_agents.works_with").getUnclippedBoundsInRoot()
        assertTrue("prompt above disclosure", prompt.top < disclosure.top)
        assertTrue("disclosure above review", disclosure.bottom <= review.top)
        assertTrue("review above copy-my-key", review.top < copyKey.top)
        assertTrue("copy-my-key above provider grid", copyKey.top < grid.top)
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_copy_setup_prompt)).assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_copy_my_public_key)).assertExists()
        // The generic label belongs to other screens; this screen names its own-key copy distinctly.
        composeRule.onNodeWithText(app.getString(R.string.copy_public_key)).assertDoesNotExist()
    }

    /** Works with names all nine harnesses on a quiet surface that offers no action. */
    @Test fun worksWithListsEveryHarnessWithoutActions() {
        render()
        assertEquals(
            listOf("Claude Code", "Codex", "Cursor", "OpenCode", "Hermes", "OpenClaw", "Goose", "Pi", "Antigravity"),
            agentHarnesses.map { it.name },
        )
        assertEquals(R.drawable.ic_agent_lab_gemini, agentHarnesses.single { it.id == "antigravity" }.iconRes)
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.works_with"))
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_works_with)).assertExists()
        agentHarnesses.forEach { harness ->
            composeRule
                .onNodeWithTag("settings.list")
                .performScrollToNode(hasTestTag("ai_agents.works_with.${harness.id}"))
            composeRule.onNodeWithText(harness.name).assertExists()
        }
        composeRule
            .onAllNodes(hasAnyAncestor(hasTestTag("ai_agents.works_with")).and(hasClickAction()))
            .assertCountEquals(0)
        composeRule.onNodeWithTag("ai_agents.works_with").assertHasNoClickAction()
    }

    /** The guide row is a button that states whether the hand-off started or failed. */
    @Test fun documentationHandOffStatesBothOutcomes() {
        render()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.docs"))
        val docs = composeRule.onNodeWithTag("ai_agents.docs").fetchSemanticsNode()
        assertEquals(Role.Button, docs.config[SemanticsProperties.Role])
        assertEquals(
            listOf(app.getString(R.string.ai_agents_setup_guide)),
            docs.config[SemanticsProperties.Text].map { it.text },
        )
        composeRule.onNodeWithTag("ai_agents.docs").performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_setup_guide_opened)).assertExists()
        documentationOpens = false
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.docs"))
        composeRule.onNodeWithTag("ai_agents.docs").performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_setup_guide_failed)).assertExists()
        composeRule.runOnIdle { assertEquals(2, documentationHandOffs) }
    }

    /**
     * On a phone-height screen at font scale 2.0, each outcome appears on screen under the control that caused it,
     * including a guide failure under the last row.
     */
    @Test
    @Config(qualifiers = "en-w360dp-h780dp-mdpi")
    fun outcomesStayOnScreenAtLargeFontOnAPhoneHeightScreen() {
        render(fontScale = 2f)
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").performClick()
        assertWhollyInList(composeRule.onNodeWithText(app.getString(R.string.ai_agents_prompt_copied)))
        documentationOpens = false
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.docs"))
        composeRule.onNodeWithTag("ai_agents.docs").performClick()
        assertWhollyInList(composeRule.onNodeWithText(app.getString(R.string.ai_agents_setup_guide_failed)))
        // The guide's outcome replaced the prompt's: back at the prompt button, no confirmation remains.
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_setup_prompt"))
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_prompt_copied)).assertDoesNotExist()
    }

    /** The whole node, not only its top, lies inside the list's viewport. */
    private fun assertWhollyInList(node: SemanticsNodeInteraction) {
        node.assertIsDisplayed()
        val bounds = node.getUnclippedBoundsInRoot()
        val list = composeRule.onNodeWithTag("settings.list").getUnclippedBoundsInRoot()
        assertTrue("$bounds inside $list", bounds.top >= list.top && bounds.bottom <= list.bottom)
    }

    /** A repeated tap re-creates the polite live region, so TalkBack announces the same outcome again. */
    @Test fun repeatedCopyReplacesTheAnnouncedOutcome() {
        render()
        val button = composeRule.onNodeWithTag("ai_agents.copy_setup_prompt")
        button.performClick()
        val first = composeRule.onNodeWithTag("ai_agents.feedback").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, first.config[SemanticsProperties.LiveRegion])
        button.performClick()
        val second = composeRule.onNodeWithTag("ai_agents.feedback").fetchSemanticsNode()
        assertNotEquals(first.id, second.id)
        assertEquals(LiveRegionMode.Polite, second.config[SemanticsProperties.LiveRegion])
    }

    /** Columns are counted in whole pixels, so each cell fits the widest name word on any density. */
    @Test fun harnessColumnsKeepEveryCellWideEnough() {
        assertEquals(3, harnessColumns(availablePx = 300, cellPx = 96, spacingPx = 6))
        assertEquals(2, harnessColumns(availablePx = 300, cellPx = 97, spacingPx = 6))
        assertEquals(1, harnessColumns(availablePx = 100, cellPx = 97, spacingPx = 6))
        assertEquals(1, harnessColumns(availablePx = 50, cellPx = 97, spacingPx = 6))
    }

    /** Without a usable public key the screen explains recovery and no setup action can run. */
    @Test fun withoutAPublicKeySetupIsExplainedAndDisabled() {
        render(npub = null)
        composeRule.onNodeWithTag("ai_agents.public_key_unavailable").assertExists()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_public_key_unavailable)).assertExists()
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").assertIsNotEnabled().performClick()
        composeRule.onNodeWithTag("ai_agents.share_setup_prompt").assertIsNotEnabled().performClick()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.copy_public_key"))
        composeRule.onNodeWithTag("ai_agents.copy_public_key").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText(app.getString(R.string.ai_agents_copy_my_public_key)).assertExists()
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.review_key"))
        composeRule.onNodeWithTag("ai_agents.review_key").assertIsNotEnabled()
        // SET-017: the guide needs no identity, so it stays available.
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.docs"))
        composeRule.onNodeWithTag("ai_agents.docs").assertIsEnabled()
        composeRule.runOnIdle {
            assertTrue(copies.isEmpty())
            assertTrue(shares.isEmpty())
        }
        composeRule.onNodeWithTag("ai_agents.feedback").assertDoesNotExist()
    }

    /** Back returns to Settings through the caller, once per tap. */
    @Test fun backInvokesTheCallerOncePerTap() {
        render()
        composeRule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        composeRule.runOnIdle { assertEquals(1, backCount) }
    }

    /** The screen copies the active account's prompt to the system clipboard and opens the key review page. */
    @Test fun screenCopiesTheReviewedPromptToTheSystemClipboard() {
        clearClipboard()
        var reviewRequests = 0
        composeRule.setUiOtherContent {
            AiAgentsScreen(appState = appStateWithNpub(TEST_NPUB), onBack = {}, onReviewKey = { reviewRequests++ })
        }
        composeRule.onNodeWithTag("ai_agents.copy_setup_prompt").performClick()
        composeRule.waitForIdle()
        assertEquals(
            app.getString(R.string.ai_agents_setup_prompt, TEST_NPUB, WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW),
            clipboardText(),
        )
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("ai_agents.review_key"))
        composeRule.onNodeWithTag("ai_agents.review_key").performClick()
        composeRule.runOnIdle { assertEquals(1, reviewRequests) }
    }

    /** The exact text that both Copy and Share must hand over. */
    private fun setupPrompt(): String {
        val guide = WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW
        return app.getString(R.string.ai_agents_setup_prompt, TEST_NPUB, guide)
    }

    /** Installs one other app that accepts plain text, so the chooser has a target. */
    private fun addShareTarget() {
        val target =
            ActivityInfo().apply {
                applicationInfo = ApplicationInfo().apply { packageName = "test.share.target" }
                packageName = "test.share.target"
                name = "test.share.target.ShareActivity"
                exported = true
            }
        shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_SEND).setType("text/plain"),
            ResolveInfo().apply { activityInfo = target },
        )
    }

    /** Reads the text inside the share sheet the screen opened. */
    private fun sharedText(): String? {
        val chooser = shadowOf(app as Application).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        return chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)?.getStringExtra(Intent.EXTRA_TEXT)
    }

    /** Composes the surface under test with the given fixture. */
    private fun render(
        npub: String? = TEST_NPUB,
        fontScale: Float = 1f,
    ) {
        composeRule.setUiOtherContent(fontScale = fontScale) {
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
                onShare = { shares += it },
            )
        }
    }

    private fun appStateWithNpub(npub: String): WhiteNoiseAppState {
        val appState =
            UiOtherFixtures.appState(
                app,
                ACCOUNT_REF,
                accounts = listOf(activeAccount()),
                draftStore = DraftStore.forContext(app),
            )
        seedNpub(appState, ACCOUNT_HEX, npub)
        return appState
    }

    /** Builds the running, locally signing test account summary. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, ACCOUNT_HEX)

    /** Puts [npub] in the app state's private npub cache for [accountIdHex], bypassing native encoding. */
    private fun seedNpub(
        appState: WhiteNoiseAppState,
        accountIdHex: String,
        npub: String,
    ) {
        val cache = appState.profiles.npubs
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
