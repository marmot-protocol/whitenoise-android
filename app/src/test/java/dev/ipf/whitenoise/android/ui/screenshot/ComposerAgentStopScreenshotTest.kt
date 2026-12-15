package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_STOP_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * The composer's Send disc turns into Stop while the chat's agent works and nothing is drafted (#4461). The voice
 * launcher shares Send's slot by default, so Stop appears beside it and voice notes stay reachable.
 */
@Config(qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ComposerAgentStopScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val voice =
        VoiceRecordingController(
            context = context,
            outputDirectory = context.cacheDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            onPermissionRequest = { true },
            onRecordingComplete = { _, _ -> },
            onError = {},
        )
    private var stops = 0

    @After fun tearDown() {
        voice.release()
    }

    /** Stop names the agent and sends the interrupt when tapped. */
    @Test fun stopLight() {
        render(name = "composer_agent_stop_light.png")
        composeRule.onNodeWithTag(COMPOSER_STOP_TAG).assertIsEnabled().performClick()
        assertEquals(1, stops)
    }

    /** On AMOLED black, right to left, at double font scale, Stop keeps its place. */
    @Test fun stopAmoledLargeRtl() {
        render(name = "composer_agent_stop_amoled_large_rtl.png", dark = true, amoled = true, rtl = true)
    }

    /** The voice launcher keeps its place and Stop sits beside it. */
    @Test fun voiceBesideStopLight() {
        render(name = null)
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.voice_message_record))
            .assertIsDisplayed()
        composeRule.onNodeWithTag(COMPOSER_STOP_TAG).assertIsDisplayed()
    }

    /** While the interrupt is pending the disc is disabled and TalkBack hears Stopping. */
    @Test fun stoppingLight() {
        render(name = "composer_agent_stopping_light.png", stopping = true)
        composeRule
            .onNodeWithTag(COMPOSER_STOP_TAG)
            .assertIsNotEnabled()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    context.getString(R.string.agent_turn_stopping),
                ),
            )
    }

    /** An unanswered Stop explains why the same disc is enabled again and only retries on a tap. */
    @Test fun unansweredStopDark() {
        render(name = "composer_agent_stop_unanswered_dark.png", dark = true, noResponse = true)
        composeRule.onNodeWithText(context.getString(R.string.agent_request_unanswered)).assertIsDisplayed()
        assertEquals(0, stops)
        composeRule.onNodeWithTag(COMPOSER_STOP_TAG).assertIsEnabled().performClick()
        assertEquals(1, stops)
    }

    /** With text in the box the disc sends as usual. */
    @Test fun draftKeepsSend() {
        render(name = null, draft = "and also check the tests", noResponse = true)
        composeRule.onNodeWithText(context.getString(R.string.agent_request_unanswered)).assertDoesNotExist()
        composeRule.onNodeWithTag(COMPOSER_STOP_TAG).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.send)).assertIsDisplayed()
    }

    @Suppress("LongParameterList")
    private fun render(
        name: String?,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        stopping: Boolean = false,
        noResponse: Boolean = false,
        draft: String = "",
    ) {
        val stop = ComposerStopAction(agentName = "Codex", stopping = stopping, noResponse = noResponse) { stops++ }
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                Surface(modifier = Modifier.width(360.dp).testTag(TAG)) {
                    ComposerBar(
                        replyingTo = null,
                        messageTextCopy = MessageTextCopy.Default,
                        onCancelReply = {},
                        onSend = { _, _ -> },
                        initialDraft = TextFieldValue(draft),
                        voiceRecordingController = voice,
                        agentStop = stop,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        if (name == null) return
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.agent_turn_stop_description, "Codex"))
            .assertIsDisplayed()
        composeRule.onNodeWithTag(TAG).captureRoboImage("src/test/snapshots/$name")
    }

    private companion object {
        const val TAG = "composer-agent-stop"
    }
}
