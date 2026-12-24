package dev.ipf.whitenoise.android.ui.navigation

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.FullyDrawnReporter
import androidx.activity.FullyDrawnReporterOwner
import androidx.activity.compose.LocalFullyDrawnReporterOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.rules.ActivityScenarioRule
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.WhiteNoiseApp
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.common.LocalWindowLayout
import dev.ipf.whitenoise.android.ui.common.WindowLayout
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows.shadowOf

/**
 * The production app root mounted over [ReturnFixture], one level above [MountedContractShell]. The root, not the
 * shell, decides whether the shell is composed at all, so anything that depends on app lock is driven from here.
 */
internal class MountedContractApp(
    private val composeRule: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>,
) {
    /** How often the root told Android that the app is fully drawn. */
    var fullyDrawnReports = 0
        private set
    private val fullyDrawnOwner =
        object : FullyDrawnReporterOwner {
            override val fullyDrawnReporter = FullyDrawnReporter({ it.run() }) { fullyDrawnReports += 1 }
        }

    /**
     * Mounts the production root at a single-pane width and always releases its jobs. It waits for the settled chat
     * list, unless the root starts in another [phase] than Ready, for a test that drives the start itself.
     */
    fun withMountedApp(
        fixture: ReturnFixture = ReturnFixture(),
        onRequestAppUnlock: () -> Unit = {},
        shellLifecycle: LifecycleOwner? = null,
        phase: AppPhase = AppPhase.Ready,
        exercise: (ReturnFixture, MainShellStateHolder) -> Unit,
    ) {
        withGlobalSnapshotApply {
            val mounted = mutableStateOf(true)
            val seededBootstrap = CompletableDeferred<Unit>()
            seedReadyStartup(fixture.appState, seededBootstrap)
            setPhase(fixture.appState, phase)
            val holder = MainShellStateHolder(fixture.appState, SavedStateHandle())
            val controller =
                holder.chatsController(ConversationTimelineTestIds.ACCOUNT_REF, fixture.appState.runtimeGeneration)
            fixture.appState.setAppInForeground(true)
            composeRule.setContent {
                if (mounted.value) {
                    CompositionLocalProvider(
                        LocalFullyDrawnReporterOwner provides fullyDrawnOwner,
                        LocalWindowLayout provides WindowLayout.fromSize(SINGLE_PANE),
                        LocalLifecycleOwner provides (shellLifecycle ?: LocalLifecycleOwner.current),
                    ) {
                        WhiteNoiseTheme {
                            WhiteNoiseApp(
                                appState = fixture.appState,
                                mainShellStateHolder = holder,
                                warmResumeTraceToken = 1,
                                warmResumeEpoch = 1,
                                onRequestAppUnlock = onRequestAppUnlock,
                            )
                        }
                    }
                }
            }
            try {
                if (phase == AppPhase.Ready) {
                    awaitCondition { controller.items.size == fixture.rows.size && !controller.isLoading }
                    composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + 500L)
                    composeRule.waitForIdle()
                }
                exercise(fixture, holder)
            } finally {
                composeRule.runOnIdle {
                    mounted.value = false
                    holder.release()
                }
                composeRule.waitForIdle()
                seededBootstrap.complete(Unit)
            }
        }
    }

    /** Opens the fixture's target chat from its list row and waits for the route to settle. */
    fun openTarget(
        fixture: ReturnFixture,
        holder: MainShellStateHolder,
    ) {
        composeRule.onNodeWithTag("chat.row.${fixture.target.groupIdHex}").assertIsDisplayed().performClick()
        awaitCondition { holder.selectedChat.value?.id == fixture.target.groupIdHex }
        settle()
    }

    /** Shows the lock screen, as the app-lock decision does when the app returns after its delay. */
    fun lock(appState: WhiteNoiseAppState) {
        composeRule.runOnIdle { appState.setAppLockScreenVisibleForTest(true) }
        awaitCondition { shown(LOCK_SCREEN_TAG) }
        settle()
    }

    /** Hides the lock screen, as a successful unlock does, and lets the shell mount again. */
    fun unlock(appState: WhiteNoiseAppState) {
        composeRule.runOnIdle { appState.setAppLockScreenVisibleForTest(false) }
        awaitCondition { !shown(LOCK_SCREEN_TAG) }
        settle()
    }

    /** Delivers Back as the system does, to whichever window has focus, and lets the route settle. */
    fun systemBack() {
        Espresso.pressBack()
        settle()
    }

    /** True while a node carrying [tag] is composed. */
    fun shown(tag: String): Boolean = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** True while any composed node, merged or not, carries [text]. */
    fun reads(text: String): Boolean {
        val carriers = composeRule.onAllNodes(hasText(text, substring = true), useUnmergedTree = true)
        return carriers.fetchSemanticsNodes().isNotEmpty()
    }

    /** Lets route transitions and their one-frame retention finish. */
    fun settle() {
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
    }

    /** Polls only for observable asynchronous shell/controller settlement. */
    fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        composeRule.waitForIdle()
    }

    /**
     * Puts [appState] on its ready surface with a bootstrap attempt already in flight, so the root's own bootstrap
     * call attaches to that attempt and never starts a native runtime.
     */
    internal fun seedReadyStartup(
        appState: WhiteNoiseAppState,
        attempt: CompletableDeferred<Unit>,
    ) {
        setPhase(appState, AppPhase.Ready)
        runBlocking { appState.accountSession.bootstrapAttempts.currentOrStart { attempt } }
    }

    /** Moves [appState] to [phase], which only the app state itself does in production. */
    fun setPhase(
        appState: WhiteNoiseAppState,
        phase: AppPhase,
    ) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(appState, phase)
    }

    companion object {
        const val LOCK_SCREEN_TAG = "app.lock"
        private val SINGLE_PANE = DpSize(660.dp, 800.dp)
    }
}
