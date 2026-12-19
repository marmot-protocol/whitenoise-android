package dev.ipf.whitenoise.android.ui.design

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Terminal actions belong to the presentation that accepted them, never a later account or question. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PopupSurfaceLifetimeTest {
    @get:Rule val rule = createComposeRule()

    /** A paused clock has no platform frame to publish writes made by a test-only callback. */
    private fun publish(block: () -> Unit) =
        rule.runOnIdle {
            block()
            androidx.compose.runtime.snapshots.Snapshot
                .sendApplyNotifications()
        }

    @Test fun firstTerminalActionWinsAndRunsOnceAfterExit() {
        lateinit var surface: PopupSurfaceMotion
        val actions = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, { actions += "dismiss" })
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.close { actions += "confirm" }
            surface.dismiss()
            surface.close { actions += "duplicate" }
            assertFalse(surface.acceptsInput)
            assertEquals(emptyList<String>(), actions)
        }
        rule.mainClock.advanceTimeBy(400)
        publish { assertEquals(listOf("confirm"), actions) }
        rule.mainClock.advanceTimeBy(800)
        publish { assertEquals(listOf("confirm"), actions) }
    }

    /** The final popup frame covers the handoff while the host has yet to paint its destination. */
    @Test
    fun lastFrameStaysMountedUntilItsDestinationDraws() {
        lateinit var surface: PopupSurfaceMotion
        val destinationDrawn = CompletableDeferred<Unit>()
        var dismissed = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface =
                    rememberPopupSurfaceMotion(
                        expanded = true,
                        onDismiss = { dismissed++ },
                        awaitExitFrame = { destinationDrawn.await() },
                    )
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish { surface.dismiss() }
        rule.mainClock.advanceTimeBy(400)
        publish {
            assertEquals(0f, surface.presence.value)
            assertEquals(true, surface.visible)
            assertFalse(surface.acceptsInput)
            assertEquals(0, dismissed)
            destinationDrawn.complete(Unit)
        }
        rule.mainClock.advanceTimeBy(48)
        publish {
            assertFalse(surface.visible)
            assertEquals(1, dismissed)
        }
    }

    @Test fun closeNowRunsTheFirstActionBeforeTheExitAndOnlyOnce() {
        lateinit var surface: PopupSurfaceMotion
        val actions = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, { actions += "dismiss" })
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.closeNow { actions += "archive" }
            assertEquals(listOf("archive"), actions)
            assertFalse(surface.acceptsInput)
            surface.closeNow { actions += "duplicate" }
            surface.dismiss()
            surface.close { actions += "late" }
        }
        rule.mainClock.advanceTimeByFrame()
        publish {
            assertEquals(true, surface.visible)
            assertEquals(true, surface.presence.value > 0f)
        }
        rule.mainClock.advanceTimeBy(800)
        publish {
            assertFalse(surface.visible)
            assertEquals(listOf("archive"), actions)
        }
    }

    /** Default popup surfaces accept taps immediately during entry while explicit opt-outs wait to settle. */
    @Test fun defaultSurfaceAcceptsEntryInputImmediatelyWhileOptOutWaitsForSettlement() {
        lateinit var defaultSurface: PopupSurfaceMotion
        lateinit var settleOnly: PopupSurfaceMotion
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                defaultSurface = rememberPopupSurfaceMotion(true, {})
                settleOnly = rememberPopupSurfaceMotion(true, {}, inputDuringEntry = false)
            }
        }
        rule.mainClock.advanceTimeByFrame()
        publish {
            assertEquals(true, defaultSurface.presence.value < 1f)
            assertEquals(true, defaultSurface.acceptsInput)
            assertFalse(settleOnly.acceptsInput)
        }
        rule.mainClock.advanceTimeBy(100)
        publish {
            assertEquals(true, defaultSurface.presence.value < 1f)
            assertEquals(true, defaultSurface.acceptsInput)
            assertFalse(settleOnly.acceptsInput)
        }
        rule.mainClock.advanceTimeBy(400)
        publish { assertEquals(true, settleOnly.acceptsInput) }
    }

    @Test fun dismissalCapturesAcceptedCallbackInsteadOfItsReplacement() {
        lateinit var surface: PopupSurfaceMotion
        val callback = mutableStateOf("original")
        val actions = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val accepted = callback.value
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, { actions += accepted })
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.dismiss()
            callback.value = "replacement"
        }
        rule.mainClock.advanceTimeBy(400)
        publish { assertEquals(listOf("original"), actions) }
    }

    @Test fun replacementOwnerCancelsAcceptedAction() {
        lateinit var surface: PopupSurfaceMotion
        val owner = mutableStateOf("first-account")
        var actions = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, {}, ownerKey = owner.value)
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.close { actions++ }
            owner.value = "other-account"
        }
        rule.mainClock.advanceTimeBy(800)
        publish { assertEquals(0, actions) }
    }

    @Test fun externalRemovalCancelsAcceptedAction() {
        lateinit var surface: PopupSurfaceMotion
        val expanded = mutableStateOf(true)
        var actions = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(expanded.value, {})
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.close { actions++ }
            expanded.value = false
        }
        rule.mainClock.advanceTimeBy(800)
        publish { assertEquals(0, actions) }
    }

    @Test fun busyDismissalIsRejectedBeforeStartingExit() {
        lateinit var surface: PopupSurfaceMotion
        var actions = 0
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                surface = rememberPopupSurfaceMotion(true, { actions++ }, dismissEnabled = { false })
            }
        }
        publish { surface.dismiss() }
        publish {
            assertEquals(0, actions)
            assertEquals(true, surface.visible)
        }
    }

    @Test fun forcedSourceNavigationCancelsCompletionAndReducedMotionStillRunsOnce() {
        lateinit var surface: PopupSurfaceMotion
        val animations = mutableStateOf(true)
        var actions = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides animations.value) {
                surface = rememberPopupSurfaceMotion(true, { actions++ })
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.close { actions++ }
            surface.cancelCompletion()
            animations.value = false
        }
        rule.mainClock.advanceTimeBy(800)
        publish { assertEquals(0, actions) }
    }

    @Test fun sourceInvalidationDuringClosePreservesAcceptedActionAndCompletesExit() {
        lateinit var surface: PopupSurfaceMotion
        val actions = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, { actions += "dismiss" })
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            surface.close { actions += "confirm" }
            assertFalse(surface.acceptsInput)
        }
        rule.mainClock.advanceTimeByFrame()
        publish {
            surface.invalidateSource()
            surface.close { actions += "duplicate" }
            surface.dismiss()
            assertFalse(surface.acceptsInput)
            assertEquals(emptyList<String>(), actions)
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            assertEquals(listOf("confirm"), actions)
            assertFalse(surface.visible)
            assertEquals(0f, surface.presence.value)
        }
        rule.mainClock.advanceTimeBy(800)
        publish { assertEquals(listOf("confirm"), actions) }
    }

    @Test fun sourceInvalidationWhileOpenKeepsSurfaceUsableAndAcceptsOneAction() {
        lateinit var surface: PopupSurfaceMotion
        val actions = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, { actions += "dismiss" })
            }
        }
        rule.mainClock.advanceTimeBy(400)
        publish { surface.invalidateSource() }
        rule.mainClock.advanceTimeByFrame()
        publish {
            assertEquals(true, surface.visible)
            assertEquals(1f, surface.presence.value)
            assertEquals(true, surface.acceptsInput)
            surface.close { actions += "choice" }
            surface.dismiss()
        }
        rule.mainClock.advanceTimeBy(400)
        publish {
            assertEquals(listOf("choice"), actions)
            assertFalse(surface.visible)
        }
    }

    /** Unready presentations hold both presence and input until presentationReady becomes true. */
    @Test fun measurementHoldsTheSameClockAndActionsUntilPresentationIsReady() {
        lateinit var surface: PopupSurfaceMotion
        val ready = mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, {}, presentationReady = ready.value)
            }
        }
        rule.mainClock.advanceTimeBy(800)
        publish {
            assertEquals(true, surface.visible)
            assertEquals(0f, surface.presence.value)
            assertFalse(surface.acceptsInput)
            ready.value = true
        }
        rule.mainClock.advanceTimeByFrame()
        publish { assertEquals(true, surface.acceptsInput) }
        rule.mainClock.advanceTimeBy(400)
        publish {
            assertEquals(1f, surface.presence.value)
            assertEquals(true, surface.acceptsInput)
        }
    }

    @Test fun reducedMotionBypassesMeasurementAndDismissalStillCompletesOnce() {
        lateinit var surface: PopupSurfaceMotion
        var actions = 0
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                surface = rememberPopupSurfaceMotion(true, { actions++ }, presentationReady = false)
            }
        }
        publish {
            assertEquals(true, surface.acceptsInput)
            assertEquals(1f, surface.presence.value)
            surface.dismiss()
            surface.dismiss()
        }
        publish { assertEquals(1, actions) }
    }

    @Test fun nativeDismissalDuringMeasurementCompletesWithoutStartingAnEntry() {
        lateinit var surface: PopupSurfaceMotion
        var actions = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                surface = rememberPopupSurfaceMotion(true, { actions++ }, presentationReady = false)
            }
        }
        publish { surface.dismiss() }
        rule.mainClock.advanceTimeBy(400)
        publish {
            assertEquals(1, actions)
            assertFalse(surface.visible)
            assertEquals(0f, surface.presence.value)
        }
    }
}
