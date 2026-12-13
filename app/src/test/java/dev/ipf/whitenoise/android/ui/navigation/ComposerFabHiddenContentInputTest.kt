package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceRecordingController
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.chats.ChatsNewMessageFabContent
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A press on hidden composer content settles the morph but never reaches the hidden controls. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w360dp-h640dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerFabHiddenContentInputTest {
    private val scheduler = TestCoroutineScheduler()

    @get:Rule val rule = createComposeRule(effectContext = StandardTestDispatcher(scheduler))

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var previousScale: String? = null
    private var destination by mutableStateOf(ComposerFabEndpoint.NewMessage)
    private var handoff: MeasuredControlHandoff? = null
    private var sent = 0
    private var focused = false

    /** Enables the production motion clock. */
    @Before fun enableMotion() {
        previousScale = Settings.Global.getString(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    /** Restores the device animation scale. */
    @After fun restoreMotion() {
        rule.mainClock.autoAdvance = true
        Settings.Global.putString(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, previousScale)
    }

    /** NCH-008 keeps settling on a press, while the saved draft is not sent by that press. */
    @Test fun pressOnHiddenSendSettlesMorphWithoutSendingSavedDraft() {
        render(draft = "saved draft")
        val send = pressWhileHidden(hasContentDescription(context.getString(R.string.send)))
        assertEquals("The hidden Send slot must not send the saved draft", 0, sent)
        send.performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals("Once visible, the same Send node sends", 1, sent)
    }

    /** A press on the hidden editor neither focuses it nor places a caret. */
    @Test fun pressOnHiddenEditorSettlesMorphWithoutFocusingIt() {
        render(draft = "")
        val editor = pressWhileHidden(hasSetTextAction())
        assertFalse("The hidden editor must not take focus", focused)
        editor.performTouchInput { click(center) }
        rule.waitForIdle()
        assertTrue("Once visible, the same editor takes focus", focused)
    }

    /** A press on the hidden mic settles the morph without asking to record. */
    @Test fun pressOnHiddenMicSettlesMorphWithoutStartingRecording() {
        var recordRequests = 0
        val voice =
            VoiceRecordingController(
                context = context,
                outputDirectory = context.cacheDir,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                onPermissionRequest = {
                    recordRequests++
                    false
                },
                onRecordingComplete = { _, _ -> },
                onError = {},
            )
        render(draft = "", voice = voice)
        val mic = pressWhileHidden(hasTestTag("composer.voice.launcher"))
        assertEquals("The hidden mic must not start a recording", 0, recordRequests)
        assertFalse(voice.isRecording)
        mic.performTouchInput { click(center) }
        rule.waitForIdle()
        // The hold gesture and the accessibility click may each ask; one request proves the mic is live.
        assertTrue("Once visible, the same mic asks to record", recordRequests > 0)
    }

    /**
     * Opens the composer, requires its content to be invisible, presses the node matching [target], and requires
     * that press to settle the morph. Returns the pressed node for the visible follow-up tap.
     */
    private fun pressWhileHidden(target: SemanticsMatcher): SemanticsNodeInteraction {
        rule.runOnIdle {
            destination = ComposerFabEndpoint.Composer
            Snapshot.sendApplyNotifications()
        }
        scheduler.runCurrent()
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
        val motion = checkNotNull(handoff)
        rule.runOnIdle {
            assertTrue(motion.active)
            assertEquals(0f, motion.renderedContentAlpha, 0f)
        }
        val node = rule.onNode(target, useUnmergedTree = true)
        node.assertExists()
        node.performTouchInput { click(center) }
        rule.runOnIdle {
            assertFalse("The press itself settles the morph", motion.active)
            assertEquals(1f, motion.renderedContentAlpha, 0f)
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        return node
    }

    /** Production shell, FAB and composer with [draft] and an optional [voice] recorder. */
    private fun render(
        draft: String,
        voice: VoiceRecordingController? = null,
    ) {
        val state = ChatRowPortFixtures.state(context)
        rule.setContent {
            CompositionLocalProvider(LocalCursorBlinkEnabled provides false) {
                WhiteNoiseTheme(darkTheme = true, amoled = true) {
                    Surface(Modifier.fillMaxSize(), color = Color.Black) {
                        MainShellNoticeLayout(
                            notice = null,
                            dictationController = state.conversationDictation,
                            dictationComposerRoute =
                                ConversationDictationComposerRoute(null, null, null, "hidden-input", true, true),
                            appLockScreenVisible = false,
                            handoffOwner = "hidden-input",
                            handoffDestination = destination,
                        ) {
                            handoff = LocalComposerFabHandoff.current
                            val route =
                                rememberConversationRouteTransition(
                                    if (destination == ComposerFabEndpoint.Composer) "chat" else null,
                                    suppressMotion = false,
                                )
                            ConversationRouteAnimatedContent(route, 1, false, { it ?: "list" }) { chat ->
                                Endpoints(chat != null, draft, voice)
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
    }

    /** Renders the production composer or pen in the same route owners. */
    @Composable
    private fun Endpoints(
        composer: Boolean,
        draft: String,
        voice: VoiceRecordingController?,
    ) {
        Box(Modifier.fillMaxSize()) {
            if (composer) {
                ComposerBar(
                    replyingTo = null,
                    messageTextCopy = MessageTextCopy.Default,
                    onCancelReply = {},
                    onSend = { _, _ -> sent++ },
                    initialDraft = TextFieldValue(draft),
                    voiceRecordingController = voice,
                    onComposerFocusChanged = { focused = it },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 144.dp),
                )
            } else {
                Scaffold(
                    contentWindowInsets = WindowInsets.navigationBars,
                    floatingActionButton = { ChatsNewMessageFabContent(missingRelays = false) {} },
                ) { innerPadding -> Box(Modifier.fillMaxSize().padding(innerPadding)) }
            }
        }
    }
}
