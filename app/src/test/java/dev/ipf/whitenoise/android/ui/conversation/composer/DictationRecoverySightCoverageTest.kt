package dev.ipf.whitenoise.android.ui.conversation.composer

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.discardComposerAudio
import dev.ipf.whitenoise.android.audio.requestFreshComposerStart
import dev.ipf.whitenoise.android.audio.retryComposerAudio
import dev.ipf.whitenoise.android.ui.common.ControlMorphSurface
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.design.KeyboardPreservingBottomSheet
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.LocalHardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.navigation.ComposerFabEndpoint
import dev.ipf.whitenoise.android.ui.navigation.ConversationDictationComposerRoute
import dev.ipf.whitenoise.android.ui.navigation.DictationLandingEffect
import dev.ipf.whitenoise.android.ui.navigation.LocalComposerFabHandoff
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Registered gate for the one rule that ends the notice about a waiting recording: the card of exactly this recording
 * was drawn in front of the person for the whole time.
 *
 * Every row is a state the app can be in while a recording waits in the open chat. It says what there is of the card
 * and how often the next chat has to mention the recording. A dictation really fails in the real controller, and the
 * landing, the layout of the composer, the card and the sheet over it are those of the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class DictationRecoverySightCoverageTest : ConversationDictationControllerHarness() {
    @get:Rule
    val composeRule = createComposeRule()

    private var visit: Visit? by mutableStateOf(null)
    private val phases = mutableSetOf<ConversationDictationComposerPhase>()
    private val screenReader get() = shadowOf(context.getSystemService(AccessibilityManager::class.java))

    /** Runs every row and reports all that are wrong together. */
    @Test
    fun onlyAFullLookAtItsOwnCardEndsTheNoticeOfARecording() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { visit?.let { key(it) { it.App() } } }

        val wrong =
            (seenInFull + neverInTheComposition + composedButNotVisible + tooShort).mapNotNull { row ->
                val (card, notices) = outcomeOf(row)
                val expected = "card ${row.card}, notices ${row.notices}"
                "${row.state}: expected $expected, was card $card, notices $notices"
                    .takeIf { card != row.card || notices != row.notices }
            }

        assertEquals("", wrong.joinToString("\n"))
        assertEquals("a phase of the composer without a row", emptySet<Any>(), POSSIBLE_WHILE_WAITING - phases)
    }

    /** The card of the recording was there for the whole time, so nothing has to be said any more. */
    private val seenInFull =
        listOf(
            Row("nothing else happens", Card.Composed, 0) { stay() },
            Row("a dictation records in another chat", Card.Composed, 0) {
                record(OTHER_GROUP)
                stay()
            },
            Row("the phone is turned and keeps the Activity", Card.Composed, 0) {
                glance()
                width = 300.dp
                stay()
            },
            Row("a new Activity, then a full look", Card.Composed, 0) {
                glance()
                activity += 1
                stay()
            },
            Row("the newer card is discarded, then a full look at the older one", Card.Composed, 0) {
                failToTranscribe(GROUP)
                glance()
                controller.discardComposerAudio(controller.composerAccess(ACCOUNT, GROUP))
                stay()
            },
            Row("a screen reader has the time to say it", Card.Composed, 0) {
                screenReader.setTouchExplorationEnabled(true)
                stay(SPOKEN)
            },
        )

    /** The composer shows something else, or is not there at all, while the chat stays open. */
    private val neverInTheComposition =
        listOf(
            Row("a new dictation records in the same chat", Card.Absent, 1) {
                glance()
                record(GROUP)
                stay()
            },
            Row("a new dictation of the same chat is transcribed", Card.Absent, 1) {
                glance()
                record(GROUP)
                controller.paste()
                stay()
            },
            Row("its own Retry runs, and fails in the next chat", Card.Absent, 1) {
                glance()
                retryNewest()
                stay()
                open(OTHER_GROUP)
                exhaustRetries()
            },
            Row("the Retry of a newer recording runs", Card.Absent, 1) {
                failToTranscribe(GROUP)
                glance()
                retryNewest()
                stay()
            },
            Row("only the card of a newer recording is there", Card.Absent, 1) {
                failToTranscribe(GROUP)
                stay()
            },
            Row("the microphone is still closing", Card.Absent, 1, Failure.WithOpenMicrophone) { stay() },
            Row("words that reached no draft have the controls", Card.Absent, 1, Failure.WithUnsavedWords) { stay() },
            Row("nobody can tell whether the audio is there", Card.Absent, 1) {
                platform.callerAudioStateFailure = IllegalStateException("no answer")
                stay()
            },
            Row("the chat takes no messages at the moment", Card.Absent, 1) {
                chatAvailable = false
                stay()
            },
            Row("a voice note records", Card.Absent, 1) {
                voiceNote = true
                stay()
            },
            Row("a search or another page has the place of the composer", Card.Absent, 1) {
                glance()
                composerOnPage = false
                stay()
                composerOnPage = true
                glance()
            },
            Row("App Lock takes the shell away", Card.Absent, 1) {
                glance()
                unlocked = false
                stay()
                unlocked = true
                glance()
            },
        )

    /** The card is in the composition all the time, and still nobody can see it. */
    private val composedButNotVisible =
        listOf(
            Row("another app is in front", Card.Composed, 1) {
                glance()
                moveTo(Lifecycle.State.CREATED)
                stay()
                moveTo(Lifecycle.State.RESUMED)
                glance()
            },
            Row("a window over the app has the focus", Card.Composed, 1) {
                glance()
                focused = false
                stay()
                focused = true
                glance()
            },
            Row("a menu or sheet covers the chat and leaves the focus", Card.Composed, 1) {
                glance()
                sheet = true
                stay()
                sheet = false
                glance()
            },
            Row("the way to another screen has begun", Card.Composed, 1) {
                glance()
                routing = true
                stay()
                routing = false
                glance()
            },
            Row("it is the copy on a page that leaves", Card.Composed, 1) {
                glance()
                leavingPage = true
                stay()
                leavingPage = false
                glance()
            },
            Row("the composer still opens out of New Message", Card.Composed, 1) {
                opening.start()
                stay()
                opening.state.finish()
                glance()
            },
            Row("part of it is outside the window", Card.Composed, 1) {
                above = 40.dp
                stay()
                above = 0.dp
                glance()
            },
            Row("a short window cuts off its buttons", Card.Composed, 1) {
                room = 120.dp
                stay()
                room = Dp.Infinity
                glance()
            },
            Row("a short window has no room for it", Card.Composed, 1) {
                glance()
                room = 0.dp
                stay()
                room = Dp.Infinity
                glance()
            },
        )

    /** The card is in front, but never for as long as it takes to notice or to hear it. */
    private val tooShort =
        listOf(
            Row("the newer card is discarded, then a glance at the older one", Card.Absent, 1) {
                failToTranscribe(GROUP)
                stay()
                controller.discardComposerAudio(controller.composerAccess(ACCOUNT, GROUP))
                glance()
            },
            Row("a new Activity again and again", Card.Composed, 1) {
                repeat(ACTIVITIES) {
                    glance()
                    activity += 1
                }
                stay(GLANCE)
            },
            Row("a screen reader is interrupted", Card.Composed, 1) {
                screenReader.setTouchExplorationEnabled(true)
                stay()
            },
            Row("a screen reader is turned on halfway", Card.Composed, 1) {
                glance()
                screenReader.setTouchExplorationEnabled(true)
                stay()
            },
        )

    /** What there is of the card while the state of a row lasts. */
    private enum class Card { Composed, Absent }

    /** How the dictation of a row fails. */
    private enum class Failure { Plain, WithOpenMicrophone, WithUnsavedWords }

    /**
     * What happens between the [failure] of a dictation and the next chat, where [notices] notices are due. The state
     * lasts for the last [Visit.stay].
     */
    private class Row(
        val state: String,
        val card: Card,
        val notices: Int,
        val failure: Failure = Failure.Plain,
        val happens: Visit.() -> Unit,
    )

    /** Lets a dictation fail in the open chat, plays [row], goes to the next chat and counts what it mentions. */
    private fun outcomeOf(row: Row): Pair<Card?, Int> {
        screenReader.setTouchExplorationEnabled(false)
        val current = Visit(row.failure)
        visit = current
        current.glance()
        current.failToTranscribe(GROUP)
        row.happens(current)
        current.open(OTHER_GROUP)
        return current.card to current.notices
    }

    /** The app with the chat [GROUP] open, and everything that can come between its composer and the person. */
    private inner class Visit(
        private val failure: Failure,
    ) {
        private val openMicrophone = failure == Failure.WithOpenMicrophone
        val platform =
            FakePlatform(deferCaptureCompletion = openMicrophone).apply {
                allowAudioParking = true
                deferCallerAudioFinish = openMicrophone
            }
        var chatAvailable = true
        var notices = 0
        var card: Card? = null
        private val fixture =
            fixture(
                draft = TextFieldValue(""),
                platform = platform,
                targetAvailable = { chatAvailable },
                allowDraftWrite = { failure != Failure.WithUnsavedWords },
                onRecoveryElsewhere = {
                    notices += 1
                    true
                },
            )
        val controller = fixture.controller
        val opening = Opening()
        var activity by mutableIntStateOf(0)
        var unlocked by mutableStateOf(true)
        var composerOnPage by mutableStateOf(true)
        var voiceNote by mutableStateOf(false)
        var focused by mutableStateOf(true)
        var sheet by mutableStateOf(false)
        var routing by mutableStateOf(false)
        var leavingPage by mutableStateOf(false)
        var width by mutableStateOf(Dp.Infinity)
        var room by mutableStateOf(Dp.Infinity)
        var above by mutableStateOf(0.dp)
        private var chat by mutableStateOf(GROUP)
        private val shortcuts = HardwareShortcutRouter()
        private val owner = TestLifecycle()

        init {
            fixture.drafts[ACCOUNT to OTHER_GROUP] = TextFieldValue("")
        }

        /** The Activity, with its window focus and its lifecycle in the hands of the row. */
        @Composable
        fun App() {
            val system = LocalWindowInfo.current
            val window = remember(system) { FocusedWhile(system) { focused } }
            CompositionLocalProvider(
                LocalWindowInfo provides window,
                LocalLifecycleOwner provides owner,
                LocalHardwareShortcutRouter provides shortcuts,
                LocalComposerFabHandoff provides opening.state,
                LocalControlHandoffEndpointCurrent provides !leavingPage,
            ) {
                WhiteNoiseTheme { if (unlocked) key(activity) { Shell() } }
            }
        }

        /** The landing of the shell and the composer of the open chat. */
        @Composable
        private fun Shell() {
            val route =
                ConversationDictationComposerRoute(
                    selectedChatId = chat,
                    selectedGroupIdHex = chat,
                    renderedChatId = chat,
                    renderedAccountRef = ACCOUNT,
                    navigationAccountStable = true,
                    composerVisible = composerOnPage,
                    routing = routing,
                )
            DictationLandingEffect(controller, route)
            if (sheet) KeyboardPreservingBottomSheet("menu", onDismissRequest = {}) { Text("Reply") }
            if (!composerOnPage) return
            ComposerContentLayout(Modifier.offset(y = -above).widthIn(max = width), false, 0.dp, { room }) {
                ComposerDictationRecovery(controller, ACCOUNT, chat, recordingVoice = voiceNote)
                Box(Modifier.size(48.dp))
            }
        }

        /** Records speech for [target] up to the tap that ends it. */
        fun record(target: String) {
            controller.requestFreshComposerStart(ACCOUNT, target, TextFieldValue(""), null)
            fixture.scheduler.advanceBy(PREPARATION)
            platform.pendingCallerAudio = true
            platform.listener.onReady()
        }

        /** Dictates into [target], which leaves a recording there that could not be transcribed. */
        fun failToTranscribe(target: String) {
            record(target)
            if (failure == Failure.WithUnsavedWords) {
                platform.listener.onResult("words")
                fixture.scheduler.runDelay(PREPARATION)
                platform.pendingCallerAudio = true
            }
            controller.paste()
            exhaustRetries()
            assertTrue("the dictation never failed", controller.state is ConversationDictationState.Failed)
        }

        /** Ends the retry budget of the active dictation without a match. */
        fun exhaustRetries() {
            repeat(MAX_ATTEMPTS) {
                if (controller.state is ConversationDictationState.Failed) return
                if (controller.state is ConversationDictationState.Starting) fixture.scheduler.advanceBy(PREPARATION)
                platform.session.callerAudioFinalChunk = true
                platform.listener.onError(ConversationDictationFailure.NoMatch)
            }
        }

        /** Taps Retry on the card that is offered. */
        fun retryNewest() = controller.retryComposerAudio(controller.composerAccess(ACCOUNT, GROUP))

        /** The Activity goes to the background or comes back. */
        fun moveTo(state: Lifecycle.State) {
            owner.lifecycle.currentState = state
        }

        /** Looks for less than a second. */
        fun glance() = look(GLANCE)

        /** Lets the state of the row last for [millis], and notes what is composed of the card meanwhile. */
        fun stay(millis: Long = LONG) {
            look(millis)
            phases += controller.composerAccess(ACCOUNT, GROUP).phase
            phases += controller.captureAccess(ACCOUNT, GROUP).phase
            val cards = composeRule.onAllNodesWithTag(DICTATION_KEPT_RECORDING_TAG).fetchSemanticsNodes()
            val own = controller.composerAccess(ACCOUNT, GROUP).sessionId == FIRST_SESSION
            card = if (cards.isNotEmpty() && own) Card.Composed else Card.Absent
        }

        /** Goes to [target] and stays there until a notice is due. */
        fun open(target: String) {
            chat = target
            look(GLANCE)
        }

        /** Tells Compose what changed and lets [millis] pass on the test clock. */
        private fun look(millis: Long) {
            Snapshot.sendApplyNotifications()
            composeRule.mainClock.advanceTimeBy(millis)
            composeRule.waitForIdle()
        }
    }

    /** The morph of New Message into the composer, held where the content of the composer is still invisible. */
    private class Opening {
        val state =
            MeasuredControlHandoff(ComposerFabEndpoint.NewMessage, morphSurface = true, separateContentFade = true)

        /** Measures the button and leaves for the composer. */
        fun start() {
            val button = ControlMorphSurface(Color.Black, null, radius = 16f, stroke = 1f, decorationAlpha = 1f)
            state.report(ComposerFabEndpoint.NewMessage, this, Rect(0f, 0f, 56f, 56f))
            state.reportSurface(ComposerFabEndpoint.NewMessage, button)
            state.prepare(ComposerFabEndpoint.Composer, allowed = true)
            assertEquals("the content of the composer", 0f, state.renderedContentAlpha)
        }
    }

    /** The real window, whose focus the test decides about. */
    private class FocusedWhile(
        system: WindowInfo,
        private val focused: () -> Boolean,
    ) : WindowInfo by system {
        override val isWindowFocused: Boolean get() = focused()
    }

    /** The lifecycle of an Activity that is in front until a row says otherwise. */
    private class TestLifecycle : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
    }

    private companion object {
        /** The recording a row is about is the first one its controller made. */
        const val FIRST_SESSION = 1L
        const val PREPARATION = 500L

        /** More attempts than the retry budget of one recording allows. */
        const val MAX_ATTEMPTS = 5
        const val ACTIVITIES = 5
        const val GLANCE = 300L
        const val LONG = 3_000L
        const val SPOKEN = 11_000L

        /** Without a recording there is nothing to mention, and the chat of a waiting one is never another chat. */
        val POSSIBLE_WHILE_WAITING =
            ConversationDictationComposerPhase.entries.toSet() -
                setOf(ConversationDictationComposerPhase.Ready, ConversationDictationComposerPhase.OtherConversation)
        val context: Context get() = ApplicationProvider.getApplicationContext()
    }
}
