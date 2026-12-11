package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.ui.geometry.Rect
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** Verifies TTS follow viewport-recheck gating, route focus deduplication, and dialog body-click routing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationTtsFollowRoutingTest {
    private val viewport = Rect(0f, 100f, 300f, 600f)

    /** Verifies paused off-screen sentences and in-flight follow jumps never trigger viewport rechecks. */
    @Test
    fun shouldRecheckFollowViewportGatesPausedOffscreenAndInFlightJumps() {
        val visible = Rect(0f, 150f, 300f, 220f)
        val clipped = Rect(0f, 560f, 300f, 640f)

        assertFalse(shouldRecheckFollowViewport(null, viewport, isPaused = true, followJumpActive = false))
        assertTrue(shouldRecheckFollowViewport(clipped, viewport, isPaused = true, followJumpActive = false))
        assertFalse(shouldRecheckFollowViewport(visible, viewport, isPaused = true, followJumpActive = false))
        assertFalse(shouldRecheckFollowViewport(clipped, viewport, isPaused = false, followJumpActive = true))
        assertTrue(shouldRecheckFollowViewport(null, viewport, isPaused = false, followJumpActive = false))
    }

    /** Verifies owned auto-read sessions suppress competing FocusMessage scrolls while preserving route focus. */
    @Test
    fun resolveConversationFocusMessageIdSkipsCompetingScrollWhenSessionOwned() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val accountId = "01" + "00".repeat(31)
        val groupId = "04" + "00".repeat(31)
        val otherGroupId = "05" + "00".repeat(31)
        val appState = paintTestAppState(context, "personal", accountId)
        appState.ttsController.attachEngine(FakePaintTtsSpeechEngine())

        assertEquals(
            "route-focus",
            resolveConversationFocusMessageId(appState, null, "route-focus", "personal", groupId),
        )

        val entry = TtsSpeakableEntry("m1", "Alice", "Hello world.")
        assertTrue(appState.speakAloudAutoRead(groupId, listOf(entry), Locale.US))
        val sessionId = appState.ttsController.state.value.sessionId
        assertTrue(appState.ownsTtsAutoReadSession(groupId))

        assertNull(resolveConversationFocusMessageId(appState, sessionId, "route-focus", "personal", groupId))
        assertEquals(
            "route-focus",
            resolveConversationFocusMessageId(appState, null, "route-focus", "personal", otherGroupId),
        )
        assertNull(resolveConversationFocusMessageId(appState, sessionId, "route-focus", "personal", otherGroupId))
    }

    /** Verifies modal transport body taps prefer the reader handler unless voice playback owns transport. */
    @Test
    fun selectPlaybackDialogBodyClickRoutesToReaderUnlessVoiceOwnsTransport() {
        var defaultClicks = 0
        var readerClicks = 0
        val defaultClick: () -> Unit = { defaultClicks++ }
        val readerClick: () -> Unit = { readerClicks++ }

        assertNull(selectPlaybackDialogBodyClick(null, null) { false })
        assertSame(defaultClick, selectPlaybackDialogBodyClick(defaultClick, null) { false })

        var voiceActive = false
        val routed = requireNotNull(selectPlaybackDialogBodyClick(defaultClick, readerClick) { voiceActive })
        routed()
        assertEquals(1, readerClicks)
        assertEquals(0, defaultClicks)

        voiceActive = true
        routed()
        assertEquals(1, readerClicks)
        assertEquals(1, defaultClicks)
    }
}
