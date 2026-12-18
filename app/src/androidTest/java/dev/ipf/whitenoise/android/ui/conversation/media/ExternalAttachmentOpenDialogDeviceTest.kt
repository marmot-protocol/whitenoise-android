package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Check touch targets and consent in a real dialog window without handing a file to another app. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ExternalAttachmentOpenDialogDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** A cancellation drops the checkbox even when reopening the same file at large text size. */
    @Test
    fun onlyConfirmedChoicesLeaveTheFileDialog() {
        val prompt = ExternalAttachmentOpenPrompt("invoice.pdf", "application/pdf", null, canRemember = true)
        var owner by mutableStateOf<String?>("first")
        val choices = mutableListOf<Boolean>()
        compose.setContent {
            WhiteNoiseTheme(fontScale = 2f) {
                owner?.let { key ->
                    ExternalAttachmentOpenDialog(
                        ownerKey = key,
                        prompt = prompt,
                        onConfirm = {
                            choices += it
                            owner = null
                        },
                        onDismiss = { owner = null },
                    )
                }
            }
        }
        checkRememberBox()
        tap(EXTERNAL_OPEN_CANCEL_TAG)
        compose.waitUntil(5_000) { owner == null }
        compose.runOnIdle {
            assertEquals(emptyList<Boolean>(), choices)
            owner = "second"
        }
        checkRememberBox()
        tap(EXTERNAL_OPEN_CONFIRM_TAG)
        compose.waitUntil(5_000) { owner == null }
        compose.runOnIdle { assertEquals(listOf(true), choices) }
    }

    /** Scroll the identity section as a user would if the dialog exceeds the viewport. */
    private fun checkRememberBox() {
        val box = compose.onNodeWithTag(EXTERNAL_OPEN_REMEMBER_TAG)
        box
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsOff()
            .performTouchInput { click() }
        box.assertIsOn()
    }

    /** Use the actual button bounds in the dialog window. */
    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).assertIsDisplayed().performTouchInput { click() }
    }
}
