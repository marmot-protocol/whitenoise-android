@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.navigation

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationDraftSnapshot
import dev.ipf.whitenoise.android.audio.ConversationDictationPlatform
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionListener
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.ConversationDictationTimeoutHandle
import dev.ipf.whitenoise.android.core.MessageTextCopy
import dev.ipf.whitenoise.android.ui.chats.ChatListBulkArchiveAction
import dev.ipf.whitenoise.android.ui.chats.ChatListSelectionControls
import dev.ipf.whitenoise.android.ui.chats.ChatsNewMessageFabContent
import dev.ipf.whitenoise.android.ui.common.MeasuredControlHandoff
import dev.ipf.whitenoise.android.ui.conversation.composer.APP_DICTATION_CONTROL_TAG
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerBar
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import dev.ipf.whitenoise.android.waitUntil
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import dev.ipf.whitenoise.android.audio.ConversationDictationRecognitionSession as RecognitionSession

/** Production shell motion and measured obstacles, with an in-memory draft and scripted speech events. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ShellControlMotionDeviceTest {
    @get:Rule
    val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)

    private val draft = TextFieldValue("Fixture unsent draft")
    private val platform = FakePlatform()
    private val controller =
        ConversationDictationController(
            platform = platform,
            readDraft = { _, _ -> ConversationDictationDraftSnapshot(draft, 0L) },
            writeDraft = { _, _, _, _ -> error("No dictation commit requested") },
            providerDisclosureAccepted = { true },
            markProviderDisclosureAccepted = {},
            scheduleTimeout = { _, _ -> ConversationDictationTimeoutHandle {} },
        )
    private var destination by mutableStateOf<ComposerFabEndpoint?>(ComposerFabEndpoint.Composer)
    private var locked by mutableStateOf(false)
    private var selection by mutableStateOf(false)
    private val measured = CountDownLatch(1)
    private lateinit var handoff: MeasuredControlHandoff
    private lateinit var anchor: FloatingDictationAnchor
    private var owner = ConversationDictationControlOwner.Hidden

    /** Release the fake capture even if a recording assertion failed. */
    @After
    fun release() {
        scenario.scenario.onActivity { controller.cancel() }
    }

    /** Reverse a live transition, complete a round trip, then invalidate both endpoints with the lock. */
    @Test
    fun measuredComposerFabReversalRoundTripAndLock() {
        val scene = SettingsRecording(scenario) { Content() }
        val text = By.textContains(draft.text)
        val fab = By.desc(scene.string(R.string.new_message))
        scene.hold(text)
        scenario.scenario.traceMotionFrames("composer_fab") { mark ->
            mark("leave")
            scenario.scenario.onActivity { destination = ComposerFabEndpoint.NewMessage }
            assertTrue(measured.await(4, TimeUnit.SECONDS))
            SystemClock.sleep(65)
            mark("reverse")
            scenario.scenario.onActivity { destination = ComposerFabEndpoint.Composer }
            scene.hold(text)
            mark("chats")
            scenario.scenario.onActivity { destination = ComposerFabEndpoint.NewMessage }
            scene.hold(fab)
            scene.absent(text)
            scene.absent(By.clazz("android.widget.EditText"))
            mark("activate")
            scene.tap(fab)
            scene.hold(text)
            mark("lock")
            scenario.scenario.onActivity { locked = true }
            scene.absent(text)
            scene.absent(By.clazz("android.widget.EditText"))
            awaitOnMain { handoff.renderedBounds == null }
            scenario.scenario.onActivity { assertNull(handoff.renderedBounds) }
        }
    }

    /** Grant synthetic permission, cross the real composer/FAB boundary, drop a footer and cancel. */
    @Test
    fun listeningLeavesAndReentersThenSettlesAfterFooterRemoval() {
        val scene = SettingsRecording(scenario) { Content() }
        val capsule = By.res(APP_DICTATION_CONTROL_TAG)
        val fab = By.desc(scene.string(R.string.new_message))
        val field = By.textContains(draft.text)
        scene.hold(field)
        scenario.scenario.traceMotionFrames("dictation_route") { mark ->
            mark("request")
            scenario.scenario.onActivity {
                assertTrue(controller.requestStart(ACCOUNT, GROUP, draft))
                assertTrue(controller.state is ConversationDictationState.PermissionRequired)
            }
            scene.hold(By.res("composer-dictation-shell-control"))
            mark("grant")
            scenario.scenario.onActivity {
                assertEquals(ConversationDictationControlOwner.Composer, owner)
                platform.granted = true
                controller.onPermissionResult(true)
                platform.listener.onReady()
            }
            scene.hold(capsule)
            lateinit var capture: ConversationDictationState
            mark("leave")
            scenario.scenario.onActivity {
                capture = controller.state
                assertTrue(capture is ConversationDictationState.Listening)
                assertEquals(ConversationDictationControlOwner.Persistent, owner)
                destination = ComposerFabEndpoint.NewMessage
            }
            scene.hold(fab)
            scene.find(capsule)
            mark("return")
            scene.tap(fab)
            scene.hold(field)
            scene.find(capsule)
            mark("selection")
            scenario.scenario.onActivity {
                assertSame(capture, controller.state)
                assertEquals(ConversationDictationControlOwner.Persistent, owner)
                destination = null
                selection = true
            }
            scene.hold(By.res("chats.selectionControls"))
            mark("footer_removed")
            removeFooter(scene)
            scenario.scenario.onActivity { assertSame(capture, controller.state) }
            mark("cancel")
            scene.tap(By.desc(scene.string(R.string.cancel)))
            scene.absent(capsule)
            awaitOnMain { controller.state === ConversationDictationState.Idle }
            scenario.scenario.onActivity { assertSame(ConversationDictationState.Idle, controller.state) }
        }
    }

    /** A fresh session with no visible composer grows from the corner and holds a frozen frame on cancel. */
    @Test
    fun freshFloatingSessionGrowsAndShrinksAboveChats() {
        destination = ComposerFabEndpoint.NewMessage
        platform.granted = true
        val scene = SettingsRecording(scenario) { Content() }
        val fab = By.desc(scene.string(R.string.new_message))
        val capsule = By.res(APP_DICTATION_CONTROL_TAG)
        scene.hold(fab)
        scene.absent(capsule)
        scenario.scenario.traceMotionFrames("floating_entry") { mark ->
            mark("start")
            scenario.scenario.onActivity {
                assertEquals(ConversationDictationControlOwner.Hidden, owner)
                assertTrue(controller.requestStart(ACCOUNT, GROUP, draft))
                platform.listener.onReady()
            }
            scene.hold(capsule)
            assertTrue(scene.find(capsule).visibleBounds.bottom <= scene.find(fab).visibleBounds.top)
            mark("cancel")
            scene.tap(By.desc(scene.string(R.string.cancel)))
            scene.absent(capsule)
            scene.hold(fab)
            scenario.scenario.onActivity {
                assertSame(ConversationDictationState.Idle, controller.state)
                assertEquals(ConversationDictationControlOwner.Hidden, owner)
            }
        }
    }

    /** Polls [condition] on the main thread. Elapsed time alone does not show that the state settled. */
    private fun awaitOnMain(condition: () -> Boolean) {
        waitUntil(SETTLE_TIMEOUT_MS) {
            var held = false
            scenario.scenario.onActivity { held = condition() }
            held
        }
    }

    private fun removeFooter(scene: SettingsRecording) {
        val capsule = By.res(APP_DICTATION_CONTROL_TAG)
        val before = scene.find(capsule).visibleBounds
        assertTrue(before.bottom <= scene.find(By.res("chats.selectionControls")).visibleBounds.top)
        var obstacle = 0
        var route = 0
        scenario.scenario.onActivity {
            obstacle = anchor.obstacleGeneration
            route = anchor.routeChromeGeneration
            selection = false
        }
        scene.absent(By.res("chats.selectionControls"))
        scene.hold(capsule)
        assertTrue(scene.find(capsule).visibleBounds.top > before.top)
        scenario.scenario.onActivity {
            assertTrue(anchor.obstacleGeneration > obstacle)
            assertEquals(route, anchor.routeChromeGeneration)
            assertNull(anchor.scrollingCapsule)
        }
    }

    @Composable
    private fun Content() {
        val group = GROUP.takeIf { destination == ComposerFabEndpoint.Composer && !locked }
        MainShellNoticeLayout(
            notice = null,
            dictationController = controller,
            dictationComposerRoute =
                ConversationDictationComposerRoute(group, group, group, ACCOUNT, true, group != null),
            appLockScreenVisible = locked,
            handoffOwner = ACCOUNT,
            handoffDestination = destination,
        ) { current ->
            val motion = checkNotNull(LocalComposerFabHandoff.current)
            val obstacles = checkNotNull(LocalFloatingDictationAnchor.current)
            SideEffect {
                owner = current
                handoff = motion
                anchor = obstacles
            }
            LaunchedEffect(motion) {
                snapshotFlow { motion.renderedBounds }.first { it != null }
                measured.countDown()
            }
            Box(Modifier.fillMaxSize()) {
                if (!locked) {
                    if (selection) {
                        Box(Modifier.align(Alignment.BottomCenter)) { SelectionFooter() }
                    } else if (destination == ComposerFabEndpoint.Composer) {
                        ComposerBar(
                            replyingTo = null,
                            messageTextCopy = MessageTextCopy.Default,
                            onCancelReply = {},
                            onSend = { _, _ -> error("Never send") },
                            initialDraft = draft,
                            dictationController = controller,
                            dictationAccountRef = ACCOUNT,
                            dictationGroupIdHex = GROUP,
                            dictationControlsVisible = current == ConversationDictationControlOwner.Composer,
                            dictationOriginVisible = true,
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    } else if (destination == ComposerFabEndpoint.NewMessage) {
                        Box(Modifier.align(Alignment.BottomEnd).padding(16.dp)) {
                            ChatsNewMessageFabContent(false) { destination = ComposerFabEndpoint.Composer }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SelectionFooter() {
        ChatListSelectionControls(
            count = 3,
            archiveAction = ChatListBulkArchiveAction.Archive,
            actionsEnabled = true,
            allVisibleSelected = false,
            showMarkRead = true,
            showMarkUnread = false,
            showMute = true,
            showPin = true,
            showMovePinnedUp = false,
            showMovePinnedDown = false,
            onArchive = {},
            onDelete = {},
            onAddToFolder = {},
            onMarkRead = {},
            onMarkUnread = {},
            onSetMuted = {},
            onSetPinned = {},
            onMovePinned = {},
            onSelectAll = {},
            onDeselectAll = {},
            deleteLabel = "Delete selected fixtures",
        )
    }

    /** The recognizer supplies only scripted permission and readiness events. */
    private class FakePlatform : ConversationDictationPlatform {
        lateinit var listener: ConversationDictationRecognitionListener
        var granted = false

        override fun hasRecordAudioPermission() = granted

        override fun recognitionAvailable() = true

        override fun createSession(listener: ConversationDictationRecognitionListener): RecognitionSession {
            this.listener = listener
            return object : RecognitionSession {
                override fun start() = Unit

                override fun stop() = Unit

                override fun cancel() = Unit

                override fun destroy() = Unit
            }
        }
    }

    private companion object {
        const val ACCOUNT = "fixture"
        const val GROUP = "fixture-origin"
        const val SETTLE_TIMEOUT_MS = 5_000L
    }
}
