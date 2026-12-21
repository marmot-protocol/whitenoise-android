package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WarmResumeRenderedSurface
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.WhiteNoiseApp
import dev.ipf.whitenoise.android.ui.common.FULL_SCREEN_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.WARM_RESUME_USEFUL_SURFACE_TEST_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The production root keeps the sign-out handover spinner out of the useful-surface reporter, also after re-entry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class SignOutHandoverSurfaceTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val visible = mutableStateOf(true)

    /** Recomposing the root mid-handover keeps loading, and the welcome reports as useful once the handover ends. */
    @Test fun handoverSpinnerNeverReportsAsUsefulSurfaceAcrossRecreation() {
        val app = handoverApp()
        val shell = MainShellStateHolder(app, SavedStateHandle())
        composeRule.setUiOtherContent { if (visible.value) WhiteNoiseApp(app, shell, 0, 0) }
        try {
            assertHandoverLoading(app)
            composeRule.runOnIdle { visible.value = false }
            composeRule.runOnIdle { visible.value = true }
            assertHandoverLoading(app)

            // The handover ends without a successor taking over, so the welcome becomes the useful destination.
            composeRule.runOnIdle { app.signOutInProgress = false }
            composeRule.onNodeWithTag(WARM_RESUME_USEFUL_SURFACE_TEST_TAG).assertExists()
            composeRule.onNodeWithTag(FULL_SCREEN_LOADING_TEST_TAG).assertDoesNotExist()
            assertEquals(WarmResumeRenderedSurface.Onboarding, app.onboardingRenderedSurface())
        } finally {
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
            composeRule.waitForIdle()
        }
    }

    /** The root shows full-screen loading outside the useful surface and traces it as loading. */
    private fun assertHandoverLoading(app: WhiteNoiseAppState) {
        composeRule.onNodeWithTag(FULL_SCREEN_LOADING_TEST_TAG).assertExists()
        composeRule.onNodeWithTag(WARM_RESUME_USEFUL_SURFACE_TEST_TAG).assertDoesNotExist()
        assertEquals(AppPhase.Onboarding, app.phase)
        assertEquals(WarmResumeRenderedSurface.FullScreenLoading, app.onboardingRenderedSurface())
    }

    /** Sign-out cleared the active profile and reached onboarding while another signed-in profile activates. */
    private fun handoverApp(): WhiteNoiseAppState {
        val app =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(UiOtherFixtures.NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(UiOtherFixtures.account("bob", "22".repeat(32))),
                activeAccountRef = null,
            )
        // Bootstrap already ran in this process; the root's bootstrap effect only resumes it.
        listOf("bootstrapCompleted", "networkNotificationRecoverySuppressed").forEach { name ->
            WhiteNoiseAppState::class.java
                .getDeclaredField(name)
                .apply { isAccessible = true }
                .setBoolean(app, true)
        }
        app.markDefaultNotificationsEnableAttempted()
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setPhase", AppPhase::class.java)
            .apply { isAccessible = true }
            .invoke(app, AppPhase.Onboarding)
        app.signOutInProgress = true
        return app
    }
}
