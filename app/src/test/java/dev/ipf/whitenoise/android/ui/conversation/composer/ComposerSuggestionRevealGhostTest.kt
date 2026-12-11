package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Closing a revealed suggestion palette draws its captured exit ghost through the close duration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w240dp-h200dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComposerSuggestionRevealGhostTest {
    @get:Rule val composeRule = createComposeRule()

    /** Closing an open suggestion reveal renders non-background ghost pixels mid-exit and clears once settled. */
    @Test fun closingSuggestionPaletteDrawsExitGhostMidExitAndClearsWhenSettled() {
        val present = mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.BottomCenter) {
                        ComposerSuggestionReveal(present = present.value, modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.fillMaxWidth().height(96.dp).background(Color.Red))
                        }
                    }
                }
            }
        }
        composeRule.mainClock.advanceTimeBy(320)
        composeRule.waitForIdle()
        val livePixels = composeRule.onRoot().captureToImage().toPixelMap()
        val bg = livePixels[0, 0]
        assertTrue("Open suggestion palette must render non-background pixels", hasForeground(livePixels, bg))

        composeRule.runOnIdle { present.value = false }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeBy(COMPOSER_SUGGESTION_CLOSE_MILLIS / 2L)
        val midExitPixels = composeRule.onRoot().captureToImage().toPixelMap()
        assertTrue("Mid-exit suggestion ghost must remain visible", hasForeground(midExitPixels, bg))

        composeRule.mainClock.advanceTimeBy(COMPOSER_SUGGESTION_CLOSE_MILLIS + 120L)
        composeRule.waitForIdle()
        val settledPixels = composeRule.onRoot().captureToImage().toPixelMap()
        assertFalse("Exit ghost must clear after close duration", hasForeground(settledPixels, bg))
    }

    /** Tapping `/` with keyboard closed defers `/` insertion until the rising keyboard begins moving. */
    @Test fun slashShortcutDefersDraftInsertionUntilImeBeginsRising() {
        val commandState = ComposerAgentCommandState()
        val textState = ComposerTextState(TextFieldValue(""))
        val liveIme = mutableStateOf(0.dp)
        var showCalls = 0
        var shortcut: (() -> Unit)? = null
        val keyboard =
            object : SoftwareKeyboardController {
                override fun show() {
                    showCalls++
                }

                override fun hide() = Unit
            }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                shortcut =
                    rememberComposerCommandsShortcut(
                        state = commandState,
                        textState = textState,
                        focus = FocusRequester(),
                        imePaneHeights = { 0.dp to liveIme.value },
                        keyboardController = keyboard,
                        apply = { textState.valueState.value = it },
                    )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { checkNotNull(shortcut).invoke() }
        composeRule.mainClock.advanceTimeBy(48)
        assertEquals(1, showCalls)
        assertEquals("Draft must wait for rising IME before inserting /", "", textState.valueState.value.text)

        composeRule.runOnIdle { liveIme.value = 16.dp }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("Draft must insert / on the exact frame IME starts rising", "/", textState.valueState.value.text)
    }

    /** Dismissing or closing during the 420ms IME wait cancels the deferred `/` open so `/` is never inserted. */
    @Test fun dismissAndCloseDuringDeferredImeWaitNeverInsertSlashOrOpenPalette() {
        val commandState = ComposerAgentCommandState()
        val textState = ComposerTextState(TextFieldValue(""))
        val liveIme = mutableStateOf(0.dp)
        val eligible = mutableStateOf(true)
        var imePending = false
        var shortcut: (() -> Unit)? = null
        val keyboard =
            object : SoftwareKeyboardController {
                override fun show() = Unit

                override fun hide() = Unit
            }
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides true) {
                shortcut =
                    rememberComposerCommandsShortcut(
                        state = commandState,
                        textState = textState,
                        focus = FocusRequester(),
                        imePaneHeights = { 0.dp to liveIme.value },
                        canOpen = { eligible.value },
                        onImePendingChange = { imePending = it },
                        keyboardController = keyboard,
                        apply = { textState.valueState.value = it },
                    )
            }
        }
        composeRule.mainClock.advanceTimeByFrame()

        // Back / dismiss() during the 420ms wait cancels deferred open; timeout + late IME rise must not insert `/`.
        composeRule.runOnIdle { checkNotNull(shortcut).invoke() }
        composeRule.mainClock.advanceTimeBy(64)
        assertTrue(commandState.pendingOpen)
        composeRule.runOnIdle { assertTrue(commandState.dismiss(textState.valueState.value)) }
        composeRule.mainClock.advanceTimeBy(COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS + 120L)
        composeRule.runOnIdle { liveIme.value = 24.dp }
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("", textState.valueState.value.text)
        assertFalse(commandState.pendingOpen)
        assertFalse(commandState.listOpen)
        assertFalse(imePending)

        // Reset IME and verify close() / eligibility loss also cancels before timeout.
        composeRule.runOnIdle { liveIme.value = 0.dp }
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.runOnIdle { checkNotNull(shortcut).invoke() }
        composeRule.mainClock.advanceTimeBy(64)
        assertTrue(commandState.pendingOpen)
        composeRule.runOnIdle { commandState.close() }
        composeRule.mainClock.advanceTimeBy(COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS + 120L)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("", textState.valueState.value.text)
        assertFalse(commandState.pendingOpen)

        composeRule.runOnIdle { checkNotNull(shortcut).invoke() }
        composeRule.mainClock.advanceTimeBy(64)
        assertTrue(commandState.pendingOpen)
        composeRule.runOnIdle { eligible.value = false }
        composeRule.mainClock.advanceTimeBy(COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS + 120L)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("", textState.valueState.value.text)
        assertFalse(commandState.pendingOpen)
    }

    /** Voice review picks 2-row waveform layout from settled height even while the pill is mid-expansion at 56dp. */
    @Test fun voiceReviewSelectsTwoRowWaveformFromSettledHeightWhileExpanding() {
        val settledHeight = mutableStateOf(240.dp)
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                WhiteNoiseTheme(darkTheme = true, amoled = true, fontScale = 1f) {
                    Box(Modifier.fillMaxWidth().height(56.dp)) {
                        VoiceReviewComposerContent(
                            durationMs = 10_000L,
                            positionMs = 2_000,
                            playing = false,
                            waveform = floatArrayOf(0.2f, 0.6f, 0.9f, 0.4f),
                            onPlay = {},
                            onDiscard = {},
                            onRecordAgain = {},
                            onSend = {},
                            settledAvailableHeight = settledHeight.value,
                        )
                    }
                }
            }
        }
        val expandingWaveforms =
            composeRule.onAllNodesWithTag("conversation.voice.review.waveform", useUnmergedTree = true)
        assertEquals(
            "2-row waveform must be present while pill is 56dp with 240dp settled",
            1,
            expandingWaveforms.fetchSemanticsNodes().size,
        )

        composeRule.runOnIdle { settledHeight.value = 64.dp }
        composeRule.waitForIdle()
        val compactWaveforms =
            composeRule.onAllNodesWithTag("conversation.voice.review.waveform", useUnmergedTree = true)
        assertEquals(
            "1-row compact layout must omit waveform when settled height < 96dp",
            0,
            compactWaveforms.fetchSemanticsNodes().size,
        )
    }

    private fun hasForeground(
        pixels: PixelMap,
        background: Color,
    ): Boolean {
        val cx = pixels.width / 2
        for (y in 0 until pixels.height step 2) {
            if (pixels[cx, y] != background) return true
        }
        return false
    }
}
