package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.conversation.composer.COMPOSER_STOP_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerStopAction
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The composer's Send disc turns into Stop while the chat's agent works and nothing is drafted (#4461). The voice
 * launcher shares Send's slot by default, so Stop appears beside it and voice notes stay reachable.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ComposerAgentStopScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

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

    /** Releases the preview recorder. */
    @After
    fun tearDown() {
        voice.release()
    }

    /** Stop names the agent and sends the interrupt when tapped. */
    @Test
    fun stopLight() {
        render(name = "composer_agent_stop_light.png")
        composeRule.onNodeWithTag(COMPOSER_STOP_TAG).assertIsEnabled().performClick()
        assertEquals(1, stops)
    }

    /** The voice launcher keeps its place and Stop sits beside it. */
    @Test
    fun voiceBesideStopLight() {
        render(name = "composer_agent_voice_beside_stop_light.png")
        composeRule
            .onNodeWithContentDescription(context.getString(R.string.voice_message_record))
            .assertIsDisplayed()
        composeRule.onNodeWithTag(COMPOSER_STOP_TAG).assertIsDisplayed()
    }

    @Test fun stopDark() = render(name = "composer_agent_stop_dark.png", dark = true)

    @Test
    fun stopAmoledLargeRtl() {
        render(name = "composer_agent_stop_amoled_large_rtl.png", dark = true, amoled = true, rtl = true)
    }

    /** While the interrupt is pending the disc is disabled and TalkBack hears Stopping. */
    @Test
    fun stoppingLight() {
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

    @Test fun stoppingDark() = render(name = "composer_agent_stopping_dark.png", dark = true, stopping = true)

    /** With text in the box the disc sends as usual. */
    @Test
    fun draftKeepsSend() {
        render(name = null, draft = "and also check the tests")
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
        draft: String = "",
    ) {
        val stop = ComposerStopAction(agentName = "Codex", stopping = stopping, onStop = { stops++ })
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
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
