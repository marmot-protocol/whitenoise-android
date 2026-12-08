package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ChatHistoryTransfer
import dev.ipf.whitenoise.android.state.ImportedHistorySource
import dev.ipf.whitenoise.android.ui.conversation.ChatHistoryTransferNotice
import dev.ipf.whitenoise.android.ui.conversation.ImportedHistoryBoundary
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** The line where imported history ends and the notice while earlier messages are still arriving. */
@Config(qualifiers = "en-rUS-w360dp-h260dp-mdpi")
class ImportedHistoryScreenshotTest : ShotsComposeTest() {
    /** Receiving, then the label for a named device, in the light theme. */
    @Test fun receivingAndDeviceLight() {
        val source = ImportedHistorySource.Device("Tablet")
        capture("imported_history_receiving_device_light", ChatHistoryTransfer.Receiving, source)
    }

    /** Retrying, then the label for an unnamed device, in the dark theme. */
    @Test fun retryingAndAnotherDeviceDark() {
        val name = "imported_history_retrying_another_device_dark"
        capture(name, ChatHistoryTransfer.Retrying, ImportedHistorySource.AnotherDevice, dark = true)
    }

    private fun capture(
        name: String,
        transfer: ChatHistoryTransfer,
        source: ImportedHistorySource,
        dark: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark) {
                Surface {
                    Column {
                        ChatHistoryTransferNotice(transfer)
                        ImportedHistoryBoundary(source)
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
