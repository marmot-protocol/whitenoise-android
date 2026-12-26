@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.canBeSeenNow
import dev.ipf.whitenoise.android.audio.onRecoverySeen
import dev.ipf.whitenoise.android.ui.navigation.composerFabContentShown
import kotlinx.coroutines.delay

// Longer than any page transition, and long enough to notice the card.
private const val RECOVERY_SEEN_MILLIS = 1_000L

// A screen reader says the name of the chat first and the card after it.
private const val RECOVERY_HEARD_MILLIS = 10_000L

// After a stall the frame that takes the composer away again can still be waiting.
private const val RECOVERY_SEEN_FRAMES = 2

// Positions can lie between two pixels.
private const val CLIPPING_TOLERANCE_PX = 1f

/** The parts of the card that have to be on screen before it counts as seen. A short window cuts the buttons first. */
internal enum class RecoveryCardPart { Card, Discard, Retry }

/** How much of the card of a waiting recording is on screen. */
@Stable
internal class RecoveryCardSight {
    /** Request a fresh live-region update once the returning window has settled. */
    var announceOnReturn by mutableStateOf(false)

    private val shown = mutableStateMapOf<RecoveryCardPart, Boolean>()

    /** Whether every part of the card is inside the window in full. */
    val whole: Boolean get() = RecoveryCardPart.entries.all { shown[it] == true }

    /** Follows [part] of the card. A part without any size is not placed, so nothing else reports that it is gone. */
    fun follow(part: RecoveryCardPart): Modifier =
        Modifier
            .onSizeChanged { if (it.width == 0 || it.height == 0) shown[part] = false }
            .onGloballyPositioned { shown[part] = it.isWholeInWindow() }

    /** Whether neither the window nor anything around it cuts off a side. */
    private fun LayoutCoordinates.isWholeInWindow(): Boolean {
        val visible = boundsInWindow()
        return visible.width >= size.width - CLIPPING_TOLERANCE_PX &&
            visible.height >= size.height - CLIPPING_TOLERANCE_PX
    }
}

/**
 * Reports the recording of [sessionId] as seen once its card has been drawn in front of the person for long enough. It
 * belongs next to the card it is about: a composer that shows anything else leaves the notice for the next screen.
 *
 * Whatever hides the card ends the look, and the next one starts at zero: another screen, window, sheet or app, a
 * composer that still fades in and a window too short for the card. It takes a moment on purpose, because a page that
 * covers the chat can leave the composer in the composition while it opens, and after a return the composer is there
 * for some frames before that page is. Whoever leaves earlier gets the notice, one too many at worst.
 */
@Composable
internal fun RecoverySeenEffect(
    controller: ConversationDictationController,
    sessionId: Long,
    sight: RecoveryCardSight,
) {
    val context = LocalContext.current
    val accessibilityManager = LocalAccessibilityManager.current
    val drawn by composerFabContentShown()
    val waitingForReturn =
        remember(controller, sessionId) {
            !controller.canBeSeenNow(sessionId)
        }
    val visible = drawn && sight.whole && controller.canBeSeenNow(sessionId)
    // A card already present when the window regains focus produces no new event for TalkBack.
    LaunchedEffect(controller, sessionId, visible, sight) {
        if (waitingForReturn && visible && context.speaksTouchedText()) {
            delay(RECOVERY_SEEN_MILLIS)
            if (controller.canBeSeenNow(sessionId)) sight.announceOnReturn = true
        }
    }
    LaunchedEffect(controller, sessionId, visible, accessibilityManager) {
        if (!visible) return@LaunchedEffect
        val readingTime = {
            val least = if (context.speaksTouchedText()) RECOVERY_HEARD_MILLIS else RECOVERY_SEEN_MILLIS
            accessibilityManager?.calculateRecommendedTimeoutMillis(
                least,
                containsText = true,
                containsControls = true,
            ) ?: least
        }
        // A screen reader that is turned on halfway has said nothing yet, so it gets all of its own time.
        do {
            val needed = readingTime()
            delay(needed)
        } while (readingTime() > needed)
        repeat(RECOVERY_SEEN_FRAMES) { withFrameNanos {} }
        controller.onRecoverySeen(sessionId)
    }
}

/** Whether a screen reader says what is under a finger instead of leaving it to be read. */
private fun Context.speaksTouchedText(): Boolean {
    val accessibility = getSystemService(AccessibilityManager::class.java)
    return accessibility?.isTouchExplorationEnabled == true
}
