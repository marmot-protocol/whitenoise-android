package dev.ipf.whitenoise.android.ui.settings

import android.os.Build
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.HistoryBackupStatus
import dev.ipf.whitenoise.android.state.HistoryBackupsState
import dev.ipf.whitenoise.android.state.RecoveryWordsSetup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real activity window keeps revealed recovery words from autofill and non-accessibility services. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class HistoryBackupsRecoveryWordsHostAndroidTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val words =
        "orbit maple canyon velvet harbor linen ember quartz tulip anchor pearl cedar".split(" ")

    @Test
    fun recoveryWordsHostIsHiddenFromAutofillAndSensitiveWhileShownThenRestored() {
        var shown by mutableStateOf(true)
        var host: View? = null
        rule.setContent {
            host = LocalView.current
            if (shown) {
                val setup = RecoveryWordsSetup(words, listOf(2, 7))
                WhiteNoiseTheme {
                    HistoryBackupsContent(
                        HistoryBackupsState(status = HistoryBackupStatus.Off, setup = setup),
                        HistoryBackupsActions(onRevealWords = { it() }),
                        onBack = {},
                    )
                }
            }
        }
        rule.onNodeWithTag("history_backups.reveal_words").performClick()
        rule.waitForIdle()
        val view = checkNotNull(host)
        val parent = view.parent as View
        assertTrue("window content is attached", view.isAttachedToWindow)
        assertFalse("shown words are excluded from autofill", view.isImportantForAutofill)
        assertTrue(
            "parent excludes its descendants",
            parent.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            assertTrue("shown words are accessibility-data-sensitive", view.isAccessibilityDataSensitive)
        }

        rule.runOnUiThread { shown = false }
        rule.waitForIdle()
        assertFalse(
            "autofill exclusion is released with the surface",
            parent.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            assertFalse("sensitivity is released with the surface", view.isAccessibilityDataSensitive)
        }
    }
}
