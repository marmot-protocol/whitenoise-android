package dev.ipf.whitenoise.android.ui.conversation.messages

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ConversationActionFixtures
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.QUICK_REACTION_SETTING
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingForChat
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real bubble, including pointer hit testing and the controller's native reaction target. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h240dp-mdpi")
class DoubleTapReactionTest : MessageBubbleTextGestureFixture() {
    /** Reusing a row must discard the first tap when the gesture owner changes. */
    @Test
    fun tapsAcrossOwnersDoNotReact() {
        val owner = mutableStateOf("first")
        val taps = mutableListOf<String>()
        composeRule.setContent {
            Box(
                Modifier
                    .size(80.dp)
                    .testTag("target")
                    .observeMessageTextDoubleTap(
                        enabled = true,
                        allowConsumedTapAt = { false },
                        onPointerDown = {},
                        onPointerFinished = {},
                        onDoubleTap = { taps += owner.value },
                        owner = owner.value,
                    ),
            )
        }
        val row = composeRule.onNodeWithTag("target")
        row.performTouchInput { click() }
        composeRule.runOnIdle { owner.value = "second" }
        composeRule.waitForIdle()
        row.performTouchInput {
            advanceEventTime(80)
            click()
        }
        composeRule.runOnIdle { assertEquals(emptyList<String>(), taps) }
        row.performTouchInput {
            advanceEventTime(80)
            click()
        }
        composeRule.runOnIdle { assertEquals(listOf("second"), taps) }
    }

    /** A read-only bubble, text selection and a link must all keep their existing gestures. */
    @Test
    fun receivedTextDoesNotReactWhileReadOnlySelectingOrOpeningALink() {
        val calls = CopyOnWriteArrayList<String>()
        val native =
            ConversationActionFixtures.native { name, _ ->
                if (name == "reactToMessage" || name == "unreactFromMessageMatching") {
                    calls.add(name)
                    ConversationActionFixtures.summary()
                } else {
                    error("Unexpected native call: $name")
                }
            }
        val state = ConversationActionFixtures.appState(native, activeAccountRef = TARGET_REF)
        val controller = runBlocking { ConversationActionFixtures.controller(state) }
        val original = timelineMessageWithAutolink()
        val item = original.copy(record = original.record.copy(groupIdHex = ConversationActionFixtures.GROUP_ID))
        val readOnly = mutableStateOf(true)
        val selecting = mutableStateOf(false)
        try {
            state.swipePreferences.setDoubleTapReaction("😂")
            controller.timelineItemsById[item.id] = item
            controller.timeline = listOf(item)
            composeRule.setContent {
                WhiteNoiseTheme {
                    Box(Modifier.fillMaxWidth().testTag(MESSAGE_HOST_TAG)) {
                        messageBubbleHost(
                            item = item,
                            controller = controller,
                            appState = state,
                            textSelectionMode = selecting.value,
                            onTextSelectionModeChange = { selecting.value = it },
                            readOnly = readOnly.value,
                        )
                    }
                }
            }
            doubleTapOnMessageText("First sentence")
            composeRule.runOnIdle {
                selecting.value = true
                readOnly.value = false
            }
            doubleTapOnMessageText("First sentence")
            composeRule.runOnIdle { selecting.value = false }
            doubleTapOnMessageText("https://example.com")
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            composeRule.waitForIdle()
            assertTrue(controller.reactions[item.record.messageIdHex].isNullOrEmpty())
            assertTrue(calls.isEmpty())
        } finally {
            state.swipePreferences.setDoubleTapReaction(null)
            controller.onCleared()
        }
    }

    /** The device shortcut toggles one reaction on the live message even when the chat list omits that emoji. */
    @Test
    fun doubleTapAddsThenRemovesTheDeviceReactionWithAChatOverride() {
        val calls = CopyOnWriteArrayList<List<Any?>>()
        val native =
            ConversationActionFixtures.native { name, args ->
                when (name) {
                    "reactToMessage", "unreactFromMessageMatching" -> {
                        calls.add(listOf(name) + args.take(4))
                        ConversationActionFixtures.summary()
                    }
                    else -> error("Unexpected native call: $name")
                }
            }
        val state = ConversationActionFixtures.appState(native, activeAccountRef = TARGET_REF)
        val controller = runBlocking { ConversationActionFixtures.controller(state) }
        val original = timelineMessage("Received text")
        val group = ConversationActionFixtures.GROUP_ID
        val item = original.copy(record = original.record.copy(groupIdHex = group))
        val chatReactions = listOf("❤️", "👍", "👎", "🎉", "😮", "😢")
        try {
            runBlocking {
                val chatScope = SettingScope.Chat(requireNotNull(state.settingOwner(TARGET_REF)), group)
                state.saveSetting(QUICK_REACTION_SETTING, chatScope, chatReactions).getOrThrow()
            }
            assertEquals(chatReactions, state.settingForChat(QUICK_REACTION_SETTING, group, TARGET_REF).value)
            state.swipePreferences.setDoubleTapReaction("😂")
            controller.timelineItemsById[item.id] = item
            controller.timeline = listOf(item)
            renderSingleBubble(item, controller, state)
            assertTrue(controller.ownsRetainedForegroundPresentation)
            assertEquals(item, controller.currentActionTimelineItem(item.record.messageIdHex))
            repeat(2) { index ->
                doubleTapOnMessageText("Received text")
                composeRule.waitUntil(timeoutMillis = 10_000) {
                    // Advance the main looper through the reaction controller's intent settling delay.
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                    calls.size > index
                }
                composeRule.waitForIdle()
            }
            val target = listOf(TARGET_REF, group, item.record.messageIdHex, "😂")
            val expected = listOf(listOf("reactToMessage") + target, listOf("unreactFromMessageMatching") + target)
            assertEquals(expected, calls.toList())
        } finally {
            state.swipePreferences.setDoubleTapReaction(null)
            controller.onCleared()
        }
    }

    /** A double-tap queued behind a menu removal must still resolve the row in the live timeline. */
    @Test
    fun queuedDoubleTapCannotRestoreAReactionAfterEviction() {
        val calls = CopyOnWriteArrayList<String>()
        val releaseRemoval = CountDownLatch(1)
        val native =
            ConversationActionFixtures.native { name, _ ->
                check(name == "reactToMessage" || name == "unreactFromMessageMatching")
                calls.add(name)
                if (name == "unreactFromMessageMatching") check(releaseRemoval.await(15, TimeUnit.SECONDS))
                ConversationActionFixtures.summary()
            }
        val state = ConversationActionFixtures.appState(native, activeAccountRef = TARGET_REF)
        val controller = runBlocking { ConversationActionFixtures.controller(state) }
        val original = timelineMessage("Sliding row")
        val item = original.copy(record = original.record.copy(groupIdHex = ConversationActionFixtures.GROUP_ID))
        val target = item.record.messageIdHex
        val main = shadowOf(Looper.getMainLooper())
        try {
            state.swipePreferences.setDoubleTapReaction("😂")
            controller.timelineItemsById[item.id] = item
            controller.timeline = listOf(item)
            renderSingleBubble(item, controller, state)
            runBlocking {
                controller.toggleReaction("😂", item.record)
                val menu = launch(Dispatchers.Main.immediate) { controller.toggleReaction("😂", item.record) }
                try {
                    composeRule.waitUntil(timeoutMillis = 10_000) {
                        main.idleFor(Duration.ofMillis(10))
                        "unreactFromMessageMatching" in calls
                    }
                    assertTrue(controller.reactions[target].isNullOrEmpty())
                    doubleTapOnMessageText("Sliding row")
                    main.idleFor(Duration.ofSeconds(1))
                    assertTrue(controller.reactions[target].orEmpty().isNotEmpty())
                    controller.timelineItemsById.remove(item.id)
                    controller.timeline = emptyList()
                } finally {
                    releaseRemoval.countDown()
                }
                composeRule.waitUntil(timeoutMillis = 10_000) {
                    main.idleFor(Duration.ofMillis(10))
                    menu.isCompleted
                }
            }
            assertEquals(listOf("reactToMessage", "unreactFromMessageMatching"), calls.toList())
            assertTrue(controller.reactions[target].isNullOrEmpty())
        } finally {
            state.swipePreferences.setDoubleTapReaction(null)
            controller.onCleared()
        }
    }

    /** The optimistic chip disappears without a native call when a queued reaction loses its target. */
    @Test
    fun deletionWhileWaitingForGroupCommitCancelsTheReaction() =
        assertQueuedReactionCancelled { controller, target -> controller.deletedMessageIds = setOf(target) }

    /** A group can become read-only before the bubble has recomposed. */
    @Test
    fun disbandingWhileWaitingForGroupCommitCancelsTheReaction() =
        assertQueuedReactionCancelled { controller, _ -> controller.group = controller.group.copy(disbanding = true) }

    /** Hold the real publish lock until the optimistic chip appears, then invalidate the pending gesture. */
    private fun assertQueuedReactionCancelled(invalidate: (ConversationController, String) -> Unit) {
        val calls = CopyOnWriteArrayList<String>()
        val native =
            ConversationActionFixtures.native { name, _ ->
                if (name == "reactToMessage" || name == "unreactFromMessageMatching") {
                    calls.add(name)
                    ConversationActionFixtures.summary()
                } else {
                    error("Unexpected native call: $name")
                }
            }
        val state = ConversationActionFixtures.appState(native, activeAccountRef = TARGET_REF)
        val controller = runBlocking { ConversationActionFixtures.controller(state) }
        val original = timelineMessage("Queued reaction")
        val group = ConversationActionFixtures.GROUP_ID
        val item = original.copy(record = original.record.copy(groupIdHex = group))
        val target = item.record.messageIdHex
        val main = shadowOf(Looper.getMainLooper())
        try {
            state.swipePreferences.setDoubleTapReaction("😂")
            controller.timelineItemsById[item.id] = item
            controller.timeline = listOf(item)
            renderSingleBubble(item, controller, state)
            runBlocking {
                state.withGroupCommitLock(TARGET_REF, group) {
                    doubleTapOnMessageText("Queued reaction")
                    main.idleFor(Duration.ofSeconds(1))
                    assertTrue(controller.reactions[target].orEmpty().isNotEmpty())
                    invalidate(controller, target)
                }
            }
            composeRule.waitUntil(timeoutMillis = 10_000) {
                main.idleFor(Duration.ofMillis(10))
                controller.reactions[target].isNullOrEmpty() || calls.isNotEmpty()
            }
            assertTrue(controller.reactions[target].isNullOrEmpty())
            assertEquals(emptyList<String>(), calls.toList())
        } finally {
            state.swipePreferences.setDoubleTapReaction(null)
            controller.onCleared()
        }
    }
}
