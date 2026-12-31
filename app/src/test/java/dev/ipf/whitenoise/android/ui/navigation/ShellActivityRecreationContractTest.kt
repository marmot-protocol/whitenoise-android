package dev.ipf.whitenoise.android.ui.navigation

import android.content.ClipboardManager
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.PushWakeRecoveryStart
import dev.ipf.whitenoise.android.PushWakeRecoveryStartTest
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.detachFrom
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.publishNpubPresentation
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Recreation through the production Activity, which reacquires the shell's state holder from its retained
 * ViewModel store. The composition-only restoration case lives in [ShellBackLadderContractTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi", application = ContractShellTestApplication::class)
class ShellActivityRecreationContractTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    /** Asserts every route audit this test drove found a well-formed stack and a matching saved section. */
    @get:Rule
    val routeAudit = ShellRouteAuditRule()

    /**
     * Chat details and the conversation controller survive the Activity being destroyed and created again, and
     * Back on the new Activity still returns to that conversation first.
     */
    @Test fun activityRecreationKeepsChatDetailsOpenOnTheSameController() {
        val message =
            timelineRecord("ab".repeat(32), 1uL)
                .copy(groupIdHex = ConversationTimelineTestIds.GROUP_ID, plaintext = CONVERSATION_MESSAGE)
        val script = ScriptedConversationTimelineSubscription(timelinePage(message))
        val fixture = ReturnFixture(timelineScripts = listOf(script))
        val seededBootstrap = CompletableDeferred<Unit>()
        seedReadyStartup(fixture.appState, seededBootstrap)
        ContractShellTestApplication.fixtureAppState = fixture.appState
        try {
            ActivityScenario.launch(MainActivity::class.java).use { detailsSurviveRecreation(it, fixture) }
        } finally {
            seededBootstrap.complete(Unit)
            // The last Activity is gone, so the process-owned shell state ends with it, as the task's removal does.
            ApplicationProvider.getApplicationContext<WhiteNoiseApplication>().mainShellProcessState.release()
            ContractShellTestApplication.fixtureAppState = null
        }
    }

    /**
     * A launch that Android delivers after the Application has started holds the interrupted push-wake check, a
     * configuration change before the first frame keeps it held, and only the screen really leaving releases it.
     */
    @Test fun aLaunchAfterApplicationStartHoldsThePushWakeCheckThroughRecreation() {
        val fixture = ReturnFixture()
        val seededBootstrap = CompletableDeferred<Unit>()
        seedReadyStartup(fixture.appState, seededBootstrap)
        ContractShellTestApplication.fixtureAppState = fixture.appState
        val application = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
        var checks = 0
        val start = PushWakeRecoveryStart { checks++ }
        start.attach(application)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("nothing says what started the process until Android delivers it", 0, checks)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                Robolectric.buildService(PushWakeRecoveryStartTest.ProbeService::class.java)
                assertEquals("the launched main screen must hold the check", 0, checks)

                scenario.recreate()
                Robolectric.buildService(PushWakeRecoveryStartTest.ProbeService::class.java)
                assertEquals("a configuration change is not the main screen leaving", 0, checks)

                scenario.moveToState(Lifecycle.State.CREATED)
                assertEquals("a main screen stopped without its first-frame signal owes the check", 1, checks)
            }
        } finally {
            start.detachFrom(application)
            seededBootstrap.complete(Unit)
            application.mainShellProcessState.release()
            ContractShellTestApplication.fixtureAppState = null
        }
    }

    /**
     * The Copy tap that created the account survives a turned screen and a recreated Activity while its key is still
     * loading, and then copies exactly once.
     */
    @Test fun aWaitingSetupPromptSurvivesRotationAndRecreationAndCopiesOnce() {
        val fixture = ReturnFixture()
        val setup = fixture.appState.firstRunChats
        runBlocking { setup.recordCreated(ConversationTimelineTestIds.ACCOUNT_REF, "Cedar Wren") }
        setup.queue(WelcomeAction.ConnectAgent.name, prompt = AgentPromptAction.Copy)
        val seededBootstrap = CompletableDeferred<Unit>()
        seedReadyStartup(fixture.appState, seededBootstrap)
        ContractShellTestApplication.fixtureAppState = fixture.appState
        val application = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
        val clipboard = application.getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        var copies = 0
        clipboard.addPrimaryClipChangedListener { if (clipboard.hasPrimaryClip()) copies++ }
        val npub = "npub1" + "a".repeat(58)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitCondition { agentsShown() }
                RuntimeEnvironment.setQualifiers("+land")
                scenario.onActivity { it.onConfigurationChanged(it.resources.configuration) }
                awaitCondition { agentsShown() }
                scenario.recreate()
                awaitCondition { agentsShown() }
                assertEquals("nothing is copied before the key is known", 0, copies)
                scenario.onActivity {
                    fixture.appState.profiles.publishNpubPresentation(ConversationTimelineTestIds.ACCOUNT_ID, npub)
                }
                awaitCondition { copies > 0 }
                val copied = checkNotNull(clipboard.primaryClip).getItemAt(0)
                assertTrue(copied.text.contains(npub))
                scenario.recreate()
                awaitCondition { agentsShown() }
                assertEquals("the tap copies once", 1, copies)
            }
        } finally {
            seededBootstrap.complete(Unit)
            application.mainShellProcessState.release()
            ContractShellTestApplication.fixtureAppState = null
        }
    }

    /** Opens chat details on [scenario]'s Activity, recreates it, and checks what the new Activity shows. */
    private fun detailsSurviveRecreation(
        scenario: ActivityScenario<MainActivity>,
        fixture: ReturnFixture,
    ) {
        run {
            var first: MainActivity? = null
            scenario.onActivity { first = it }
            val process = (requireNotNull(first).application as WhiteNoiseApplication).mainShellProcessState
            awaitCondition { rowShown(fixture) }
            composeRule.onNodeWithTag("chat.row.${fixture.target.groupIdHex}").performClick()
            awaitCondition { process.selectedChat.value?.id == fixture.target.groupIdHex }
            awaitCondition { composeRule.onAllNodes(conversationHeader()).fetchSemanticsNodes().isNotEmpty() }
            awaitCondition { messageShown() }
            composeRule.onNode(conversationHeader()).performClick()
            awaitCondition { detailsShown() }
            assertFalse("details must cover the transcript", messageShown())
            val opened = fixture.appState.attachedConversationControllers().single()
            scenario.recreate()
            var second: MainActivity? = null
            scenario.onActivity { second = it }
            awaitCondition { detailsShown() }
            assertNotSame("recreation must build a new Activity", first, second)
            assertTrue("chat details must survive Activity recreation", detailsShown())
            assertSame(opened, fixture.appState.attachedConversationControllers().single())
            assertEquals(fixture.target.groupIdHex, process.selectedChat.value?.id)
            Espresso.pressBack()
            awaitCondition { !detailsShown() }
            assertEquals(fixture.target.groupIdHex, process.selectedChat.value?.id)
            awaitCondition { messageShown() }
            composeRule.onNode(hasText(CONVERSATION_MESSAGE, substring = true)).assertIsDisplayed()
            composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
        }
    }

    /**
     * Puts [appState] on its ready surface with a bootstrap attempt already in flight, so the Activity's own
     * bootstrap call attaches to that attempt and never starts a native runtime.
     */
    private fun seedReadyStartup(
        appState: WhiteNoiseAppState,
        attempt: CompletableDeferred<Unit>,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(appState, AppPhase.Ready)
        runBlocking { appState.accountSession.bootstrapAttempts.currentOrStart { attempt } }
    }

    /** True while the target chat's list row is composed. */
    private fun rowShown(fixture: ReturnFixture): Boolean {
        val rows = composeRule.onAllNodesWithTag("chat.row.${fixture.target.groupIdHex}")
        return rows.fetchSemanticsNodes().isNotEmpty()
    }

    /** True while the conversation's one message is composed. */
    private fun messageShown(): Boolean {
        val carriers = composeRule.onAllNodes(hasText(CONVERSATION_MESSAGE, substring = true))
        return carriers.fetchSemanticsNodes().isNotEmpty()
    }

    /** True while AI agents is composed. */
    private fun agentsShown(): Boolean {
        val copy = composeRule.onAllNodesWithTag("ai_agents.copy_setup_prompt")
        return copy.fetchSemanticsNodes().isNotEmpty()
    }

    /** True while the chat details list is composed. */
    private fun detailsShown(): Boolean = composeRule.onAllNodesWithTag(DETAILS_TAG).fetchSemanticsNodes().isNotEmpty()

    /** The conversation header, the one clickable heading on the conversation, which opens its details. */
    private fun conversationHeader() = hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    /** Waits for asynchronous shell settlement, idling the Robolectric main looper between checks. */
    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(WAIT_MILLIS) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        composeRule.waitForIdle()
    }

    private companion object {
        const val DETAILS_TAG = "chat_info.list"
        const val CONVERSATION_MESSAGE = "recreated conversation only message"
        const val WAIT_MILLIS = 10_000L
    }
}

/** The production application with startup services off and its app state supplied by the test. */
class ContractShellTestApplication : WhiteNoiseApplication() {
    override val appState: WhiteNoiseAppState
        get() = requireNotNull(fixtureAppState) { "the test must supply the app state before launch" }

    /** No background work or native bootstrap belongs to a route contract. */
    override fun onCreate() {
        dev.ipf.whitenoise.android.media.sandbox
            .installLocalStoreTestKeys()
    }

    companion object {
        /** The fixture state the next launched Activity reads. */
        @Volatile
        var fixtureAppState: WhiteNoiseAppState? = null
    }
}
