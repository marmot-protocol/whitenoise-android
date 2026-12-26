package dev.ipf.whitenoise.android.ui.common

import android.view.ViewTreeObserver
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** The shared dialog surface stays off the window edges and inside Material's widest dialog, whatever its content. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class DialogWidthBoundsTest {
    @get:Rule val rule = createComposeRule()

    /** Content that fills its width stops 16 dp short of each edge of a 360 dp phone. */
    @Test fun fillingContentKeepsSideMarginsOnAPhone() = assertSurfaceWidth(fill = true, expected = 328.dp)

    /** On a 320 dp window the side margins leave a 288 dp surface. */
    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun marginsWinOverTheMinimumOnTheNarrowestWindow() = assertSurfaceWidth(fill = true, expected = 288.dp)

    /** A wide window still caps a filling dialog at Material's 560 dp maximum. */
    @Test
    @Config(qualifiers = "w800dp-h1280dp-mdpi")
    fun wideWindowsCapAtTheMaximum() = assertSurfaceWidth(fill = true, expected = 560.dp)

    /** A short dialog keeps Material's natural 280 dp width instead of stretching to the bound. */
    @Test fun shortContentKeepsTheNaturalWidth() = assertSurfaceWidth(fill = false, expected = 280.dp)

    /**
     * A dialog window the platform already narrowed keeps its width: the bound is a maximum over the app window,
     * never a second margin taken from the width the dialog window offers (320 dp of a 411 dp phone stays 320 dp).
     */
    @Test fun aPlatformNarrowedDialogWindowKeepsItsWidth() {
        rule.setContent {
            Box(Modifier.requiredWidth(320.dp)) {
                Box(
                    Modifier
                        .dialogWidthBounds(windowWidth = 411.dp)
                        .fillMaxWidth()
                        .height(24.dp)
                        .testTag(DIALOG_TAG),
                )
            }
        }
        val bounds = rule.onNodeWithTag(DIALOG_TAG).getBoundsInRoot()
        assertEquals(320f, (bounds.right - bounds.left).value, WIDTH_TOLERANCE_DP)
    }

    /**
     * A 328 dp dialog wider than Android's 320 dp `config_prefDialogWidth` settles without relayout oscillation when
     * its content height grows (for example when a protected-dialog snackbar appears inside a scrolling dialog).
     */
    @Test(timeout = 10_000L)
    fun dynamicHeightDialogWiderThanPlatformPrefWidthSettlesPromptly() {
        var showSnackbar by mutableStateOf(false)
        rule.setUiOtherContent {
            val snackbar = remember { SnackbarHostState() }
            LaunchedEffect(showSnackbar) {
                if (showSnackbar) snackbar.showSnackbar("Overlay blocked")
            }
            WhiteNoiseAlertDialog(
                onDismissRequest = {},
                modifier = Modifier.testTag(DIALOG_TAG),
                title = {
                    Column {
                        Text("Title")
                        WhiteNoiseSnackbarHost(snackbar)
                    }
                },
                text = {
                    Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
                        Text("Body copy inside a scrollable dialog wider than 320 dp.")
                    }
                },
                confirmButton = { TextButton(onClick = {}) { Text("OK") } },
            )
        }
        val dialogWindow = checkNotNull(ShadowDialog.getLatestDialog()?.window)
        var layoutPasses = 0
        val listener =
            ViewTreeObserver.OnPreDrawListener {
                layoutPasses++
                true
            }
        dialogWindow.decorView.viewTreeObserver.addOnPreDrawListener(listener)
        try {
            showSnackbar = true
            rule.onNode(hasText("Overlay blocked") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        } finally {
            dialogWindow.decorView.viewTreeObserver.removeOnPreDrawListener(listener)
        }
        val bounds = rule.onNodeWithTag(DIALOG_TAG).getBoundsInRoot()
        assertEquals(328f, (bounds.right - bounds.left).value, WIDTH_TOLERANCE_DP)
        assertTrue("Dialog layout must settle in bounded passes (saw $layoutPasses)", layoutPasses < 50)
    }

    /** Renders one shared dialog and compares its surface width with [expected]. */
    private fun assertSurfaceWidth(
        fill: Boolean,
        expected: Dp,
    ) {
        rule.setUiOtherContent {
            WhiteNoiseAlertDialog(
                onDismissRequest = {},
                modifier = Modifier.testTag(DIALOG_TAG),
                title = { Text("Title") },
                text = { if (fill) Box(Modifier.fillMaxWidth().height(24.dp)) else Text("Short") },
                confirmButton = { TextButton(onClick = {}) { Text("OK") } },
            )
        }
        val bounds = rule.onNodeWithTag(DIALOG_TAG).getBoundsInRoot()
        assertEquals(expected.value, (bounds.right - bounds.left).value, WIDTH_TOLERANCE_DP)
    }

    private companion object {
        const val DIALOG_TAG = "dialog-width-bounds"
        const val WIDTH_TOLERANCE_DP = 0.5f
    }
}
