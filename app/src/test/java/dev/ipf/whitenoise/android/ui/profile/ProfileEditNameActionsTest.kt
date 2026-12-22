package dev.ipf.whitenoise.android.ui.profile

import android.content.Context
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The name field offers two opposite actions. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ProfileEditNameActionsTest {
    @get:Rule val composeRule = createComposeRule()

    /** With the field untouched there is nothing to restore, so the action stays out of reach. */
    @Test fun restoreIsDisabledWhileTheNameMatchesTheSavedOne() {
        renderEditing(saved = SAVED_NAME)
        composeRule.onNodeWithTag("profile.restore_name").assertIsDisplayed().assertIsNotEnabled()
    }

    /** A suggestion makes the field differ, which is exactly when restoring becomes meaningful. */
    @Test fun suggestingANameEnablesRestore() {
        renderEditing(saved = SAVED_NAME)
        composeRule.onNodeWithContentDescription("Suggest name").assertExists()
        composeRule.onNodeWithTag("profile.suggest_name").performClick()
        composeRule.onNodeWithText(SUGGESTED_NAME).assertExists()
        composeRule.onNodeWithTag("profile.restore_name").assertIsEnabled()
    }

    /** Restoring puts the published name back and disables itself again, without touching the rest. */
    @Test fun restoringReturnsTheSavedNameAndDisablesItself() {
        renderEditing(saved = SAVED_NAME)
        composeRule.onNodeWithTag("profile.suggest_name").performClick()
        composeRule.onNodeWithTag("profile.restore_name").performClick()
        composeRule.onNodeWithText(SAVED_NAME).assertExists()
        composeRule.onNodeWithTag("profile.restore_name").assertIsNotEnabled()
    }

    /** Restore sits beside the field label and uses a separate target above the dice. */
    @Test fun restoreSharesTheLabelRowAboveSuggest() {
        renderEditing(saved = SAVED_NAME)
        val label = composeRule.onNodeWithText("Name", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val restore = boundsOf("profile.restore_name")
        val suggest = boundsOf("profile.suggest_name")
        assertTrue("Restore should align with the name label", label.center.y in restore.top..restore.bottom)
        assertTrue("Restore should be above Suggest name", restore.bottom <= suggest.top)
    }

    /** Reads the touch target of a tagged name action after the editor settles. */
    private fun boundsOf(tag: String): Rect = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun renderEditing(saved: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val account = "0101010101010101010101010101010101010101010101010101010101010101"
        val appState = profilePortTestState(context, "alice", account, marmot = pseudonymEngine())
        val cached = profilePortTestMetadata(saved, "A public profile shared with my contacts.")
        composeRule.setUiOtherContent {
            ProfileEditScreen(
                appState,
                {},
                { cached },
                { awaitCancellation() },
                publishProfile = { it },
                resolveAddress = { account },
                resolveLightning = { true },
            )
        }
        composeRule.onNodeWithTag("profile.edit").performClick()
        composeRule.onNodeWithTag("profile.restore_name").performScrollTo()
    }

    private companion object {
        const val SAVED_NAME = "Alice"
        const val SUGGESTED_NAME = "Quiet Otter"
    }
}

/** An engine that only answers the pseudonym draw, so the suggested name is the same every run. */
private fun pseudonymEngine(): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "randomProfilePseudonym" -> "Quiet Otter"
            "toString" -> "PseudonymEngineFixture"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> throw UnsupportedOperationException("Unused native test call: ${method.name}")
        }
    } as MarmotInterface
