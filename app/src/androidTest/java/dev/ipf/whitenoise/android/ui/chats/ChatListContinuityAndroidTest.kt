package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ResponsivenessDeviceAcceptance
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.hasEarlierChats
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.common.captureClickCallbackForReplay
import dev.ipf.whitenoise.android.ui.navigation.FloatingDictationAnchor
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationAnchor
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/** Actual chat-list navigation and row ownership on an emulator, using local authoritative projections. */
@PullRequestDeviceSmoke
@ResponsivenessDeviceAcceptance
@RunWith(AndroidJUnit4::class)
class ChatListContinuityAndroidTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var state: WhiteNoiseAppState
    private lateinit var controller: ChatsController
    private var selectedFolder by mutableStateOf<String?>(null)
    private var search by mutableStateOf(GlobalSearchState())
    private var mounted by mutableStateOf(true)
    private var opens = 0
    private var openedRowId: String? = null
    private var openedMessageId: String? = null
    private lateinit var settings: ChatListDeviceSettings
    private val account = "continuity-emulator"
    private val firstRow = "c1".repeat(32)
    private val secondRow = "c2".repeat(32)

    /** CI disables animations globally; enable the motion under test and restore the device settings afterwards. */
    @Before
    fun prepareLocalProjection() {
        val context = rule.activity
        // Assigned first, so @After restores whatever apply() changed before a failure.
        settings = ChatListDeviceSettings(context)
        settings.apply()
        rule.runOnUiThread {
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore(DiscardedDrafts),
                    accountIdHexResolver = { null },
                    accounts = listOf(AccountSummaryFfi(account, "a0".repeat(32), true, false, false, true, false)),
                    activeAccountRef = account,
                )
            controller = ChatsController(state, account) { _, _ -> emptyList() }
            controller.applyChatListRow(
                chatRow(firstRow, "First local group", 2uL).copy(unreadCount = 3uL, hasUnread = true),
            )
            controller.applyChatListRow(chatRow(secondRow, "Second local group", 1uL))
        }
        rule.waitUntil(5_000) { controller.items.size == 2 }
    }

    /** Release the actual mounted screen before retiring its controller and restoring emulator motion policy. */
    @After
    fun releaseFixture() {
        try {
            rule.mainClock.autoAdvance = true
            if (::controller.isInitialized) {
                rule.runOnUiThread { mounted = false }
                rule.waitForIdle()
                rule.runOnUiThread { controller.onCleared() }
            }
        } finally {
            if (::settings.isInitialized) settings.restore()
        }
    }

    /** Folder A/B/A retires stale rows and callbacks on the first frame, including an interrupted arrival. */
    @Test
    fun actualFolderSwitchRetiresOldRowsAndCapturedActionsDuringReversal() {
        val first = state.chatFolderPreferences.createFolder(account, "First")!!
        val second = state.chatFolderPreferences.createFolder(account, "Second")!!
        state.chatFolderPreferences.setChatInFolder(account, first.id, firstRow, true)
        state.chatFolderPreferences.setChatInFolder(account, second.id, secondRow, true)
        selectedFolder = first.id
        render()
        val oldOpen = rule.onNodeWithTag("chat.row.$firstRow").captureClickCallbackForReplay()
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { selectedFolder = second.id }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        rule.onNodeWithTag("chat.row.$firstRow").assertDoesNotExist()
        rule.onAllNodesWithTag("chat.row.$secondRow").assertCountEquals(1)
        rule.runOnIdle { oldOpen() }
        assertEquals("the retired folder cannot open its captured row", 0, opens)
        rule.mainClock.advanceTimeBy(64)
        rule.runOnIdle { selectedFolder = first.id }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        rule.onNodeWithTag("chat.row.$secondRow").assertDoesNotExist()
        rule.onAllNodesWithTag("chat.row.$firstRow").assertCountEquals(1)
        rule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
        rule.onNodeWithTag("chat.row.$firstRow").performClick()
        assertEquals(1, opens)
    }

    /** The actual jump button keeps the retained viewport until the true head is presented. */
    @Test
    fun jumpToTopKeepsTheViewportWhileTheTrueHeadIsPending() {
        val rows =
            List(25) { index ->
                val id = (index + 3).toString(16).padStart(64, '0')
                chatRow(id, "Local group ${index + 3}", 100uL - index.toULong())
            }
        val fixture = ChatListHeldHeadDeviceFixture(rows)
        rule.runOnUiThread {
            controller.onCleared()
            state.liveSubscriptionOverrides.chatList = fixture.subscriptions
            controller = ChatsController(state, account) { _, _ -> emptyList() }
        }
        render(bindAccount = true)
        rule.waitUntil(5_000) { !controller.isLoading && controller.items.size == rows.size - 1 }
        assertTrue("the Chats window must start below the true head", rule.runOnIdle { controller.hasEarlierChats() })
        val list = rule.onNodeWithTag("chats.list")
        list.performScrollToIndex(10)
        rule.waitForIdle()
        val scroll = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val retainedPosition = scroll.value()
        assertTrue(retainedPosition > 0f)
        val label = rule.activity.getString(R.string.scroll_to_top)
        val jump = rule.onNodeWithContentDescription(label).assertIsDisplayed().fetchSemanticsNode()
        val tapX = (jump.positionOnScreen.x + jump.size.width / 2f).roundToInt()
        val tapY = (jump.positionOnScreen.y + jump.size.height / 2f).roundToInt()
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        assertTrue("could not inject a device tap at ($tapX, $tapY)", device.click(tapX, tapY))
        try {
            rule.waitUntil(5_000) { fixture.requested.isCompleted }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError(
                "No head request for tap at ($tapX, $tapY). Scroll $retainedPosition to ${scroll.value()}.",
                timeout,
            )
        }
        assertEquals(retainedPosition, scroll.value())
        fixture.release.complete(Unit)
        rule.waitUntil(5_000) { controller.items.size == rows.size && scroll.value() == 0f }
        rule.onNodeWithTag("chat.row.${rows.first().groupIdHex}").assertExists()
    }

    /** A pointer can open a stationary deep row until a promotion crosses its viewport. */
    @Test
    fun deepViewportKeepsPointerInputDuringOffscreenHeadPromotion() {
        val rows = List(32) { (it + 3).toString(16).padStart(64, '0') }
        rule.runOnUiThread {
            controller.applyChatListRow(chatRow(firstRow, "First local group", 200uL))
            controller.applyChatListRow(chatRow(secondRow, "Second local group", 199uL))
            rows.forEachIndexed { index, id ->
                controller.applyChatListRow(chatRow(id, "Local group ${index + 3}", 100uL - index.toULong()))
            }
        }
        rule.waitUntil(5_000) { controller.items.size == 34 }
        render()
        rule.onNodeWithTag("chats.list").performScrollToIndex(18)
        val stationaryId = rows[16]
        val stationaryRow = rule.onNodeWithTag("chat.row.$stationaryId").assertExists()
        rule.onNodeWithTag("chat.row.${rows[2]}").assertDoesNotExist()
        rule.mainClock.autoAdvance = false

        /** Publishes and measures the new order without letting placement settle. */
        fun promote(
            id: String,
            activity: ULong,
        ) {
            rule.runOnIdle {
                controller.applyChatListRow(chatRow(id, "Promoted local group", activity))
                controller.recompute(false)
                assertEquals(id, controller.items.first().id)
            }
            repeat(2) { rule.mainClock.advanceTimeByFrame() }
            rule.waitForIdle()
        }

        promote(rows[2], 300uL)
        stationaryRow.performTouchInput {
            down(center)
            up()
        }
        rule.runOnIdle {
            assertEquals(1, opens)
            assertEquals(stationaryId, openedRowId)
        }

        rule.onNodeWithTag("chat.row.${rows[17]}").assertExists()
        promote(rows[17], 400uL)
        stationaryRow.performTouchInput {
            down(center)
            up()
        }
        rule.runOnIdle { assertEquals("a reorder through the viewport must block the tap", 1, opens) }
    }

    /** Active/archived viewports keep separate scroll state but share one interruptible horizontal transition owner. */
    @Test
    fun archivedFolderArrivalSurvivesViewportReplacementAndReversal() {
        rule.runOnIdle {
            controller.applyChatListRow(chatRow(secondRow, "Archived local group", 1uL).copy(archived = true))
        }
        render()
        val activeBounds = rule.onNodeWithTag("chat.row.$firstRow").fetchSemanticsNode().boundsInRoot
        val activePixels = captureRowBand(activeBounds)
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { selectedFolder = ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        rule.onNodeWithTag("chat.row.$firstRow").assertDoesNotExist()
        rule.onAllNodesWithTag("chat.row.$secondRow").assertCountEquals(1)
        rule.mainClock.advanceTimeBy(64)
        rule.runOnIdle { selectedFolder = null }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        val returningPixels = captureRowBand(activeBounds)
        assertTrue(
            "reversal must retain the in-flight horizontal transition",
            !returningPixels.contentEquals(activePixels),
        )
        rule.mainClock.advanceTimeBy(CHAT_FOLDER_TRANSITION_MILLIS.toLong() + 32L)
        rule.mainClock.advanceTimeByFrame()
        assertTrue(
            "settled active return must match resting row pixels",
            captureRowBand(activeBounds).contentEquals(activePixels),
        )
        rule.runOnIdle { selectedFolder = ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        val archivedBounds = rule.onNodeWithTag("chat.row.$secondRow").fetchSemanticsNode().boundsInRoot
        val arrivingPixels = captureRowBand(archivedBounds)
        rule.mainClock.advanceTimeBy(CHAT_FOLDER_TRANSITION_MILLIS.toLong() + 32L)
        rule.mainClock.advanceTimeByFrame()
        val settledArchivedPixels = captureRowBand(archivedBounds)
        assertTrue(
            "Archived must animate horizontally despite replacing its scroll viewport",
            !arrivingPixels.contentEquals(settledArchivedPixels),
        )
        rule.onNodeWithTag("chat.row.$firstRow").assertDoesNotExist()
    }

    private fun captureRowBand(bounds: Rect): IntArray {
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        val left = bounds.left.toInt().coerceIn(0, pixels.width - 1)
        val right = bounds.right.toInt().coerceIn(left + 1, pixels.width)
        val top = bounds.top.toInt().coerceIn(0, pixels.height - 1)
        val bottom = bounds.bottom.toInt().coerceIn(top + 1, pixels.height)
        val height = (bottom - top).coerceAtLeast(1)
        val rows = intArrayOf(top + height / 4, top + height / 2, top + (height * 3) / 4)
        val cols = ((right - left) / 4).coerceAtLeast(1)
        return IntArray(rows.size * cols) { index ->
            val y = rows[index / cols].coerceIn(0, pixels.height - 1)
            val x = (left + (index % cols) * 4).coerceIn(0, pixels.width - 1)
            pixels[x, y].hashCode()
        }
    }

    /** The real selection command owns semantics immediately while the decorative leading strip animates. */
    @Test
    fun actualSelectionKeepsUnreadMetadataAndOneCurrentRowThroughExitReversal() {
        render()
        val row = rule.onNodeWithTag("chat.row.$firstRow")
        row.performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        rule.onNodeWithTag("chat.action.Select").assertExists()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("chat.action.Select").performClick()
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        row.assertIsSelected()
        assertCurrentUnreadBadge()
        rule.onNodeWithTag("chat.row.$secondRow").assertIsNotSelected()
        rule.onAllNodesWithTag("chat.row.$firstRow").assertCountEquals(1)
        assertTrue(
            "selection must not mark the unread projection read",
            controller.items.first { it.id == firstRow }.effectiveHasUnread(state.activeAccount?.accountIdHex),
        )
        rule.mainClock.advanceTimeBy(64)
        val exitStarted = rule.mainClock.currentTime
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        row.performSemanticsAction(SemanticsActions.OnLongClick) { it() }
        awaitSelectDuringExit(exitStarted)
        rule.onNodeWithTag("chat.action.Select").performClick()
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        row.assertIsSelected()
        assertCurrentUnreadBadge()
        assertEquals("selection never opens a conversation", 0, opens)
        rule.mainClock.advanceTimeBy(240)
        assertTrue(controller.items.first { it.id == firstRow }.effectiveHasUnread(state.activeAccount?.accountIdHex))
    }

    /** Selects the authoritative count slot; the visual badge also supplies an unmerged description. */
    private fun assertCurrentUnreadBadge() {
        val description = rule.activity.resources.getQuantityString(R.plurals.unread_messages_count, 3, 3)
        rule
            .onNode(
                hasText("3") and hasContentDescription(description) and
                    hasAnyAncestor(hasTestTag("chat.row.$firstRow")),
                useUnmergedTree = true,
            ).assertExists()
    }

    /** Samples actual list paint across folder/search keys, independently of the separate real-IME cases. */
    @Test
    fun actualFolderAndSearchKeysRetainEligibleFadePixels() {
        val folders = prepareFadeFolders()
        selectedFolder = folders[0]
        try {
            render(fadeProbe = true)
            rule.onNodeWithTag(chatListFilterChipTag(folders[0])).assertIsSelected()
            rule.onNodeWithTag("chats.list").performScrollToIndex(6)
            rule.mainClock.advanceTimeBy(240)
            rule.waitForIdle()
            val probe = ChatFolderFadeFrameProbe(rule)
            probe.assertEdges("scrolled-a", top = true, bottom = true)
            rule.mainClock.autoAdvance = false
            publishFadeChange { selectedFolder = folders[1] }
            rule.onNodeWithTag(chatListFilterChipTag(folders[1])).assertIsSelected()
            probe.assertEdges("b-first", top = true, bottom = true)
            rule.mainClock.advanceTimeBy(60)
            probe.assertEdges("b-middle", top = true, bottom = true)
            publishFadeChange { selectedFolder = folders[0] }
            rule.onNodeWithTag(chatListFilterChipTag(folders[0])).assertIsSelected()
            probe.assertEdges("a-reversed", top = true, bottom = true)
            rule.mainClock.advanceTimeBy(240)
            probe.assertEdges("a-settled", top = true, bottom = true)
            publishFadeChange { search = search.copy(isOpen = true) }
            rule.onAllNodes(hasSetTextAction()).assertCountEquals(1)
            rule.onNodeWithTag("chats.searchField").assertIsFocused()
            probe.assertEdges("search-first", top = true, bottom = true)
            rule.mainClock.advanceTimeBy(60)
            probe.assertEdges("search-middle", top = true, bottom = true)
            publishFadeChange { search = search.copy(isOpen = false) }
            rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            rule.onNodeWithTag("chats.searchField").assertDoesNotExist()
            probe.assertEdges("search-return", top = true, bottom = true)
            publishFadeChange { selectedFolder = folders[2] }
            rule.onNodeWithTag(chatListFilterChipTag(folders[2])).assertIsSelected()
            rule.mainClock.advanceTimeBy(CHAT_FOLDER_TRANSITION_MILLIS.toLong())
            probe.assertFitting("short-first")
            publishFadeChange { selectedFolder = folders[3] }
            rule.onNodeWithTag(chatListFilterChipTag(folders[3])).assertIsSelected()
            rule.onNodeWithTag("chats.list").assertDoesNotExist()
            rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_empty_folder_detail)).assertExists()
            publishFadeChange { selectedFolder = folders[0] }
            rule.onNodeWithTag(chatListFilterChipTag(folders[0])).assertIsSelected()
            // Folder changes retain their keyed viewport; choose an overflowing anchor for renewed fade eligibility.
            rule.onNodeWithTag("chats.list").performScrollToIndex(6)
            rule.mainClock.advanceTimeBy(240)
            probe.assertEdges("return-from-empty", top = true, bottom = true)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Archive replacement retains an eligible bottom band while its fresh viewport exposes the resting top. */
    @Test
    fun actualArchivedFolderSwitchRetainsEligibleFadePixels() {
        prepareArchivedFadeRows()
        try {
            render(fadeProbe = true)
            val probe = ChatFolderFadeFrameProbe(rule)
            probe.assertEdges("archive-active-initial", top = false, bottom = true)
            rule.mainClock.autoAdvance = false
            publishFadeChange { selectedFolder = ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID }
            rule.onNodeWithTag("chat.row.$firstRow").assertDoesNotExist()
            probe.assertEdges("archive-first", top = false, bottom = true)
            rule.mainClock.advanceTimeBy(60)
            probe.assertEdges("archive-middle", top = false, bottom = true)
            publishFadeChange { selectedFolder = null }
            rule.onNodeWithTag("chat.row.$firstRow").assertExists()
            probe.assertEdges("active-reversal-first", top = false, bottom = true)
            rule.mainClock.advanceTimeBy(60)
            probe.assertEdges("active-reversal-middle", top = false, bottom = true)
            rule.mainClock.advanceTimeBy(240)
            probe.assertEdges("active-reversal-settled", top = false, bottom = true)
            publishFadeChange { selectedFolder = ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID }
            rule.onNodeWithTag("chat.row.$firstRow").assertDoesNotExist()
            probe.assertEdges("archive-return-first", top = false, bottom = true)
            rule.mainClock.advanceTimeBy(60)
            probe.assertEdges("archive-return-middle", top = false, bottom = true)
            rule.mainClock.advanceTimeBy(240)
            probe.assertEdges("archive-return-settled", top = false, bottom = true)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    /** Materializes separate overflowing active and archived projections without sharing their scroll state. */
    private fun prepareArchivedFadeRows() {
        rule.runOnUiThread {
            (3..34).forEach { index ->
                val activeId = index.toString(16).padStart(64, '0')
                val archivedId = (index + 64).toString(16).padStart(64, '0')
                controller.applyChatListRow(chatRow(activeId, "Active fade $index", 1uL))
                controller.applyChatListRow(chatRow(archivedId, "Archived fade $index", 1uL).copy(archived = true))
            }
        }
        rule.waitUntil(5_000) { controller.items.size == 34 && controller.archivedItems.size == 32 }
    }

    /** Uses identical authoritative rows in the long folders so membership cannot change edge eligibility. */
    private fun prepareFadeFolders(): List<String> {
        val rows = (3..34).map { it.toString(16).padStart(64, '0') }
        rule.runOnUiThread {
            rows.forEachIndexed { index, id -> controller.applyChatListRow(chatRow(id, "Fade row $index", 1uL)) }
        }
        rule.waitUntil(5_000) { controller.items.size == rows.size + 2 }
        state.chatFolderPreferences.foldersFor(account)
        val memberships = listOf(rows.toSet(), rows.toSet(), setOf(rows.first()), emptySet())
        return memberships.mapIndexed { index, ids ->
            requireNotNull(
                state.chatFolderPreferences.commitFolderDraft(
                    accountRef = account,
                    folderId = null,
                    name = "Fade $index",
                    description = "",
                    manualChatIds = ids,
                    rule = null,
                    showWhenEmpty = true,
                ),
            ).id
        }
    }

    /** Publishes the new key, then captures its first measured/drawn frame without completing the fade window. */
    private fun publishFadeChange(change: () -> Unit) {
        rule.runOnUiThread {
            change()
            Snapshot.sendApplyNotifications()
        }
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        rule.waitForIdle()
    }

    /** Admit the real popup without allowing the 160 ms selection-strip exit to finish before reversal. */
    private fun awaitSelectDuringExit(exitStarted: Long) {
        repeat(2) { rule.mainClock.advanceTimeByFrame() }
        rule.waitForIdle()
        rule.onNodeWithTag("chat.menu.$firstRow").assertExists()
        while (rule.onAllNodesWithTag("chat.action.Select").fetchSemanticsNodes().isEmpty()) {
            assertTrue("popup must become actionable during the exit", rule.mainClock.currentTime - exitStarted < 100)
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
        }
        assertTrue("selection must reverse before its exit settles", rule.mainClock.currentTime - exitStarted < 120)
    }

    /** Changing the folder while a real unread pull is held invalidates its old pointer owner. */
    @Test
    fun heldUnreadPullCannotFilterTheReplacementFolderAndSearchHasOneEditor() {
        val folder = state.chatFolderPreferences.createFolder(account, "Replacement")!!
        state.chatFolderPreferences.setChatInFolder(account, folder.id, secondRow, true)
        state.swipePreferences.setPullUnread(true)
        render()
        val distance = with(rule.density) { 100.dp.toPx() }
        val row = rule.onNodeWithTag("chat.row.$firstRow")
        row.performTouchInput {
            down(Offset(width * 0.6f, 10f))
            moveBy(Offset(0f, distance), 120)
        }
        rule.runOnIdle { selectedFolder = folder.id }
        rule.onNodeWithTag("chats.unread_surface").performTouchInput { up() }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.onNodeWithTag("chat.row.$secondRow").assertExists()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.chat_list_search_open)).performClick()
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        rule.onNodeWithTag("chat.row.$firstRow").assertDoesNotExist()
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.onNodeWithTag("chats.searchField").assertDoesNotExist()
        rule.onNodeWithTag("chat.row.$secondRow").assertExists()
        assertEquals(0, opens)
    }

    /** Lists a body hit and dispatches its source before the first filename read finishes. */
    @Test
    fun bodySearchResultIsUsableWhileTheFirstFilenameReadWaits() {
        val messageId = "e1".repeat(32)
        val body = timelineRecord(messageId, 10uL, "Quarterly report").copy(groupIdHex = firstRow)
        val filenameStarted = CompletableDeferred<Unit>()
        val filenameReply = CompletableDeferred<Unit>()
        val reader =
            GlobalSearchTimelineReader { query ->
                if (query.search == null) {
                    filenameStarted.complete(Unit)
                    filenameReply.await()
                    timelinePage()
                } else {
                    timelinePage(body)
                }
            }
        try {
            search = GlobalSearchState(isOpen = true, query = "report")
            render(messageReader = reader)
            rule.waitUntil(5_000) { filenameStarted.isCompleted }
            rule
                .onNodeWithTag("global.search.result.$firstRow:$messageId")
                .assertIsDisplayed()
                .performClick()
            rule.runOnIdle {
                assertEquals(messageId, openedMessageId)
                assertTrue(!filenameReply.isCompleted)
            }
        } finally {
            filenameReply.complete(Unit)
        }
    }

    /** Composes the same screen and state callbacks used by MainShell, without creating a native account. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun render(
        fadeProbe: Boolean = false,
        messageReader: GlobalSearchTimelineReader? = null,
        bindAccount: Boolean = false,
    ) {
        val screen: @Composable () -> Unit = {
            WhiteNoiseTheme {
                val scheme = MaterialTheme.colorScheme
                val colors = if (fadeProbe) scheme.copy(surface = Color.Green, background = Color.Black) else scheme
                MaterialTheme(colorScheme = colors) {
                    Surface {
                        if (mounted) {
                            if (bindAccount) LaunchedEffect(controller, account) { controller.bind(account) }
                            val searchViewport =
                                messageReader?.let { reader ->
                                    rememberGlobalSearchViewport().also { viewport ->
                                        remember(viewport, reader) {
                                            val owner = account to state.runtimeGeneration
                                            viewport.messageResults.obtain(owner) { scope ->
                                                GlobalSearchResultsController(reader, scope)
                                            }
                                        }
                                    }
                                }
                            ChatsScreen(
                                appState = state,
                                controller = controller,
                                onOpenSettings = {},
                                onOpenGroup = { row, messageId, _, _ ->
                                    opens++
                                    openedRowId = row.id
                                    openedMessageId = messageId
                                },
                                selectedFolderId = selectedFolder,
                                onSelectFolder = { selectedFolder = it },
                                globalSearchState = search,
                                onGlobalSearchStateChange = { transform -> search = transform(search) },
                                searchViewport = searchViewport,
                            )
                        }
                    }
                }
            }
        }
        rule.setContent {
            if (fadeProbe) {
                // Keep editor focus but stop the OS keyboard from disabling the fade masks during capture.
                InterceptPlatformTextInput(interceptor = { _, _ -> awaitCancellation() }) { screen() }
            } else if (bindAccount) {
                // In the shell, this anchor lifts Scroll to top above the New Message button.
                val floatingControls = remember { FloatingDictationAnchor() }
                CompositionLocalProvider(LocalFloatingDictationAnchor provides floatingControls) { screen() }
            } else {
                screen()
            }
        }
        rule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
        rule.waitForIdle()
    }

    /** A stable member group row with the given activity time and no messages. */
    private fun chatRow(
        groupId: String,
        name: String,
        activity: ULong,
    ) = ChatListRowFfi(
        selfMembership = SelfMembershipFfi.MEMBER,
        unreadMentionCount = 0uL,
        unreadMention = false,
        groupIdHex = groupId,
        archived = false,
        pendingConfirmation = false,
        title = name,
        groupName = name,
        avatarUrl = null,
        avatar = null,
        lastMessage = null,
        unreadCount = 0uL,
        hasUnread = false,
        firstUnreadMessageIdHex = null,
        lastReadMessageIdHex = null,
        lastReadTimelineAt = null,
        conversationCreatedAt = activity,
        activitySortAt = activity,
        updatedAt = activity,
        leaveRequestPending = false,
        leaveRequestedAtMs = null,
        leaveBlocked = false,
        manuallyMarkedUnread = false,
        conversationKind = ChatConversationKindFfi.GROUP,
        muted = false,
        mutedUntilMs = null,
        pinned = false,
        pinnedPosition = null,
        lifecycleState = GroupLifecycleStateFfi.STABLE,
        disbanding = false,
        disbandRequest = null,
    )

    /** The fixture cannot read or persist a personal draft. */
    private object DiscardedDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }
}
