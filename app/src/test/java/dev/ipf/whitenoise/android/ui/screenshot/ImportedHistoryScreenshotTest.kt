package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ChatHistoryTransfer
import dev.ipf.whitenoise.android.state.ImportedHistorySource
import dev.ipf.whitenoise.android.ui.conversation.ChatHistoryTransferNotice
import dev.ipf.whitenoise.android.ui.conversation.ImportedHistoryBoundary
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The line where imported history ends and the notice while earlier messages are still arriving. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h260dp-mdpi")
class ImportedHistoryScreenshotTest {
    @get:Rule val compose = createComposeRule()

    /** Receiving, then the label for a named device, in the light theme. */
    @Test
    fun receivingAndDeviceLight() {
        val source = ImportedHistorySource.Device("Tablet")
        capture("imported_history_receiving_device_light", ChatHistoryTransfer.Receiving, source)
    }

    /** Retrying, then the label for an unnamed device, in the dark theme. */
    @Test
    fun retryingAndAnotherDeviceDark() {
        val name = "imported_history_retrying_another_device_dark"
        capture(name, ChatHistoryTransfer.Retrying, ImportedHistorySource.AnotherDevice, dark = true)
    }

    /** Records the notice for [transfer] above the label for [source] as [name]. */
    private fun capture(
        name: String,
        transfer: ChatHistoryTransfer,
        source: ImportedHistorySource,
        dark: Boolean = false,
    ) {
        compose.setContent {
            WhiteNoiseTheme(darkTheme = dark) {
                Surface {
                    Column {
                        ChatHistoryTransferNotice(transfer)
                        ImportedHistoryBoundary(source)
                    }
                }
            }
        }
        compose.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
