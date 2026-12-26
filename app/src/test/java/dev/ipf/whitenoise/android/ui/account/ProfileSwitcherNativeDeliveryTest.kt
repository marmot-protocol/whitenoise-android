package dev.ipf.whitenoise.android.ui.account

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual rendered sheet callbacks cross a held native local-row boundary, never an assigned fake active profile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ProfileSwitcherNativeDeliveryTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun repeatedTargetSelectsOnceAndDismissesOnlyAfterNativeActivation() = heldSelection(Mode.Activate)

    @Test fun closeDuringNativeReadRejectsLateActivationAndNavigation() = heldSelection(Mode.Close)

    @Test fun wipeDuringNativeReadRejectsLateActivationAndNavigation() = heldSelection(Mode.Wipe)

    @Test fun signOutDuringNativeReadRejectsLateActivationAndNavigation() = heldSelection(Mode.SignOut)

    @Test fun disposedSheetRejectsLateActivationAndNavigation() = heldSelection(Mode.Dispose)

    @Test fun removalDuringNativeReadRejectsLateActivationAndNavigation() = heldSelection(Mode.Remove)

    @Test fun callbackOnlyRecompositionUsesCurrentCompletion() = heldSelection(Mode.Callback)

    @Test fun newerRowSelectionSupersedesHeldNativeTarget() = heldSelection(Mode.Supersede)

    @Test
    fun nativeStartupHidesTheEndedAccountWithoutCancelingTheChosenProfile() {
        startupHidesPicker(disposeAfterTimeout = false)
    }

    @Test
    fun delayedSheetDisposalAfterStartupTimeoutPreservesTheChosenProfile() {
        startupHidesPicker(disposeAfterTimeout = true)
    }

    private fun startupHidesPicker(disposeAfterTimeout: Boolean) {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fallbackReads = AtomicInteger()
        startupWithHeldSelection(held, release, fallbackReads).use { fixture ->
            val app = fixture.appState
            var delayDisposal by mutableStateOf(disposeAfterTimeout)
            var oldSheetCompletions = 0
            try {
                app.launchMutation { app.bootstrap() }
                composeRule.setUiOtherContent {
                    if ((delayDisposal || app.phase == AppPhase.Ready) && app.activeAccountRef == A.label) {
                        AccountSelectorSheet(
                            app,
                            onDismiss = {},
                            onAddAccount = {},
                            onAccountSwitched = { oldSheetCompletions++ },
                        )
                    }
                }
                composeRule.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    app.phase == AppPhase.Ready
                }
                val target = composeRule.onNodeWithTag("profile_switcher.profile.b")
                target.performClick()
                composeRule.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    held.count == 0L
                }
                if (disposeAfterTimeout) fixture.bootstrapActionableTimeoutMillis = 1L
                fixture.allowRuntimeStart()
                composeRule.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    if (disposeAfterTimeout) app.phase is AppPhase.Failed else app.phase == AppPhase.Bootstrapping
                }
                composeRule.runOnIdle { delayDisposal = false }
                composeRule.waitForIdle()
                target.assertDoesNotExist()
                release.countDown()
                composeRule.waitUntil(5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    app.bootstrapCompleted
                }
                assertEquals(AppPhase.Ready, app.phase)
                assertEquals(B.label, app.activeAccountRef)
                assertEquals(0, fallbackReads.get())
                assertEquals(0, oldSheetCompletions)
            } finally {
                fixture.allowRuntimeStart()
                release.countDown()
            }
        }
    }

    /** Native startup ends A while the picker holds B's rows and C remains the default successor. */
    private fun startupWithHeldSelection(
        held: CountDownLatch,
        release: CountDownLatch,
        fallbackReads: AtomicInteger,
    ): NotificationBootstrapTestFixture {
        val accounts = CopyOnWriteArrayList(listOf(A, C, B))
        return NotificationBootstrapTestFixture(
            ApplicationProvider.getApplicationContext<Application>(),
            accounts = accounts,
            initiallyBlockRuntimeStartSynchronously = true,
            emitStartupNotification = false,
            onRuntimeStart = { accounts[0] = A.copy(signedOut = true) },
            onPresentedChatList = { label ->
                if (label == B.label) {
                    held.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                if (label == C.label) fallbackReads.incrementAndGet()
                emptyList()
            },
        )
    }

    /** Holds the synchronous FFI read on native IO, then waits for the production request's terminal fence. */
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private fun heldSelection(mode: Mode) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val fixture =
            NotificationBootstrapTestFixture(
                context,
                accounts = listOf(A, B, C),
                emitStartupNotification = false,
                onPresentedChatList = { label ->
                    if (label == B.label) {
                        reads.incrementAndGet()
                        release.await()
                    }
                    emptyList()
                },
            )
        try {
            runBlocking { fixture.bootstrap() }
            val app = fixture.appState
            var visible by mutableStateOf(true)
            var latestCallback by mutableStateOf(false)
            var dismissals = 0
            var oldCompletions = 0
            var newCompletions = 0
            composeRule.setUiOtherContent {
                if (visible) {
                    AccountSelectorSheet(
                        app,
                        onDismiss = {
                            dismissals++
                            visible = false
                        },
                        onAddAccount = {},
                        onAccountSwitched =
                            if (latestCallback) {
                                { newCompletions++ }
                            } else {
                                { oldCompletions++ }
                            },
                    )
                }
            }
            composeRule.onNodeWithTag("profile_switcher.profile.b").performClick()
            composeRule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                reads.get() == 1
            }
            composeRule.onNodeWithTag("profile_switcher.profile.b").performClick()
            assertEquals(1, reads.get())
            assertEquals("a", app.activeAccountRef)
            assertEquals(0, oldCompletions)
            when (mode) {
                Mode.Close -> composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
                Mode.Wipe -> composeRule.runOnIdle { app.wipeInProgress = true }
                Mode.SignOut -> composeRule.runOnIdle { app.signOutInProgress = true }
                Mode.Dispose -> composeRule.runOnIdle { visible = false }
                Mode.Remove ->
                    composeRule.runOnIdle {
                        WhiteNoiseAppState::class.java
                            .getDeclaredMethod("setAccounts", List::class.java)
                            .apply { isAccessible = true }
                            .invoke(app, listOf(A, C))
                    }
                Mode.Callback -> composeRule.runOnIdle { latestCallback = true }
                Mode.Supersede -> {
                    composeRule.onNodeWithTag("profile_switcher.profile.c").performClick()
                    composeRule.waitUntil(5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        app.activeAccountRef == "c"
                    }
                }
                Mode.Activate -> Unit
            }
            // The UI change must be composed before the held native read returns, as it is on a live device.
            composeRule.waitForIdle()
            release.countDown()
            val handoff = app.accountSession.handoff
            composeRule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                handoff.captureForAccount("a") != null
            }
            composeRule.waitForIdle()
            val expected =
                when (mode) {
                    Mode.Activate, Mode.Callback -> "b"
                    Mode.Supersede -> "c"
                    else -> "a"
                }
            assertEquals(expected, app.activeAccountRef)
            assertEquals(if (mode == Mode.Callback) 1 else 0, newCompletions)
            assertEquals(if (mode == Mode.Activate || mode == Mode.Supersede) 1 else 0, oldCompletions)
            assertEquals(if (mode == Mode.Remove || mode == Mode.Dispose) 0 else 1, dismissals)
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    private enum class Mode { Activate, Close, Wipe, SignOut, Dispose, Remove, Callback, Supersede }

    private companion object {
        val A = UiOtherFixtures.account("a", "aa".repeat(32))
        val B = UiOtherFixtures.account("b", "bb".repeat(32))
        val C = UiOtherFixtures.account("c", "cc".repeat(32))
    }
}
