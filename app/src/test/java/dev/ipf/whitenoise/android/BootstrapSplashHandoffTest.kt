package dev.ipf.whitenoise.android

import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.awaitBootstrapAttempt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootstrapSplashHandoffTest {
    /** The system splash yields quickly to the branded Compose loading surface. */
    @Test
    fun systemSplashHandsSlowBootstrapToComposePromptly() {
        assertTrue(shouldRetainSystemSplash(AppPhase.Bootstrapping, MAX_RETAINED_SYSTEM_SPLASH_MILLIS - 1L))
        assertFalse(shouldRetainSystemSplash(AppPhase.Bootstrapping, MAX_RETAINED_SYSTEM_SPLASH_MILLIS))
        assertTrue(MAX_RETAINED_SYSTEM_SPLASH_MILLIS <= 300L)
    }

    /** A share launch never hands off to the ordinary startup surface or an unseeded picker. */
    @Test
    fun pendingShareKeepsSystemSplashUntilItsLocalPickerFrameIsReady() {
        assertTrue(
            shouldRetainSystemSplash(
                phase = AppPhase.Bootstrapping,
                elapsedMs = MAX_RETAINED_SYSTEM_SPLASH_MILLIS * 4,
                pendingShareFirstFrameReady = false,
            ),
        )
        assertTrue(
            shouldRetainSystemSplash(
                phase = AppPhase.Ready,
                elapsedMs = MAX_RETAINED_SYSTEM_SPLASH_MILLIS * 4,
                firstUsefulFrameReady = true,
                pendingShareFirstFrameReady = false,
            ),
        )
        assertFalse(
            shouldRetainSystemSplash(
                phase = AppPhase.Ready,
                elapsedMs = MAX_RETAINED_SYSTEM_SPLASH_MILLIS * 4,
                firstUsefulFrameReady = true,
                pendingShareFirstFrameReady = true,
            ),
        )
    }

    /** Account setup and recovery remain explicit surfaces rather than frozen share splashes. */
    @Test
    fun pendingShareDoesNotHideOnboardingOrFailureBehindSystemSplash() {
        val failure = AppPhase.Failed(ErrorPresentation(AppText.Plain("safe"), "operation=TEST"))

        assertFalse(
            shouldRetainSystemSplash(
                phase = AppPhase.Onboarding,
                elapsedMs = 0L,
                pendingShareFirstFrameReady = false,
            ),
        )
        assertFalse(
            shouldRetainSystemSplash(
                phase = failure,
                elapsedMs = 0L,
                pendingShareFirstFrameReady = false,
            ),
        )
    }

    @Test
    fun completedAndFailedPhasesNeverRetainSystemSplash() {
        val failure = AppPhase.Failed(ErrorPresentation(AppText.Plain("safe"), "operation=TEST"))

        assertFalse(shouldRetainSystemSplash(AppPhase.Ready, 0L))
        assertFalse(shouldRetainSystemSplash(AppPhase.Onboarding, 0L))
        assertFalse(shouldRetainSystemSplash(failure, 0L))
    }

    @Test
    fun stalledAttemptTimesOutAndRetryCanAwaitTheSameAttempt() =
        runTest {
            val attempt = CompletableDeferred<Unit>()

            assertFalse(awaitBootstrapAttempt(attempt, timeoutMillis = 1L))
            assertTrue(attempt.isActive)

            attempt.complete(Unit)
            assertTrue(awaitBootstrapAttempt(attempt, timeoutMillis = 1L))
        }

    @Test
    fun normalAttemptCompletesWithoutTimeout() =
        runTest {
            val attempt = CompletableDeferred(Unit)

            assertTrue(awaitBootstrapAttempt(attempt, timeoutMillis = 1L))
        }
}
