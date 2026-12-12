package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.DpRect
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackSource
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsSpokenTextSpan
import dev.ipf.whitenoise.android.audio.tts.TtsTextRange
import dev.ipf.whitenoise.android.audio.tts.TtsVisibleTextSpan
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.currentPlaybackConversationDestination
import dev.ipf.whitenoise.android.ui.FeatureChatListTopBar
import dev.ipf.whitenoise.android.ui.chats.ChatListBodyFrame
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.navigation.CONVERSATION_ROUTE_TRANSITION_MILLIS
import dev.ipf.whitenoise.android.ui.navigation.ComposerFabEndpoint
import dev.ipf.whitenoise.android.ui.navigation.ConversationRouteAnimatedContent
import dev.ipf.whitenoise.android.ui.navigation.LocalComposerFabHandoff
import dev.ipf.whitenoise.android.ui.navigation.conversationRouteBodyMotion
import dev.ipf.whitenoise.android.ui.navigation.rememberConversationRouteTransition
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.setFeatureShotSurface
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.util.Locale

/** Real headers, scaffold and player retain their vertical order across the conversation/list round trip. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PlaybackHeaderNavigationScreenshotTest : ShotsComposeV2Test() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val appState = ChatRowPortFixtures.state(context)
    private val chat = ChatRowPortFixtures.item()
    private val controller = ConversationController(appState, chat.group)
    private val conversation = mutableStateOf(true)

    /** Voice starts under the group header and returns under the account picker without moving either header. */
    @Test fun voiceHeaderOrderSurvivesBackAndReopenLight() {
        render()
        val before = headerBounds()
        composeRule.runOnIdle { publishVoice() }
        assertHeaderBeforePlayer(before, "voice-transport")
        capture("voice_conversation_light")
        roundTrip("voice-transport", "voice_chat_list_light")
        composeRule.runOnIdle { VoicePlaybackController.stop() }
        assertEquals(before, headerBounds())
    }

    /** Read-aloud preserves the same order at large RTL text in dark theme, including after Stop. */
    @Test fun speechHeaderOrderSurvivesBackAndReopenLargeRtl() {
        render(dark = true, rtl = true)
        val before = headerBounds()
        startPlayback(speech = true)
        assertHeaderBeforePlayer(before, TTS_TRANSPORT_BODY_TAG)
        capture("speech_conversation_dark_rtl")
        roundTrip(TTS_TRANSPORT_BODY_TAG, "speech_chat_list_dark_rtl")
        composeRule.runOnIdle { appState.stopSpeaking() }
        assertEquals(before, headerBounds())
    }

    /** Released read-aloud keeps the outgoing player and transcript height stable during Back. */
    @Test fun speechBackRetainsOutgoingChromeLargeRtl() = verifyBackChrome(speech = true)

    /** Voice playback follows the same retained-screen transition as released read-aloud. */
    @Test fun voiceBackRetainsOutgoingChromeLight() = verifyBackChrome(speech = false)

    /** A chat-row tap keeps departing read-aloud below its account header until the list is disposed. */
    @Test fun speechChatEntryRetainsOutgoingListChromeLargeRtl() = verifyChatEntryChrome(speech = true)

    /** Voice follows the same list-to-conversation geometry without a transient shell player. */
    @Test fun voiceChatEntryRetainsOutgoingListChromeLight() = verifyChatEntryChrome(speech = false)

    /** Measures both retained route slots around the real row click rather than only settled destinations. */
    private fun verifyChatEntryChrome(speech: Boolean) {
        conversation.value = false
        composeRule.mainClock.autoAdvance = false
        render(dark = speech, rtl = speech, animated = true)
        startPlayback(speech)
        advanceFrameAndIdle()
        val player = bounds("playback.list.player")
        val content = bounds("playback.list.content")
        val header = headerBounds()
        composeRule.onNodeWithText("Recent conversations").performClick()
        assertTrue(conversation.value)
        advanceTransitionMidpoint()
        val exitingPlayer = bounds("playback.list.player")
        val exitingContent = bounds("playback.list.content")
        assertEquals(player.top, exitingPlayer.top)
        assertEquals(player.bottom, exitingPlayer.bottom)
        assertEquals(content.top, exitingContent.top)
        assertTrue(header.bottom <= exitingPlayer.top)
        val enteringPlayer = bounds("playback.conversation.player")
        assertTrue(enteringPlayer.bottom > enteringPlayer.top)
        capture(if (speech) "speech_chat_entry_midpoint_dark_rtl" else "voice_chat_entry_midpoint_light")
        settleRouteTransition()
        composeRule.onNodeWithTag("playback.list.player").assertDoesNotExist()
        composeRule.onNodeWithTag("playback.conversation.player").assertIsDisplayed()
    }

    /** Samples real route animation before settlement, then exercises return through the player body. */
    private fun verifyBackChrome(speech: Boolean) {
        composeRule.mainClock.autoAdvance = false
        render(dark = speech, rtl = speech, animated = true)
        startPlayback(speech)
        advanceFrameAndIdle()
        val player = bounds("playback.conversation.player")
        val content = bounds("playback.conversation.content")
        assertTrue(player.bottom > player.top)
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        advanceTransitionMidpoint()
        val exitingPlayer = bounds("playback.conversation.player")
        val exitingContent = bounds("playback.conversation.content")
        assertEquals(player.top, exitingPlayer.top)
        assertEquals(player.bottom, exitingPlayer.bottom)
        assertEquals(content.top, exitingContent.top)
        capture(if (speech) "speech_back_midpoint_dark_rtl" else "voice_back_midpoint_light")
        settleRouteTransition()
        composeRule.onNodeWithTag("playback.conversation.player").assertDoesNotExist()
        composeRule.onNodeWithTag("playback.list.player").assertIsDisplayed()
        reopenFromPlayer(speech)
        assertTrue(conversation.value)
        composeRule.runOnIdle { }
        advanceFrameAndIdle()
        settleRouteTransition()
        val reopenedPlayer = bounds("playback.conversation.player")
        assertEquals(player.top, reopenedPlayer.top)
        assertEquals(player.bottom, reopenedPlayer.bottom)
    }

    /** Starts the actual speech queue or retained voice flow without codec/network side effects. */
    private fun startPlayback(speech: Boolean) {
        composeRule.runOnIdle {
            if (speech) {
                appState.ttsController.attachEngine(FakeSessionEngine())
                assertTrue(appState.speakAloud(listOf(speechEntry()), Locale.US))
                appState.ttsHistorySession.onConversationSessionStarted(
                    ChatRowPortFixtures.ACCOUNT_REF,
                    chat.group.groupIdHex,
                )
                // Return requires the actual projected message coordinates, not an ad-hoc speech preview.
                assertEquals("message", checkNotNull(appState.currentPlaybackConversationDestination()).messageIdHex)
            } else {
                publishVoice()
            }
        }
    }

    private fun speechEntry(): TtsSpeakableEntry {
        val text = "Read this message."
        return TtsSpeakableEntry(
            senderKey = "peer",
            senderDisplayName = "Maya",
            text = text,
            messageIdHex = "message",
            spokenTextSpans =
                listOf(
                    TtsSpokenTextSpan(TtsTextRange(0, text.length), TtsVisibleTextSpan("body", 0, text.length)),
                ),
            projectionId = "message",
            visibleLeaves = mapOf("body" to text),
        )
    }

    private fun roundTrip(
        playerTag: String,
        listSnapshot: String,
    ) {
        val conversationHeader = headerBounds()
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        val listHeader = headerBounds()
        assertHeaderBeforePlayer(listHeader, playerTag)
        capture(listSnapshot)
        reopenFromPlayer(speech = playerTag != "voice-transport", playerTag = playerTag)
        assertTrue(conversation.value)
        assertEquals(conversationHeader, headerBounds())
        assertHeaderBeforePlayer(conversationHeader, playerTag)
    }

    private fun reopenFromPlayer(
        speech: Boolean,
        playerTag: String = TTS_TRANSPORT_BODY_TAG,
    ) {
        if (speech) {
            composeRule
                .onNodeWithTag(playerTag)
                .assertHasClickAction()
                .performSemanticsAction(SemanticsActions.OnClick) { it() }
        } else {
            composeRule.onNodeWithText("Review group").performClick()
        }
    }

    /** A player must occupy its own region below the stable header and above screen content. */
    private fun assertHeaderBeforePlayer(
        expected: DpRect,
        playerTag: String,
    ) {
        assertEquals(expected, headerBounds())
        val player = bounds(playerTag)
        val content = bounds("playback.content")
        assertTrue(expected.bottom <= player.top)
        assertTrue(player.bottom <= content.top)
    }

    private fun advanceFrameAndIdle() {
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { }
    }

    private fun advanceTransitionMidpoint() {
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(64L)
        composeRule.runOnIdle { }
    }

    private fun settleRouteTransition() {
        composeRule.mainClock.advanceTimeBy(CONVERSATION_ROUTE_TRANSITION_MILLIS.toLong())
        advanceFrameAndIdle()
    }

    private fun bounds(tag: String) = composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    private fun headerBounds() = bounds("playback.header")

    private fun capture(name: String) {
        composeRule.onNodeWithTag("playback.screen").captureRoboImage("src/test/snapshots/playback_header_$name.png")
    }

    private fun render(
        dark: Boolean = false,
        rtl: Boolean = false,
        animated: Boolean = false,
    ) {
        val focus = FocusRequester()
        composeRule.setFeatureShotSurface(
            darkTheme = dark,
            fontScale = if (rtl) 1.5f else 1f,
            rtl = rtl,
            modifier = Modifier.fillMaxSize().testTag("playback.screen"),
            useBackgroundColor = true,
        ) {
            if (animated) {
                val transition =
                    rememberConversationRouteTransition(
                        targetState = if (conversation.value) "conversation" else null,
                        suppressMotion = false,
                    )
                val handoff =
                    rememberMeasuredControlHandoff(
                        owner = "playback",
                        destination =
                            if (conversation.value) ComposerFabEndpoint.Composer else ComposerFabEndpoint.NewMessage,
                        morphSurface = true,
                    )
                CompositionLocalProvider(LocalComposerFabHandoff provides handoff) {
                    ConversationRouteAnimatedContent(
                        transition = transition,
                        routeForwardDirection = if (rtl) -1 else 1,
                        suppressMotion = false,
                        contentKey = { it ?: "chat-list" },
                    ) { destination ->
                        PlaybackScreen(destination != null, focus)
                    }
                }
            } else {
                PlaybackScreen(conversation.value, focus)
            }
        }
    }

    /** Each retained route owns its full scaffold so playback cannot reflow its departing transcript. */
    @Composable
    @Suppress("FunctionNaming")
    private fun PlaybackScreen(
        inConversation: Boolean,
        focus: FocusRequester,
    ) {
        val route = if (inConversation) "conversation" else "list"
        WhiteNoiseScaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                if (inConversation) {
                    ConversationHeaderFrame(
                        header = { Box(Modifier.testTag("playback.header")) { GroupHeader(focus) } },
                        playbackTransport = { Box(Modifier.testTag("playback.$route.player")) { Player() } },
                    )
                } else {
                    Box(Modifier.testTag("playback.header")) { FeatureChatListTopBar(appState, focus) }
                }
            },
        ) { padding ->
            Box(
                Modifier.fillMaxSize().padding(padding).then(
                    if (inConversation) Modifier.conversationRouteBodyMotion() else Modifier,
                ),
            ) {
                if (inConversation) {
                    Box(Modifier.testTag("playback.$route.content")) {
                        Text("Conversation messages", Modifier.testTag("playback.content"))
                    }
                } else {
                    ChatListBodyFrame(
                        ttsTransport = { Box(Modifier.testTag("playback.$route.player")) { Player() } },
                    ) {
                        Box(Modifier.testTag("playback.list.content")) {
                            Text(
                                "Recent conversations",
                                Modifier.testTag("playback.content").clickable { conversation.value = true },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun GroupHeader(focus: FocusRequester) {
        ConversationTopBar(
            selectionMode = false,
            selectedCount = 0,
            onCloseSelection = {},
            searchOpen = false,
            searchQuery = "",
            onSearchQueryChange = {},
            onClearSearch = {},
            onCloseSearch = {},
            onSearchAction = {},
            searchFocusRequester = focus,
            appState = appState,
            controller = controller,
            groupTitleCopy = GroupTitleCopy.Default,
            openedAsDmHint = false,
            openDetailsDescription = "Open group details",
            onOpenDetails = {},
            onBack = { conversation.value = false },
        )
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun Player() = PlaybackTransportBar(appState, onBodyClick = { conversation.value = true })

    /** Seeds only the retained platform-player flow, avoiding codec work in a layout test. */
    @Suppress("UNCHECKED_CAST")
    private fun publishVoice() {
        val field = VoicePlaybackController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        val state = field.get(VoicePlaybackController) as MutableStateFlow<VoicePlaybackController.PlaybackState>
        state.value =
            VoicePlaybackController.PlaybackState(
                key = "voice",
                ready = true,
                isPlaying = true,
                durationMs = 45_000,
                sessionId = 11,
                source =
                    VoicePlaybackSource(
                        ChatRowPortFixtures.ACCOUNT_REF,
                        chat.group.groupIdHex,
                        "message",
                        "Review group",
                    ),
            )
    }

    /** Retires fixture controllers and process-wide voice playback even after a failed assertion. */
    @After fun close() {
        appState.stopSpeaking()
        VoicePlaybackController.stop()
        controller.onCleared()
    }
}
