package dev.ipf.whitenoise.android.ui.settings

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UsageDiagnosticsDecisionFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.UsageDiagnosticsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.MainShellProcessState
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

/**
 * How the consent sheet closes, and what it does while it is open.
 *
 * The sheet is the first thing a new install shows and it has no confirm button, so closing it *is* the
 * receipt. The close therefore happens on the gesture rather than after the writes it triggers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class UsageDiagnosticsPromptDismissTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    /**
     * The thin sheet reports its animation completion once;
     * production persistence is tested through the startup owner.
     */
    @Test
    fun closingReportsDoneOnce() =
        runTest {
            val state = privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED)
            state.refreshSecurityPrivacySettings()
            var doneCount = 0
            composeRule.setContent {
                WhiteNoiseTheme { UsageDiagnosticsPrompt(state, onCloseStarted = {}) { doneCount += 1 } }
            }

            composeRule.onNodeWithContentDescription(CLOSE).performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { idleAnd { doneCount > 0 } }
            repeat(SETTLING_PASSES) { composeRule.waitForIdle() }

            assertEquals("the sheet must report done exactly once", 1, doneCount)
        }

    /**
     * Choosing an option leaves the sheet usable rather than tearing it down.
     *
     * This does not prove the sheet was never rebuilt: that rebuild shows as an animation, and a settled
     * frame has the sheet back where it started either way. It catches the coarser failure — a choice
     * leaving the sheet gone or its close unreachable — while the rebuild itself is prevented by
     * remembering the confirm-value-change lambda, documented where that is written.
     */
    @Test
    fun choosingAnOptionLeavesTheSheetUsable() =
        runTest {
            val state = privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED)
            state.refreshSecurityPrivacySettings()
            var choiceStarted = 0
            composeRule.setContent {
                WhiteNoiseTheme {
                    UsageDiagnosticsPrompt(
                        state,
                        onChoiceStarted = { choiceStarted++ },
                        onCloseStarted = {},
                        onDone = {},
                    )
                }
            }

            composeRule.onAllNodes(isToggleable())[0].performClick()
            assertEquals("an explicit choice must pin the sheet before its receipt settles", 1, choiceStarted)
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { idleAnd { !state.diagnostics.busy } }

            composeRule.onNodeWithContentDescription(CLOSE).assertIsDisplayed()
        }

    /** Turning diagnostic logs on from the sheet saves directly, like usage, with no confirmation dialog. */
    @Test
    fun enablingLogsSavesWithoutConfirmation() =
        runTest {
            val state = privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED)
            state.refreshSecurityPrivacySettings()
            composeRule.setContent {
                WhiteNoiseTheme { UsageDiagnosticsPrompt(state, onCloseStarted = {}, onDone = {}) }
            }

            composeRule.onAllNodes(isToggleable())[1].performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { idleAnd { state.auditLogSettings?.enabled == true } }

            assertTrue(
                "the onboarding logs toggle must not open the upload confirmation",
                composeRule.onAllNodesWithText(AUDIT_CONFIRMATION_TITLE).fetchSemanticsNodes().isEmpty(),
            )
        }

    /**
     * A close that arrives before the sheet recomposes reads the current pins, so a logs save started in
     * the same frame keeps the sheet open instead of letting the close queue a decline over it.
     */
    @Test
    fun closeInTheSameFrameAsAChoiceSeesItsSave() {
        var mode: PromptCloseMode? = PromptCloseMode.RECORD
        var closeStarted = 0
        lateinit var finish: () -> Unit
        composeRule.setContent {
            finish =
                rememberPromptFinish(
                    remember { PromptCloseState() },
                    hide = {},
                    mode = { mode },
                    onCloseStarted = { closeStarted++ },
                    onDone = {},
                    onDismissFailedClose = {},
                )
        }
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            mode = null
            finish()
        }

        assertEquals("a close must not record declines while a choice is still saving", 0, closeStarted)
    }

    /** Exercises the production startup owner rather than an always-mounted callback-only sheet. */
    @Test
    fun failedStartupDismissalOffersRetryAndPersistsTheDecline() =
        runTest {
            var writes = 0
            val state =
                privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, beforeSave = {
                    writes += 1
                    if (writes == 1) error("Rejected consent write")
                })
            state.refreshSecurityPrivacySettings()
            composeRule.setContent { WhiteNoiseTheme { StartupUsageDiagnosticsPrompt(state) } }
            composeRule.onNodeWithContentDescription(CLOSE).performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { idleAnd { state.diagnostics.failed } }
            assertNull(state.diagnostics.observations.ticket())
            composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) {
                idleAnd {
                    !state.diagnostics.busy &&
                        state.diagnostics.snapshot
                            ?.settings
                            ?.decision == UsageDiagnosticsDecisionFfi.DECLINED
                }
            }
            composeRule.onNodeWithContentDescription(CLOSE).assertDoesNotExist()
            assertEquals("only the failed decline is retried", 2, writes)
            assertEquals(false, state.diagnostics.granted)
            state.refreshSecurityPrivacySettings()
            composeRule.onNodeWithContentDescription(CLOSE).assertDoesNotExist()
        }

    /**
     * A close whose decline keeps failing no longer traps the reader (#2820): the recovery sheet can be
     * closed, nothing further is written or granted, and the unsaved choice is asked for again next launch.
     */
    @Test
    fun repeatedlyFailingCloseCanBeLeftUnsavedAndAsksAgainNextLaunch() =
        runTest {
            var writes = 0
            val state =
                privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, beforeSave = {
                    writes += 1
                    error("Rejected consent write")
                })
            val owner = StartupDiagnosticsCloseState()
            state.refreshSecurityPrivacySettings()
            composeRule.setContent { WhiteNoiseTheme { StartupUsageDiagnosticsPrompt(state, owner) } }
            composeRule.onNodeWithContentDescription(CLOSE).performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) {
                idleAnd { owner.prompt == StartupDiagnosticsPromptState.CLOSE_ERROR }
            }
            composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { idleAnd { !owner.busy && owner.failed } }

            composeRule.onNodeWithContentDescription(CLOSE).assertIsEnabled().performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) {
                idleAnd { owner.prompt == StartupDiagnosticsPromptState.CLOSED }
            }
            composeRule.onNodeWithContentDescription(CLOSE).assertDoesNotExist()
            assertEquals("dismissing a failed close writes nothing further", 2, writes)
            assertEquals("Settings keeps the failed choice retryable", true, state.diagnostics.failed)
            assertEquals(false, state.diagnostics.granted)
            assertNull(state.diagnostics.observations.ticket())

            val relaunched = UsageDiagnosticsController()
            relaunched.refresh(nativeOf(state))
            assertEquals("the unsaved decline is asked for again", true, relaunched.requiresChoice)
            assertEquals(false, relaunched.granted)
            assertEquals(
                StartupDiagnosticsPromptState.CHOICE,
                StartupDiagnosticsCloseState().prompt.refreshed(
                    decisionLoaded = true,
                    choiceRequired = relaunched.requiresChoice,
                    readFailed = false,
                ),
            )
        }

    /** Reads the fixture's native receipt store, standing in for the same store after a process restart. */
    private fun nativeOf(state: WhiteNoiseAppState): MarmotInterface =
        (
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .get(state) as AppMarmotRuntime
        ).marmot

    /**
     * The production owner hides while a decline is pending, then restores a deliberate retry surface. Its waits are
     * on what the reader sees, with bounds generous enough for a saturated full-suite run.
     */
    @Test
    fun slowRejectedCloseHidesBeforeFailureAndReopensRecovery() =
        runTest {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val state =
                privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, beforeSave = {
                    entered.countDown()
                    release.await()
                    error("Rejected delayed decline")
                })
            state.refreshSecurityPrivacySettings()
            composeRule.setContent { WhiteNoiseTheme { StartupUsageDiagnosticsPrompt(state) } }
            try {
                composeRule.onNodeWithContentDescription(CLOSE).performClick()
                composeRule.waitUntil(timeoutMillis = LOADED_SUITE_TIMEOUT_MS) {
                    idleAnd {
                        entered.count == 0L &&
                            composeRule.onAllNodesWithContentDescription(CLOSE).fetchSemanticsNodes().isEmpty()
                    }
                }
                assertNull(state.diagnostics.observations.ticket())
            } finally {
                release.countDown()
            }
            composeRule.waitUntil(timeoutMillis = LOADED_SUITE_TIMEOUT_MS) {
                idleAnd { composeRule.onAllNodesWithText(RETRY).fetchSemanticsNodes().isNotEmpty() }
            }
            composeRule.onNodeWithText(RETRY).assertIsDisplayed()
            assertTrue(state.diagnostics.failed)
            assertNull(state.diagnostics.observations.ticket())
        }

    /** Removing startup presentation during hide must not resurrect a successfully declined sheet. */
    @Test
    fun removedPresentationSettlesItsInFlightClose() = removedPresentationSettlesClose(rejectFirst = false)

    /** A removed presentation still exposes a failed close on return and settles only explicit Retry. */
    @Test
    fun removedPresentationRestoresFailedCloseForRetry() = removedPresentationSettlesClose(rejectFirst = true)

    /** Removes the sheet mid-close, then returns to check the owner settled or offers Retry. */
    private fun removedPresentationSettlesClose(rejectFirst: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes =
            java.util.concurrent.atomic
                .AtomicInteger()
        val state =
            privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED, beforeSave = {
                val attempt = writes.incrementAndGet()
                entered.countDown()
                release.await()
                if (rejectFirst && attempt == 1) error("Rejected while presentation was removed")
            })
        val owner = StartupDiagnosticsCloseState()
        val presented = mutableStateOf(true)
        runBlocking { state.refreshSecurityPrivacySettings() }
        composeRule.setContent {
            WhiteNoiseTheme { if (presented.value) StartupUsageDiagnosticsPrompt(state, owner) }
        }
        try {
            composeRule.mainClock.autoAdvance = false
            composeRule.onNodeWithContentDescription(CLOSE).performClick()
            presented.value = false
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.mainClock.autoAdvance = true
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) { idleAnd { entered.count == 0L } }
        } finally {
            composeRule.mainClock.autoAdvance = true
            release.countDown()
        }
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) {
            idleAnd {
                if (rejectFirst) {
                    state.diagnostics.failed
                } else {
                    state.diagnostics.snapshot
                        ?.settings
                        ?.decision == UsageDiagnosticsDecisionFfi.DECLINED
                }
            }
        }
        presented.value = true
        composeRule.waitForIdle()
        if (rejectFirst) {
            assertEquals(StartupDiagnosticsPromptState.CLOSE_ERROR, owner.prompt)
            assertNull(state.diagnostics.observations.ticket())
            composeRule.onNodeWithText("Retry").assertIsDisplayed().performClick()
            composeRule.waitUntil(timeoutMillis = TIMEOUT_MS) {
                idleAnd {
                    state.diagnostics.snapshot
                        ?.settings
                        ?.decision == UsageDiagnosticsDecisionFfi.DECLINED
                }
            }
        }
        composeRule.onNodeWithContentDescription(CLOSE).assertDoesNotExist()
        assertEquals(if (rejectFirst) 2 else 1, writes.get())
        assertEquals(StartupDiagnosticsPromptState.CLOSED, owner.prompt)
    }

    /** A fresh Activity holder receives the in-flight close; a replacement runtime receives no old result. */
    @Test
    fun replacementHolderRetainsCloseUntilNativeSaveSettles() =
        runTest {
            val state = privacyAppState(UsageDiagnosticsDecisionFfi.ACCEPTANCE_REQUIRED)
            val process = MainShellProcessState(state)
            val first = MainShellStateHolder(state, SavedStateHandle(), process)
            val owner = first.startupDiagnosticsPrompt(state.runtimeGeneration)
            val attempt = owner.begin(false, true)!!
            owner.hidden()
            val replacement = MainShellStateHolder(state, SavedStateHandle(), process)
            val retained = replacement.startupDiagnosticsPrompt(state.runtimeGeneration)
            org.junit.Assert.assertSame(owner, retained)
            retained.save(attempt, { true }, { error("Audit already settled") }, { false })
            assertEquals(StartupDiagnosticsPromptState.CLOSE_ERROR, retained.prompt)
            retained.save(retained.retry()!!, { true }, { error("Do not repeat saved audit") }, { true })
            assertEquals(StartupDiagnosticsPromptState.CLOSED, retained.prompt)
            val newRuntime = replacement.startupDiagnosticsPrompt(state.runtimeGeneration + 1)
            org.junit.Assert.assertNotSame(retained, newRuntime)
            assertEquals(StartupDiagnosticsPromptState.AWAITING_RECEIPT, newRuntime.prompt)
        }

    /** Drains the main looper before evaluating a wait condition. */
    private fun idleAnd(condition: () -> Boolean): Boolean {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        return condition()
    }

    private companion object {
        const val CLOSE = "Close"
        const val TIMEOUT_MS = 5_000L
        const val RETRY = "Retry"
        const val AUDIT_CONFIRMATION_TITLE = "Share group diagnostic logs with White Noise?"

        /** Wall-clock bound for waits that a saturated full-suite run can stretch well past [TIMEOUT_MS]. */
        const val LOADED_SUITE_TIMEOUT_MS = 30_000L
        const val SETTLING_PASSES = 3
    }
}
