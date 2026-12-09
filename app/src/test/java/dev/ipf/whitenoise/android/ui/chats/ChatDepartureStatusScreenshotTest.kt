package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatDepartureStage
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatDepartureStatusScreenshotTest : ShotsComposeTest() {
    @Test fun lightPartialFailure() = capture("light")

    @Test fun darkPartialFailure() = capture("dark", dark = true)

    @Test fun amoledPartialFailure() = capture("amoled", dark = true, amoled = true)

    @Test fun largeRtlPartialFailure() = capture("large_rtl", scale = 2f, rtl = true)

    /** #3310: an abandonment batch reports each unfinished chat in abandonment wording, never as a departure. */
    @Test fun abandonmentBatchReportsUnfinishedChatsInAbandonmentWording() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val targets =
            listOf(
                ChatDepartureTarget("dm", "Alice", isDm = true),
                ChatDepartureTarget("group", "Hiking club", isDm = false),
            )
        val result =
            ChatDepartureBatchResult(mapOf("dm" to ChatDepartureOutcome.FAILED, "group" to ChatDepartureOutcome.FAILED))
        composeRule.setContent {
            WhiteNoiseTheme { ChatDepartureResultContent(result, targets, emptyMap(), abandon = true) }
        }
        composeRule.onNodeWithText("Alice: ${app.getString(R.string.toast_couldnt_delete_chat)}").assertExists()
        composeRule.onNodeWithText("Hiking club: ${app.getString(R.string.toast_couldnt_reset_group)}").assertExists()
    }

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        scale: Float = 1f,
        rtl: Boolean = false,
    ) {
        val targets =
            listOf(
                ChatDepartureTarget("grant", "Reading group", false),
                ChatDepartureTarget("cleanup", "Friends", false),
            )
        val result =
            ChatDepartureBatchResult(
                mapOf(
                    "grant" to ChatDepartureOutcome.FAILED,
                    "cleanup" to ChatDepartureOutcome.FAILED,
                    "done" to ChatDepartureOutcome.COMPLETED,
                    "skip" to ChatDepartureOutcome.SKIPPED,
                ),
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = scale, rtl = rtl) {
                WhiteNoiseAlertDialog(
                    {},
                    confirmButton = { TextButton({}) { Text("Retry") } },
                    dismissButton = { TextButton({}) { Text("Close") } },
                    title = { Text("Leave and delete") },
                    text = {
                        ChatDepartureResultContent(
                            result,
                            targets,
                            mapOf(
                                "grant" to ChatDepartureStage.ADMIN_GRANTED,
                                "cleanup" to ChatDepartureStage.CLEANUP_PENDING,
                            ),
                        )
                    },
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/chat_departure_partial_$name.png")
    }
}
