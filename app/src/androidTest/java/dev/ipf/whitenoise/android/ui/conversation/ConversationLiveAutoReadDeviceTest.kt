package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.ConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.TTS_AUTO_READ_SETTING
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Real-engine check for the live auto-read lane (#4813) on the production ConversationScreen.
 *
 * The chat opens with nothing unread, so only the live lane can speak. Pass the installed engine package as the
 * `ttsEngine` instrumentation argument; without it the case is skipped and proves nothing.
 */
@RunWith(AndroidJUnit4::class)
class ConversationLiveAutoReadDeviceTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Streams speech opened for itself; each closes on Stop without touching the visible chat's stream. */
    private val speechStreams = CopyOnWriteArrayList<InstrumentedTimelineSubscription>()

    /** Arrivals in the latest published window, after the fixture's history. */
    private var published: List<TimelineMessageRecordFfi> = emptyList()

    /** An arrival is read aloud by the real engine after consent, and a reader Stop keeps the next one quiet. */
    @Test
    fun anArrivalInAnOpenReadChatIsSpokenUntilTheReaderStops() {
        checkPlaybackStops { state, _ -> composeRule.runOnUiThread { state.stopSpeaking(byReader = true) } }
    }

    /** Committing a chat choice of Off stops the active queue and prevents speech for the next arrival. */
    @Test
    fun disablingChatAutoReadStopsOwnedSpeechAndKeepsTheNextArrivalQuiet() {
        checkPlaybackStops { state, group -> state.saveChatAutoRead(group, false) }
    }

    /** Starts real speech and runs [stop] while the owned queue is still playing. */
    @Suppress("LongMethod")
    private fun checkPlaybackStops(stop: (WhiteNoiseAppState, String) -> Unit) {
        val engine = InstrumentationRegistry.getArguments().getString("ttsEngine").orEmpty()
        assumeTrue("This case requires an explicitly selected installed speech engine", engine.isNotEmpty())
        val fixture = instrumentedConversationFixture(voiceIndices = emptySet(), idOffset = LIVE_ID_OFFSET)
        val state = fixture.appState
        val group = fixture.controller.group.groupIdHex
        val enginePreferences = state.readAloud.ttsEnginePreferences
        val previousEngine = enginePreferences.selectedEngine()
        val visibleStreams = checkNotNull(state.liveSubscriptionOverrides.conversation)
        state.liveSubscriptionOverrides.conversation =
            ConversationLiveSubscriptions(
                openTimeline = { _, _, _ -> InstrumentedTimelineSubscription(fixture.page()).also(speechStreams::add) },
                openGroupState = visibleStreams.openGroupState,
            )
        try {
            fixture.awaitLoaded()
            enginePreferences.setSelectedEngine(engine)
            state.saveChatAutoRead(group, true)
            composeRule.runOnUiThread {
                state.setAppInForeground(true)
                state.setActiveConversationFromUi(fixture.controller.boundAccountRef, group, dismissOpened = false)
            }
            composeRule.setContent {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = state,
                        chat = fixture.chat,
                        controller = fixture.controller,
                        onBack = {},
                    )
                }
            }
            composeRule.waitForIdle()
            assertTrue("a chat with nothing unread starts no speech", state.ttsController.state.value is TtsState.Idle)

            val first =
                fixture.arrival(fixture.records.size, "A message that arrives while the chat is open. ".repeat(12))
            fixture.publish(first)
            composeRule.waitUntil(timeoutMillis = SPEECH_TIMEOUT_MS) {
                // The real engine asks for consent once per connection; the reader approves it.
                state.ttsPlaybackTrust.pending?.respond(true)
                state.ttsController.state.value is TtsState.Speaking
            }
            assertEquals(
                "only the arrival is queued",
                listOf(first.messageIdHex),
                state.ttsController.queuedMessagesSnapshot().map { it.messageIdHex },
            )

            val speakingSession = state.ttsController.state.value.sessionId
            stop(state, group)
            composeRule.waitUntil(timeoutMillis = SPEECH_TIMEOUT_MS) {
                val playback = state.ttsController.state.value
                // A naturally completed queue still reports its played chunks.
                playback is TtsState.Idle && playback.sessionId == speakingSession && playback.chunkCount == 0
            }
            val second = fixture.arrival(fixture.records.size + 1, "A message after playback stopped.")
            fixture.publish(first, second)
            composeRule.waitUntil(timeoutMillis = SPEECH_TIMEOUT_MS) {
                fixture.controller.timeline.any { it.record.messageIdHex == second.messageIdHex }
            }
            val quietUntil = SystemClock.uptimeMillis() + QUIET_WINDOW_MS
            while (SystemClock.uptimeMillis() < quietUntil) {
                fixture.assertQuiet(speakingSession)
                Thread.sleep(QUIET_POLL_MS)
            }
            composeRule.waitForIdle()
            fixture.assertQuiet(speakingSession)
        } finally {
            composeRule.runOnUiThread { state.stopSpeaking() }
            state.saveChatAutoRead(group, null)
            enginePreferences.setSelectedEngine(previousEngine)
            composeRule.waitForIdle()
            fixture.controller.onCleared()
        }
    }

    /** A start that finished between polls still leaves a newer session id behind. */
    private fun InstrumentedConversationFixture.assertQuiet(stoppedSession: Long) {
        val playback = appState.ttsController.state.value
        assertTrue("a reader Stop keeps the open chat quiet", playback is TtsState.Idle)
        assertEquals("no speech started after the reader Stop", stoppedSession, playback.sessionId)
        assertTrue("nothing is queued after a reader Stop", appState.ttsController.queuedMessagesSnapshot().isEmpty())
    }

    private fun InstrumentedConversationFixture.arrival(
        index: Int,
        text: String,
    ): TimelineMessageRecordFfi = instrumentedTimelineRecord(index, idOffset, plaintext = text, media = null)

    private fun InstrumentedConversationFixture.page(arrivals: List<TimelineMessageRecordFfi> = published) =
        TimelinePageFfi(messages = records + arrivals, hasMoreBefore = false, hasMoreAfter = false)

    private fun InstrumentedConversationFixture.publish(vararg arrivals: TimelineMessageRecordFfi) {
        published = arrivals.toList()
        subscription.emit(page())
        speechStreams.forEach { it.tryEmit(page()) }
    }
}

private const val LIVE_ID_OFFSET = 6_000
private const val SPEECH_TIMEOUT_MS = 20_000L
private const val QUIET_WINDOW_MS = 3_000L
private const val QUIET_POLL_MS = 25L

/** Stores [on] as the active account's own read-aloud choice in chat [group]; null clears it. */
private fun WhiteNoiseAppState.saveChatAutoRead(
    group: String,
    on: Boolean?,
) {
    val chat = SettingScope.Chat(checkNotNull(settingOwner()), group)
    runBlocking { saveSetting(TTS_AUTO_READ_SETTING, chat, on).getOrThrow() }
}
