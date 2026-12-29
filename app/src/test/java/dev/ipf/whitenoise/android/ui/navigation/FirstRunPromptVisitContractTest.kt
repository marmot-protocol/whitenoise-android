package dev.ipf.whitenoise.android.ui.navigation

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.publishNpubPresentation
import dev.ipf.whitenoise.android.state.replaceActiveAccountForTest
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.common.WHITE_NOISE_TOP_BAR_BACK_TAG
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A Copy or Share tap that created the account belongs to the one AI agents visit first start opens for it. Each
 * test leaves that visit before the key is known, lets the key arrive, opens the page again and expects silence.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class FirstRunPromptVisitContractTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()
    private val app = MountedContractApp(composeRule)
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /** Starts every test with nothing copied and one other app that accepts text, so a share sheet could open. */
    @Before fun prepareOutlets() {
        clipboard.clearPrimaryClip()
        val target =
            ActivityInfo().apply {
                applicationInfo = ApplicationInfo().apply { packageName = "test.share.target" }
                packageName = "test.share.target"
                name = "test.share.target.ShareActivity"
                exported = true
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_SEND).setType("text/plain"),
            ResolveInfo().apply { activityInfo = target },
        )
    }

    /** The toolbar arrow returns to Chats, as from the other first-start rows, and ends the visit. */
    @Test fun theToolbarArrowReturnsToChatsAndForgetsTheCopy() =
        leavingForgets(AgentPromptAction.Copy) { _, holder ->
            composeRule.onNodeWithTag(WHITE_NOISE_TOP_BAR_BACK_TAG).performClick()
            app.settle()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
        }

    /** System Back returns to Chats too, and ends the visit. */
    @Test fun systemBackReturnsToChatsAndForgetsTheShare() =
        leavingForgets(AgentPromptAction.Share) { _, holder ->
            app.systemBack()
            assertEquals(MainSection.Chats.name, holder.sectionState.sectionName)
        }

    /** A route the app opens by itself, as a notification does, ends the visit like Back. */
    @Test fun anotherRouteForgetsTheCopy() =
        leavingForgets(AgentPromptAction.Copy) { _, holder ->
            composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.Relays) }
            app.settle()
        }

    /** Locking the app ends the visit, although unlocking shows the page again. */
    @Test fun theLockForgetsTheShare() =
        leavingForgets(AgentPromptAction.Share) { state, _ ->
            app.lock(state)
            app.unlock(state)
        }

    /** Starting to sign out ends the visit, even when signing out does not finish. */
    @Test fun signingOutForgetsTheCopy() =
        leavingForgets(AgentPromptAction.Copy) { state, _ ->
            composeRule.runOnIdle { state.signOutInProgress = true }
            app.settle()
            composeRule.runOnIdle { state.signOutInProgress = false }
            app.settle()
        }

    /** Another account ends the visit, and coming back to the created account does not revive it. */
    @Test fun anAccountSwitchForgetsTheShare() =
        leavingForgets(AgentPromptAction.Share) { state, _ ->
            composeRule.runOnIdle { state.replaceActiveAccountForTest("another-account") }
            app.settle()
            composeRule.runOnIdle { state.replaceActiveAccountForTest(ConversationTimelineTestIds.ACCOUNT_REF) }
            app.settle()
        }

    /** A notification that replaces AI agents before the page is first drawn ends the visit too. */
    @Test fun aRouteReplacedBeforeThePageIsDrawnForgetsTheCopy() {
        val fixture = ReturnFixture()
        val state = fixture.appState
        val setup = state.firstRunChats
        runBlocking { setup.recordCreated(ConversationTimelineTestIds.ACCOUNT_REF, "Cedar Wren") }
        app.withMountedApp(fixture) { _, holder ->
            val clock = composeRule.mainClock
            clock.autoAdvance = false
            composeRule.runOnUiThread { setup.queue(WelcomeAction.ConnectAgent.name, prompt = AgentPromptAction.Copy) }
            var frames = 0
            while (setup.pendingAction != null && frames++ < MAX_FRAMES) clock.advanceTimeByFrame()
            val navigator = holder.sectionState.navigator
            assertEquals(ShellRoute.Settings(SettingsDetail.AiAgents), navigator.stack.last())
            assertFalse("AI agents must not be drawn yet", app.shown(COPY_TAG))
            val account = ConversationTimelineTestIds.ACCOUNT_REF
            val group = conversationTimelineTestGroup()
            val chat =
                ShellRoute.Conversation(
                    account,
                    group.groupIdHex,
                    ConversationOpenContext(pinnedAccountRef = account),
                    ChatListItem(group, null, null, 2, null),
                )
            composeRule.runOnUiThread { navigator.dispatch(ShellNavEvent.CommitNotificationRoute(chat)) }
            clock.autoAdvance = true
            app.settle()
            resolveKey(state)
            composeRule.runOnIdle { holder.closeForTest() }
            reopen(holder)
            assertNull("nothing may be copied after another route replaced the visit", copied())
        }
    }

    /** Staying on the page finishes the tap once the key is known, and a later visit does not repeat it. */
    @Test fun stayingCopiesOnce() =
        firstVisit(AgentPromptAction.Copy) { state, holder ->
            resolveKey(state)
            val guide = WhiteNoiseUrls.AGENT_SETUP_GUIDE_RAW
            assertEquals(context.getString(R.string.ai_agents_setup_prompt, NPUB, guide), copied())
            app.systemBack()
            clipboard.clearPrimaryClip()
            reopen(holder)
            assertNull(copied())
        }

    /** Ends the first visit with [leave] while the key is unknown and expects no trace of [tap] afterwards. */
    private fun leavingForgets(
        tap: AgentPromptAction,
        leave: (WhiteNoiseAppState, MainShellStateHolder) -> Unit,
    ) = firstVisit(tap) { state, holder ->
        leave(state, holder)
        resolveKey(state)
        reopen(holder)
        assertNull("nothing may be copied after leaving", copied())
        assertNull("no share sheet may open after leaving", shadowOf(context).nextStartedActivity)
    }

    /** Mounts the app as setup leaves it after [tap] and waits for Chats to open AI agents, its key still unknown. */
    private fun firstVisit(
        tap: AgentPromptAction,
        exercise: (WhiteNoiseAppState, MainShellStateHolder) -> Unit,
    ) {
        val fixture = ReturnFixture()
        val setup = fixture.appState.firstRunChats
        runBlocking { setup.recordCreated(ConversationTimelineTestIds.ACCOUNT_REF, "Cedar Wren") }
        setup.queue(WelcomeAction.ConnectAgent.name, prompt = tap)
        app.withMountedApp(fixture) { _, holder ->
            app.awaitCondition { app.shown(COPY_TAG) }
            app.settle()
            composeRule.onNodeWithTag(COPY_TAG).assertIsNotEnabled()
            shadowOf(context).clearNextStartedActivities()
            exercise(fixture.appState, holder)
        }
    }

    /** Publishes the created account's key the way a finished native lookup does. */
    private fun resolveKey(state: WhiteNoiseAppState) {
        composeRule.runOnIdle {
            state.profiles.publishNpubPresentation(ConversationTimelineTestIds.ACCOUNT_ID, NPUB)
        }
        app.settle()
    }

    /** Opens AI agents from Settings, as a later visit does. */
    private fun reopen(holder: MainShellStateHolder) {
        composeRule.runOnIdle { holder.restoreSection(MainSection.Settings, SettingsDetail.AiAgents) }
        app.awaitCondition { app.shown(COPY_TAG) }
        app.settle()
    }

    /** The copied text, or null while the clipboard is empty. */
    private fun copied(): String? {
        val clip = clipboard.primaryClip ?: return null
        return if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(context).toString() else null
    }

    private companion object {
        const val COPY_TAG = "ai_agents.copy_setup_prompt"
        const val MAX_FRAMES = 60
        val NPUB = "npub1" + "a".repeat(58)
    }
}
