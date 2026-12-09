package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.audio.ConversationDictationActivity
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Chat rows show which conversation is listening and which is turning speech into text. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ChatRowDictationScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun dictationLight() = capture("chat_row_dictation_light")

    @Test fun dictationAmoled() = capture("chat_row_dictation_amoled", dark = true, amoled = true)

    @Test fun dictationLargeRtl() = capture("chat_row_dictation_large_rtl", dark = true, largeRtl = true)

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
    ) {
        val state = ChatRowPortFixtures.state(context)
        val base = ChatRowPortFixtures.item(unread = true)
        val rows =
            listOf(
                base to ConversationDictationActivity.Listening,
                base.copy(group = base.group.copy(groupIdHex = "b".repeat(64))) to
                    ConversationDictationActivity.Transcribing,
                base.copy(group = base.group.copy(groupIdHex = "c".repeat(64))) to null,
            )
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    Column {
                        rows.forEach { (row, activity) ->
                            ChatRow(
                                item = row,
                                appState = state,
                                onClick = {},
                                onOpenProfile = {},
                                dictationActivity = activity,
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("chat.row.dictation.listening", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("chat.row.dictation.transcribing", useUnmergedTree = true).assertExists()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
