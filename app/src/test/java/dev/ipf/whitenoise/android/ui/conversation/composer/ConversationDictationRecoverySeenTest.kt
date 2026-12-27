package dev.ipf.whitenoise.android.ui.conversation.composer

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationKey
import dev.ipf.whitenoise.android.audio.ConversationDictationMode
import dev.ipf.whitenoise.android.audio.ConversationDictationParkedAudio
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.DictationLanding
import dev.ipf.whitenoise.android.audio.ParkedRecovery
import dev.ipf.whitenoise.android.audio.mentionUnseenRecovery
import dev.ipf.whitenoise.android.audio.onShellLanded
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import androidx.compose.ui.platform.AccessibilityManager as ComposeAccessibilityManager

/**
 * How long the card of a waiting recording has to be in front of someone before no notice mentions the recording any
 * more. Every time here is the test's own clock, which stands still unless a test moves it. What can keep the card out
 * of sight is the table of [DictationRecoverySightCoverageTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationDictationRecoverySeenTest : ConversationDictationControllerHarness() {
    @get:Rule
    val composeRule = createComposeRule()

    private val mentioned = mutableListOf<String>()
    private val controller =
        fixture(draft = TextFieldValue(""), onRecoveryElsewhere = { mentioned.add(it.groupIdHex) }).controller
    private var readingTime: ComposeAccessibilityManager? by mutableStateOf(null)

    /** The clock moves only when a test moves it. */
    @Before
    fun holdTheClock() {
        composeRule.mainClock.autoAdvance = false
    }

    /** A look shorter than a second does not count, so the next screen still mentions the recording. */
    @Test
    fun aShortLookKeepsTheNotice() {
        show()
        fail()
        land(ORIGIN)
        look(SHORTLY_BEFORE_A_SECOND)
        land(null)

        assertEquals(listOf(GROUP), mentioned)
    }

    /** A second is enough to notice the card, and nothing about it is said afterwards. */
    @Test
    fun aSecondWithTheCardEndsTheNotice() {
        show()
        fail()
        land(ORIGIN)
        look(SHORTLY_AFTER_A_SECOND)
        land(null)

        assertEquals(emptyList<String>(), mentioned)
    }

    /** The time counts for the card and not for the chat, which can be open long before its dictation fails. */
    @Test
    fun theTimeInTheChatBeforeTheFailureDoesNotCount() {
        show()
        land(ORIGIN)
        look(LONG)
        fail()
        look(SHORTLY_BEFORE_A_SECOND)
        land(null)

        assertEquals(listOf(GROUP), mentioned)
    }

    /** Someone who leaves after a short look and returns gets the whole second again. */
    @Test
    fun twoShortLooksAreNotOneLongOne() {
        show()
        fail()
        repeat(2) {
            land(ORIGIN)
            look(SHORTLY_BEFORE_A_SECOND)
            controller.onShellLanded(null)
            look(FRAME)
        }
        land(null)

        assertEquals(listOf(GROUP), mentioned)
    }

    /** A screen reader says a live region when it hears of a change in it, and the card is one from its first frame. */
    @Test
    fun theCardReportsItselfToAScreenReaderWhenItAppears() {
        val manager = shadowOf(context.getSystemService(AccessibilityManager::class.java))
        manager.setEnabled(true)
        manager.setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        show()
        look(LONG)
        val before = manager.sentAccessibilityEvents.size
        fail()
        look(LONG)

        val liveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        val card = composeRule.onNode(liveRegion).fetchSemanticsNode()
        val changes = manager.sentAccessibilityEvents.drop(before).filter { it.isAbout(card.id) }
        assertTrue("no change of the card was reported", changes.isNotEmpty())
    }

    /** The card can already exist under a covered window. TalkBack needs a change after the return itself. */
    @Test
    fun anUnseenFailureUpdatesTheLiveRegionAfterLandingInItsChat() {
        val manager = shadowOf(context.getSystemService(AccessibilityManager::class.java))
        manager.setEnabled(true)
        manager.setTouchExplorationEnabled(true)
        manager.setEnabledAccessibilityServiceList(listOf(AccessibilityServiceInfo()))
        show()
        fail()
        look(LONG)
        val before = manager.sentAccessibilityEvents.size
        land(ORIGIN)
        look(LONG)
        val liveRegion = SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        val card = composeRule.onNode(liveRegion).fetchSemanticsNode()
        assertTrue(card.config[SemanticsProperties.ContentDescription].single().isNotBlank())
        assertTrue(manager.sentAccessibilityEvents.drop(before).any { it.isAbout(card.id) })
        land(null)
        assertEquals(listOf(GROUP), mentioned)
    }

    /** Whether this event says that the content of the node with [semanticsId] changed. */
    private fun AccessibilityEvent.isAbout(semanticsId: Int): Boolean {
        val source = ReflectionHelpers.callInstanceMethod<Long>(this, "getSourceNodeId") shr VIRTUAL_ID_SHIFT
        return eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && source.toInt() == semanticsId
    }

    /** Someone who set a longer reading time in the system settings gets it here too. */
    @Test
    fun theReadingTimeOfTheSystemSettingsCounts() {
        readingTime = LongerReadingTime
        show()
        fail()
        land(ORIGIN)
        look(LONG)
        land(null)

        assertEquals(listOf(GROUP), mentioned)
    }

    /** Shows the recovery part of the composer of [ORIGIN]. */
    private fun show() {
        composeRule.setContent {
            val system = LocalAccessibilityManager.current
            CompositionLocalProvider(LocalAccessibilityManager provides (readingTime ?: system)) {
                WhiteNoiseTheme { ComposerDictationRecovery(controller, ACCOUNT, GROUP, recordingVoice = false) }
            }
        }
        look(FRAME)
    }

    /** Leaves the recording of a failed dictation in [ORIGIN] and reports it, as the end of a real one does. */
    private fun fail() {
        val mode = ConversationDictationMode.InApp
        val target = ConversationDictationTarget(ACCOUNT, GROUP, TextFieldValue(""), 0L, mode)
        val failed = ConversationDictationState.Failed(SESSION, target, ConversationDictationFailure.NoMatch)
        val recovery = controller.completion.parkDraftRecovery()
        controller.parkedRecoveries.clear()
        controller.parkedRecoveries +=
            ParkedRecovery(failed, SilentAudio, recovery, 0L, controller.recognition.snapshot())
        controller.unseenRecoverySessions += SESSION
        controller.mentionUnseenRecovery()
        look(FRAME)
        composeRule.onNodeWithTag(DICTATION_KEPT_RECORDING_TAG).assertExists()
    }

    /** The shell settles on [chat], or on the chat list. */
    private fun land(chat: ConversationDictationKey?) {
        controller.onShellLanded(DictationLanding(chat))
    }

    /** Tells Compose what changed and lets [millis] pass on the test clock. */
    private fun look(millis: Long) {
        Snapshot.sendApplyNotifications()
        composeRule.mainClock.advanceTimeBy(millis)
        composeRule.waitForIdle()
    }

    /** A recording without any sound. */
    private object SilentAudio : ConversationDictationParkedAudio {
        /** Nothing is retried here. */
        override fun restore(): Boolean = false

        /** Nothing was recorded. */
        override fun discard() = Unit
    }

    /** The system setting that asks apps to leave texts on screen for two minutes. */
    private object LongerReadingTime : ComposeAccessibilityManager {
        /** Two minutes, whatever the app had in mind. */
        override fun calculateRecommendedTimeoutMillis(
            originalTimeoutMillis: Long,
            containsIcons: Boolean,
            containsText: Boolean,
            containsControls: Boolean,
        ): Long = TWO_MINUTES
    }

    private companion object {
        const val SESSION = 7L
        const val FRAME = 32L
        const val SHORTLY_BEFORE_A_SECOND = 900L
        const val SHORTLY_AFTER_A_SECOND = 1_100L
        const val LONG = 5_000L
        const val TWO_MINUTES = 120_000L

        /** The upper half of an accessibility node id is the id that Compose gave the node. */
        const val VIRTUAL_ID_SHIFT = 32
        val ORIGIN = ConversationDictationKey.from(ACCOUNT, GROUP)
        val context: Context get() = ApplicationProvider.getApplicationContext()
    }
}
