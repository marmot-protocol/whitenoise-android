package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ToastMessage
import dev.ipf.whitenoise.android.ui.common.ToastSnackbarVisuals
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSnackbarHost
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** New recovery copy uses the same non-copyable actionable notice policy as its production emitters. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class RecoveryInterruptionNoticeScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Captures the interrupted document save notice in the light theme. */
    @Test
    fun documentLight() = capture(R.string.document_save_interrupted, "document_light")

    /** Records a baseline of the notice for [messageRes]. */
    private fun capture(
        @StringRes messageRes: Int,
        suffix: String,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notice = ToastMessage(title = AppText.Resource(messageRes))
        val message = notice.title.resolve(context)
        composeRule.setContent {
            val host = remember { SnackbarHostState() }
            val density = LocalDensity.current
            LaunchedEffect(host) {
                host.showSnackbar(
                    ToastSnackbarVisuals(
                        message = message,
                        copyable = notice.copyable,
                        tier = notice.tier,
                        copyText = notice.diagnosticReport,
                    ),
                )
            }
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1f),
                LocalLayoutDirection provides LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    Surface(modifier = Modifier.width(360.dp).height(780.dp)) {
                        Box(Modifier.fillMaxSize()) {
                            WhiteNoiseSnackbarHost(
                                hostState = host,
                                modifier = Modifier.align(Alignment.TopCenter).testTag(TAG),
                            )
                        }
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/recovery_interruption_$suffix.png")
        try {
            composeRule.onNodeWithText(message).assertIsDisplayed()
            val dismiss =
                hasAnyAncestor(hasTestTag(TAG)) and hasClickAction() and
                    SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
            composeRule.onAllNodes(dismiss).assertCountEquals(1)
            composeRule.onNode(dismiss).assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription(context.getString(R.string.copy), substring = true)
                .assertDoesNotExist()
            composeRule.onNode(dismiss).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(message).assertDoesNotExist()
        } catch (failure: AssertionError) {
            println("Merged recovery notice semantics:\n${composeRule.onRoot().printToString()}")
            println(
                "Unmerged recovery notice semantics:\n${composeRule.onRoot(useUnmergedTree = true).printToString()}",
            )
            throw failure
        }
    }

    private companion object {
        const val TAG = "recovery_interruption_notice"
    }
}
