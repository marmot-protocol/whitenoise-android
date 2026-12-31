package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.rightClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.common.ObscuredTouchGuard
import dev.ipf.whitenoise.android.ui.common.ProtectDialogInput
import dev.ipf.whitenoise.android.ui.conversation.messages.FOCUSED_OVERLAY_FRAME_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.FORWARD_CHAT_PICKER_SCREEN_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.MESSAGE_ACTION_MENU_TEST_TAG
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleRowTestTag
import dev.ipf.whitenoise.android.ui.keyboard.HardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.LocalHardwareShortcutRouter
import dev.ipf.whitenoise.android.ui.keyboard.installHardwareShortcuts
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Exercises Android input across the real conversation's separate action-popup windows. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ConversationDragSelectionPopupAndroidTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    /** Selection must be visible before UP, after actions were committed while the same finger stayed down. */
    @Test
    fun heldPointerCrossesTheActionPopupAndSelectsAnAdjacentMessage() {
        assertHeldSelection(
            records = (1..4).map { timelineRecord(it.toString().repeat(64), it.toULong(), "message-$it") },
            scenario = "received-short",
        )
    }

    /** Matches the overflowing sent-row conversation on which the Pixel's continued hold was cancelled. */
    @Test
    fun heldPointerSelectsOwnRowsInAnOverflowingConversation() {
        assertHeldSelection(ownRows(hydrated = false), scenario = "sent-overflow")
    }

    /** Exercises the same overflow handoff through the paragraph renderer used by native-hydrated messages. */
    @Test
    fun hydratedOwnRowsKeepSelectionDuringHeldPopupHandoff() {
        assertHeldSelection(ownRows(hydrated = true), scenario = "hydrated-sent-overflow")
    }

    /** A secondary mouse click opens the real window for the clicked message. */
    @Test
    fun rightClickOpensActionsForTheClickedMessage() =
        withMouseActionConversation { target ->
            val targetText = composeRule.onNodeWithText("Second message", useUnmergedTree = true)
            targetText.assertIsDisplayed().performMouseInput { click() }
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
            targetText.performMouseInput { rightClick() }
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
            val inOverlay = hasAnyAncestor(hasTestTag(FOCUSED_OVERLAY_FRAME_TEST_TAG))
            composeRule
                .onNode(inOverlay and hasContentDescription("Second message", substring = true))
                .assertIsDisplayed()
            composeRule
                .onNode(inOverlay and hasContentDescription("First message", substring = true))
                .assertDoesNotExist()
            saveScreenshot("secondary-click-message-actions")
            assertSecondaryClickDismissesTextSelectionBeforeOpeningAnotherMenu(target.messageIdHex)
        }

    /** Android reports an inserted primary press through generic motion even when the pointer stays still. */
    @Test
    fun stationaryMouseChordDoesNotOpenMessageActions() = assertStationaryMouseChord(protectedWindow = false)

    /** A conversation mounted beside protected settings still observes the native chord. */
    @Test
    fun stationaryMouseChordUnderInputProtectionDoesNotOpenMessageActions() {
        assertStationaryMouseChord(protectedWindow = true)
    }

    /** Rejects both mouse-button orders and a wheel chord while preserving standalone inputs. */
    private fun assertStationaryMouseChord(protectedWindow: Boolean) =
        withMouseActionConversation(protectedWindow = protectedWindow) {
            val target = composeRule.onNodeWithText("Second message", useUnmergedTree = true).assertIsDisplayed()
            val point = target.fetchSemanticsNode().boundsInWindow.center
            val mouse = StationaryMousePress(composeRule.activity.window, point)
            val menu = composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG)
            val primary = MotionEvent.BUTTON_PRIMARY
            val secondary = MotionEvent.BUTTON_SECONDARY
            val wheel = MotionEvent.BUTTON_TERTIARY
            val pastHoldThreshold = ViewConfiguration.getLongPressTimeout() + 100L
            for ((first, second) in listOf(primary to secondary, secondary to primary, secondary to wheel)) {
                composeRule.runOnUiThread {
                    mouse.press(first)
                    mouse.press(second)
                }
                try {
                    composeRule.mainClock.advanceTimeBy(pastHoldThreshold)
                    menu.assertDoesNotExist()
                } finally {
                    composeRule.runOnUiThread {
                        mouse.release(first)
                        mouse.release(second)
                    }
                }
                menu.assertDoesNotExist()
            }
            composeRule.runOnUiThread { mouse.press(primary) }
            composeRule.mainClock.advanceTimeBy(pastHoldThreshold)
            menu.assertIsDisplayed()
            composeRule.runOnUiThread { mouse.release(primary) }
            val label = composeRule.activity.getString(R.string.close)
            val close = menu.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
            composeRule.runOnIdle { assertTrue(close.action()) }
            menu.assertDoesNotExist()
            composeRule.runOnUiThread {
                mouse.press(secondary)
                mouse.release(secondary)
            }
            menu.assertIsDisplayed()
        }

    /** Hosts a loaded conversation behind the same window input callback as the app's Activity. */
    private fun withMouseActionConversation(
        protectedWindow: Boolean = false,
        check: (TimelineMessageRecordFfi) -> Unit,
    ) {
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val previous = timelineRecord("7".repeat(64), 1uL, "First message")
        val target = timelineRecord("8".repeat(64), 2uL, "Second message")
        val page = timelinePage(previous, target)
        val scripted =
            ScriptedConversationLiveSubscriptions(listOf(ScriptedConversationTimelineSubscription(page)), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = members,
                startOnConstruction = false,
            )
        val window = composeRule.activity.window
        val originalCallback = window.callback
        val router = HardwareShortcutRouter()
        val protectInput = mutableStateOf(protectedWindow)
        val showConversation = mutableStateOf(!protectedWindow)
        try {
            composeRule.runOnUiThread {
                installHardwareShortcuts(window, router)
                runBlocking { controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true) }
                controller.markAuthoritativeTimelinePublishedForTest()
            }
            composeRule.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalHardwareShortcutRouter provides router) {
                        if (protectInput.value) ProtectDialogInput {}
                        if (showConversation.value) {
                            ConversationScreen(
                                appState = appState,
                                chat = ChatListItem(group, null, null, 2, memberSnapshot = members),
                                controller = controller,
                                onBack = {},
                            )
                        }
                    }
                }
            }
            if (protectedWindow) {
                composeRule.runOnIdle {
                    assertTrue(window.callback is ObscuredTouchGuard)
                    showConversation.value = true
                }
            }

            check(target)
        } finally {
            try {
                if (protectedWindow) {
                    composeRule.runOnUiThread { protectInput.value = false }
                    composeRule.waitForIdle()
                }
            } finally {
                retireController(controller, originalCallback)
            }
        }
    }

    /** The first secondary click clears text selection and the second opens the other row's menu. */
    private fun assertSecondaryClickDismissesTextSelectionBeforeOpeningAnotherMenu(selectedMessageId: String) {
        val more = composeRule.activity.getString(R.string.more_message_actions)
        val selectText = composeRule.activity.getString(R.string.select_text)
        composeRule.onNodeWithText(more).performScrollTo().performClick()
        composeRule.onNodeWithText(selectText).performScrollTo().performClick()
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
        val selectedRow = composeRule.onNodeWithTag(messageBubbleRowTestTag(selectedMessageId), useUnmergedTree = true)
        selectedRow.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
        val otherText = composeRule.onNodeWithText("First message", useUnmergedTree = true)
        otherText.performMouseInput { rightClick() }
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
        selectedRow.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))

        otherText.performMouseInput { rightClick() }
        composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
        val inOverlay = hasAnyAncestor(hasTestTag(FOCUSED_OVERLAY_FRAME_TEST_TAG))
        composeRule.onNode(inOverlay and hasContentDescription("First message", substring = true)).assertIsDisplayed()
    }

    /** Select from retained history, then open and dismiss the real batch Forward picker. */
    @Test
    fun frozenConversationOpensForwardFromRetainedMessage() {
        val group = conversationTimelineTestGroup().copy(unrecoverable = true)
        val members = conversationTimelineMemberSnapshot()
        val message = timelineRecord("7".repeat(64), 1uL, "Retained group message")
        val page = timelinePage(message)
        val scripted =
            ScriptedConversationLiveSubscriptions(listOf(ScriptedConversationTimelineSubscription(page)), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = members,
                startOnConstruction = false,
            )
        try {
            composeRule.runOnUiThread {
                runBlocking { controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true) }
                controller.markAuthoritativeTimelinePublishedForTest()
            }
            composeRule.setContent {
                WhiteNoiseTheme {
                    ConversationScreen(
                        appState = appState,
                        chat = ChatListItem(group, null, null, 1, memberSnapshot = members),
                        controller = controller,
                        onBack = {},
                    )
                }
            }
            composeRule.onNode(hasSetTextAction()).assertDoesNotExist()
            composeRule
                .onNodeWithText("Retained group message", useUnmergedTree = true)
                .performTouchInput { longClick() }
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.reply)).assertDoesNotExist()
            composeRule
                .onNodeWithText(composeRule.activity.getString(R.string.more_message_actions))
                .performScrollTo()
                .performClick()
            composeRule.onNodeWithText(composeRule.activity.getString(R.string.select)).performScrollTo().performClick()
            composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
            composeRule
                .onNodeWithText(composeRule.activity.getString(R.string.conversation_select_messages))
                .assertIsDisplayed()
            composeRule
                .onNodeWithContentDescription(composeRule.activity.getString(R.string.forward))
                .performClick()
            val picker = hasTestTag(FORWARD_CHAT_PICKER_SCREEN_TEST_TAG)
            composeRule.onNode(picker).assertIsDisplayed()
            val close = composeRule.activity.getString(R.string.close)
            composeRule.onNode(hasContentDescription(close) and hasAnyAncestor(picker)).performClick()
            // Return window focus before retiring the controller and destroying the host Activity.
            val host = composeRule.activity
            composeRule.waitUntil(timeoutMillis = 5_000) { composeRule.runOnUiThread { host.hasWindowFocus() } }
            composeRule.onNode(picker).assertDoesNotExist()
        } finally {
            retireController(controller, originalCallback = null)
        }
    }

    /** Keeps every input identical between fallback and hydrated own-row rendering. */
    private fun ownRows(hydrated: Boolean): List<TimelineMessageRecordFfi> =
        (1..60).map { index ->
            val text = "WN3407 row $index baseline edge control"
            val record =
                timelineRecord(
                    messageId = index.toString(16).padStart(64, '0'),
                    timelineAt = index.toULong(),
                    plaintext = text,
                ).copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID)
            if (hydrated) record.copy(contentTokens = paragraphDocument(text)) else record
        }

    /** Represents the native-hydrated paragraph used by real messages, without the fixture's unavailable parser. */
    private fun paragraphDocument(text: String): MarkdownDocumentFfi =
        MarkdownDocumentFfi(
            truncated = false,
            blankLinesBefore = byteArrayOf(),
            blocks = listOf(MarkdownBlockFfi.Paragraph(inlines = listOf(MarkdownInlineFfi.Text(text)))),
        )

    /** Owns one real window/input lifecycle through settled popup, progressive drag and selected pre-UP frames. */
    @Suppress("LongMethod") // One owner must retire the global input stream, window callback and controller together.
    private fun assertHeldSelection(
        records: List<TimelineMessageRecordFfi>,
        scenario: String,
    ) {
        val group = conversationTimelineTestGroup()
        val members = conversationTimelineMemberSnapshot()
        val subscription = ScriptedConversationTimelineSubscription(timelinePage(*records.toTypedArray()))
        val scripted = ScriptedConversationLiveSubscriptions(listOf(subscription), group)
        val appState = conversationTimelineTestAppState(scripted.subscriptions)
        val controller =
            ConversationController(
                appState = appState,
                initialGroup = group,
                initialMemberSnapshot = members,
                startOnConstruction = false,
            )
        val surface = ConversationSurfaceState()
        val rawActions = CopyOnWriteArrayList<Int>()
        val selectionSizes = CopyOnWriteArrayList<Int>()
        val selectionWriteStacks = CopyOnWriteArrayList<String>()
        val writeObserver =
            Snapshot.registerGlobalWriteObserver { changed ->
                if (changed === surface.selectedMessages && selectionWriteStacks.size < 8) {
                    selectionWriteStacks += Throwable().stackTrace.take(64).joinToString("\n")
                }
            }
        val selectionObserver =
            Snapshot.registerApplyObserver { changed, _ ->
                if (changed.any { it === surface.selectedMessages }) selectionSizes += surface.selectedMessages.size
            }
        var originalCallback: Window.Callback? = null
        var held = false
        var last = Offset.Zero
        var downTime = 0L
        val originalAutoAdvance = composeRule.mainClock.autoAdvance
        lateinit var hostView: View
        val bodyResult =
            runCatching {
                composeRule.runOnUiThread {
                    val previousCallback = composeRule.activity.window.callback
                    originalCallback = previousCallback
                    composeRule.activity.window.callback =
                        object : Window.Callback by previousCallback {
                            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                                rawActions += event.actionMasked
                                return previousCallback.dispatchTouchEvent(event)
                            }
                        }
                    runBlocking {
                        controller.applyTimelinePage(
                            page = timelinePage(*records.toTypedArray()),
                            replaceWindow = true,
                            updatePagination = true,
                        )
                    }
                    controller.markAuthoritativeTimelinePublishedForTest()
                }
                composeRule.setContent {
                    hostView = LocalView.current
                    WhiteNoiseTheme {
                        Box(Modifier.fillMaxSize().testTag("android-range-host")) {
                            ConversationScreen(
                                appState = appState,
                                chat = ChatListItem(group, null, null, 1, memberSnapshot = members),
                                controller = controller,
                                onBack = {},
                                surfaceState = surface,
                                restoredScrollSnapshot =
                                    ConversationScrollSnapshot(
                                        firstVisibleItemIndex = 0,
                                        firstVisibleItemScrollOffset = 0,
                                        anchorItemId = "msg:${records.last().messageIdHex}",
                                        anchorMessageIdHex = records.last().messageIdHex,
                                    ),
                            )
                        }
                    }
                }
                composeRule.waitForIdle()
                composeRule.onNode(hasSetTextAction()).assertIsDisplayed()
                composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertIsDisplayed()
                composeRule.onNodeWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertDoesNotExist()
                val rootScreenOrigin = IntArray(2)
                composeRule.runOnIdle { hostView.getLocationOnScreen(rootScreenOrigin) }

                /** Starts inside the authored text, rather than the full-width row's empty space. */
                fun screenPoint(id: String): Offset {
                    val bounds =
                        composeRule
                            .onNodeWithText(
                                checkNotNull(records.first { it.messageIdHex == id }.plaintext),
                                substring = true,
                                useUnmergedTree = true,
                            ).assertIsDisplayed()
                            .fetchSemanticsNode()
                            .boundsInRoot
                    return bounds.center + Offset(rootScreenOrigin[0].toFloat(), rootScreenOrigin[1].toFloat())
                }

                val anchor = records.last().messageIdHex
                val endpoint = records[records.lastIndex - 1].messageIdHex
                composeRule.onNodeWithTag(messageBubbleRowTestTag(anchor)).assertIsDisplayed()
                composeRule.onNodeWithTag(messageBubbleRowTestTag(endpoint)).assertIsDisplayed()
                saveScreenshot("$scenario-ready-transcript")
                last = screenPoint(anchor)
                val adjacent = screenPoint(endpoint)
                downTime = SystemClock.uptimeMillis()
                inject(downTime, MotionEvent.ACTION_DOWN, last)
                held = true
                composeRule.mainClock.advanceTimeBy(1_000L)
                SystemClock.sleep(1_000L)
                composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
                // Presence of the popup's semantics precedes its measured/travel placement and visible paint.
                composeRule.mainClock.advanceTimeBy(500L)
                SystemClock.sleep(500L)
                composeRule.waitForIdle()
                composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertIsDisplayed()
                composeRule.onNodeWithTag("message-actions-preview").assertIsDisplayed()
                saveScreenshot("$scenario-held-menu")
                composeRule.mainClock.autoAdvance = false
                val origin = last
                for (step in 1..8) {
                    last = origin + (adjacent - origin) * (step / 8f)
                    inject(downTime, MotionEvent.ACTION_MOVE, last)
                    composeRule.mainClock.advanceTimeBy(16L)
                    SystemClock.sleep(16L)
                }
                try {
                    composeRule.waitUntil(timeoutMillis = 3_000L) { surface.selectedMessages.size == 2 }
                } catch (failure: ComposeTimeoutException) {
                    throw AssertionError("raw actions=$rawActions; applied selection sizes=$selectionSizes", failure)
                }
                // Keep the finger held across popup disposal and the selection-layout frames.
                composeRule.mainClock.advanceTimeBy(150L)
                SystemClock.sleep(150L)
                composeRule.waitForIdle()
                composeRule.runOnIdle {
                    assertEquals(
                        "raw actions=$rawActions; applied selection sizes=$selectionSizes",
                        setOf(anchor, endpoint),
                        surface.selectedMessages.keys.toSet(),
                    )
                }
                composeRule.onNodeWithTag(MESSAGE_ACTION_MENU_TEST_TAG).assertDoesNotExist()
                val resources = composeRule.activity.resources
                composeRule
                    .onNodeWithText(resources.getString(R.string.conversation_select_messages))
                    .assertIsDisplayed()
                    .assert(
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            resources.getQuantityString(R.plurals.message_selected_count, 2, 2),
                        ),
                    )
                composeRule.onNodeWithTag(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE).assertIsDisplayed()
                composeRule.onNodeWithTag(CONVERSATION_INITIAL_LOADING_TEST_TAG).assertDoesNotExist()
                saveScreenshot("$scenario-selected-before-up")
                inject(downTime, MotionEvent.ACTION_UP, last)
                held = false
                composeRule.mainClock.autoAdvance = originalAutoAdvance
                composeRule.waitForIdle()
                composeRule.runOnIdle { assertEquals(setOf(anchor, endpoint), surface.selectedMessages.keys.toSet()) }
            }.recoverCatching { failure ->
                runCatching { saveScreenshot("$scenario-failure") }.exceptionOrNull()?.let(failure::addSuppressed)
                throw AssertionError(
                    "raw actions=$rawActions; applied selection sizes=$selectionSizes; " +
                        "selection write stacks=$selectionWriteStacks",
                    failure,
                )
            }
        // Attempt every owner cleanup, preserving the original failure and suppressing cleanup failures onto it.
        val cleanupResults =
            listOf(
                runCatching { if (held) inject(downTime, MotionEvent.ACTION_CANCEL, last) },
                runCatching { composeRule.mainClock.autoAdvance = originalAutoAdvance },
                runCatching { retireController(controller, originalCallback) },
                runCatching { selectionObserver.dispose() },
                runCatching { writeObserver.dispose() },
            )
        bodyResult.exceptionOrNull()?.let { primary ->
            cleanupResults.forEach { it.exceptionOrNull()?.let(primary::addSuppressed) }
        }
        bodyResult.getOrThrow()
        cleanupResults.forEach { it.getOrThrow() }
    }

    /** Restores Android dispatch before retiring the synthetic conversation, including a restoration failure. */
    private fun retireController(
        controller: ConversationController,
        originalCallback: Window.Callback?,
    ) {
        composeRule.runOnUiThread {
            try {
                originalCallback?.let { composeRule.activity.window.callback = it }
            } finally {
                controller.onCleared()
            }
        }
    }

    /** Retains actual popup/selection frames in the standard hosted instrumented-test artifact. */
    private fun saveScreenshot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val root = output ?: checkNotNull(instrumentation.targetContext.getExternalFilesDir(null)).path
        val directory = File(root, "conversation-held-selection")
        check(directory.isDirectory || directory.mkdirs())
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(directory, "$name.png").outputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Sends a global, stable-downTime touchscreen event through Android's window dispatcher. */
    private fun inject(
        downTime: Long,
        action: Int,
        point: Offset,
    ) {
        val properties =
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        val coordinates =
            MotionEvent.PointerCoords().apply {
                x = point.x
                y = point.y
                pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
                size = 1f
            }
        val event =
            MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                action,
                1,
                arrayOf(properties),
                arrayOf(coordinates),
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }
}
