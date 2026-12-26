package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.ui.onboarding.setup.AccountSetupController
import dev.ipf.whitenoise.android.ui.onboarding.setup.autoAcknowledgeSingleDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in real UI/native/relay journey. Never runs against a personal package or a supplied real identity. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class AccountSetupEndToEndTest {
    @get:Rule val composeRule = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = (composeRule.activity.application as WhiteNoiseApplication).appState

    /** Imports a disposable key, publishes a chosen name, and opens Chats after defaults and device consent. */
    @Test
    fun disposableNsecCompletesSetupThroughVisibleButtons() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("setupE2e") == "true")
        val requiredSuffix =
            requireNotNull(arguments.getString("setupE2ePackageSuffix")) {
                "Pass .preview.pr<PR_NUMBER> or .preview.prlocal as setupE2ePackageSuffix"
            }
        check(Regex("\\.preview\\.pr(?:[1-9][0-9]*|local)").matches(requiredSuffix)) {
            "Use an isolated preview package suffix"
        }
        check(context.packageName == "dev.ipf.whitenoise.android$requiredSuffix") {
            "Use the isolated onboarding test package"
        }
        val nsec =
            requireNotNull(arguments.getString("setupTestNsec")) {
                "Generate a fresh disposable nsec for this run"
            }
        composeRule.waitUntil(30_000) { app.phase == AppPhase.Onboarding }
        composeRule.onNodeWithText(context.getString(R.string.onboarding_login)).performClick()
        composeRule.onNodeWithTag("onboarding.sign_in.private_key").performTextInput(nsec)
        composeRule.onNodeWithTag("onboarding.sign_in.action").performClick()
        composeRule.waitUntil(30_000) { app.accountSetup.controller != null }
        val setup = requireNotNull(app.accountSetup.controller)
        assertNotEquals(setup.account, app.activeAccountRef)
        waitForDecision(setup, OnboardingStepFfi.PROFILE)
        openDecision(OnboardingStepFfi.PROFILE)
        click(OnboardingActionFfi.EDIT_PROFILE)
        composeRule.waitUntil(30_000) { setup.state.value.editor != null && !setup.state.value.busy }
        composeRule.onNodeWithText(context.getString(R.string.setup_display_name)).performTextInput("Onboarding test")
        composeRule
            .onNodeWithText(context.getString(R.string.setup_review_changes))
            .scrollToIfScrollable()
            .performClick()
        composeRule.waitUntil(30_000) {
            setup.state.value.snapshot
                ?.proposal != null &&
                !setup.state.value.busy
        }
        click(OnboardingActionFfi.APPROVE_REPAIR)
        completeSingleDeviceOrWaitReady(setup)
        assertEquals(setup.account, app.activeAccountRef)
    }

    /** Waits for auto-ack to reach Ready, or completes manual Stage 5 if discovery is incomplete. */
    private fun completeSingleDeviceOrWaitReady(setup: AccountSetupController) {
        composeRule.waitUntil(120_000) {
            val ready =
                app.accountSetup.controller == null &&
                    app.activeAccountRef == setup.account &&
                    app.phase == AppPhase.Ready
            val state = setup.state.value
            val step = state.currentStep
            val manualSingleDevice =
                !state.busy &&
                    step?.step == OnboardingStepFfi.SINGLE_DEVICE &&
                    !state.autoAcknowledgeSingleDevice &&
                    step.actions.isNotEmpty()
            ready || manualSingleDevice
        }
        if (app.accountSetup.controller != null) {
            openDecision(OnboardingStepFfi.SINGLE_DEVICE)
            assertNotEquals(setup.account, app.activeAccountRef)
            composeRule.activityRule.scenario.recreate()
            composeRule.waitForIdle()
            assertEquals(setup.account, app.accountSetup.controller?.account)
            openDecision(OnboardingStepFfi.SINGLE_DEVICE)
            click(OnboardingActionFfi.CONTINUE_ANYWAY)
            composeRule.waitUntil(30_000) {
                app.accountSetup.controller == null &&
                    app.activeAccountRef == setup.account &&
                    app.phase == AppPhase.Ready
            }
        }
    }

    /** Waits for an idle native checkpoint and verifies the requested step is the actionable decision. */
    private fun waitForDecision(
        setup: AccountSetupController,
        step: OnboardingStepFfi,
    ) {
        composeRule.waitUntil(120_000) {
            setup.state.value.currentStep
                ?.step == step &&
                !setup.state.value.busy
        }
        assertEquals(
            step,
            setup.state.value.currentStep
                ?.step,
        )
        assertTrue(
            "The native checkpoint must expose a decision",
            setup.state.value.currentStep!!
                .actions
                .isNotEmpty(),
        )
    }

    /** Opens the current checkpoint's detail page, where its native action buttons are shown. */
    private fun openDecision(step: OnboardingStepFfi) {
        composeRule.onNodeWithTag("setup-step-${step.name}").performScrollTo().performClick()
    }

    /** Brings the native action button into view, pinned or scrolled, before tapping it through the real surface. */
    private fun click(action: OnboardingActionFfi) {
        composeRule.onNodeWithTag("setup-action-${action.name}").scrollToIfScrollable().performClick()
    }
}
