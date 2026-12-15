package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.createBitmap
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatPinStateFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.BackOptInFixtureActivity
import dev.ipf.whitenoise.android.ManualDeviceFixture
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.traceMotionFrames
import dev.ipf.whitenoise.android.ui.navigation.FloatingDictationAnchor
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationAnchor
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import kotlin.coroutines.resume

/** Device-clock recordings of the production Chats list, with one account and local row updates. */
@ManualDeviceFixture
@RunWith(AndroidJUnit4::class)
class ChatListMotionDeviceTest {
    @get:Rule val scenario = ActivityScenarioRule(BackOptInFixtureActivity::class.java)
    private lateinit var list: LazyListState
    private lateinit var chats: ChatsController
    private val firstKey get() =
        list.layoutInfo.visibleItemsInfo
            .first()
            .key

    /** A near and a far promotion use different placement durations. A deep reader keeps the same row. */
    @Test
    fun promotionsFollowAtTopAndRespectTheScrolledAnchor() {
        val scene = mount()
        publish(row(1, activity = 101uL))
        scene.hold(tag(1))
        assertHead(1)
        publish(row(5, activity = 102uL))
        scene.hold(tag(5))
        assertHead(5)
        publish(row(ROW_COUNT, activity = 100uL))
        scene.hold(tag(ROW_COUNT))
        positionDeep(scene)
        val anchor = firstKey
        publish(row(DEEP_INDEX + 1, activity = 103uL))
        scene.hold(By.res("chat.row.$anchor"))
        scenario.scenario.onActivity {
            assertEquals(id(DEEP_INDEX + 1), chats.items.first().id)
            assertEquals(anchor, firstKey)
            assertEquals(0, list.firstVisibleItemScrollOffset)
        }
        val jump = By.desc(scene.string(R.string.scroll_to_top))
        val pen = scene.find(By.desc(scene.string(R.string.new_message))).visibleBounds
        val button = scene.find(jump).visibleBounds
        assertTrue("Scroll to top $button overlaps New message $pen", button.bottom <= pen.top)
        scene.tap(jump)
        scene.absent(jump)
        scene.hold(tag(DEEP_INDEX + 1))
        assertHead(DEEP_INDEX + 1)
    }

    /** Keep the same lazy key through emphasis, an interrupted fade and a complete removal. */
    @Test
    fun unreadCountReversesAnExitBeforeClearing() {
        val scene = mount()
        publish(row(BADGE_INDEX, unread = 4uL))
        scene.hold(tag(BADGE_INDEX))
        val bounds = scene.find(tag(BADGE_INDEX)).visibleBounds
        lateinit var badge: UnreadBadgeSample
        scenario.scenario.onActivity { badge = UnreadBadgeSample(it.window, bounds) }
        val cleared = row(BADGE_INDEX, unread = 0uL)
        val restored = row(BADGE_INDEX, unread = 1uL)
        badge.reverseDuringFade(
            clear = { applyRow(cleared) },
            reverse = { applyRow(restored) },
        )
        scene.hold(tag(BADGE_INDEX))
        badge.assertVisible(true)
        publish(cleared)
        scene.hold(tag(BADGE_INDEX))
        badge.assertVisible(false)
        publish(row(BADGE_INDEX, unread = 3uL))
        scene.hold(tag(BADGE_INDEX))
        badge.assertVisible(true)
    }

    /** Keep a single pointer down through both edge holds and release into selection mode. */
    @Test
    fun heldRangeScrollsDownThenUpAndBackClearsSelection() {
        val scene = mount()
        val bounds = scene.find(By.res("chats.list")).visibleBounds
        val anchor = scene.find(tag(3)).visibleBounds
        dragRange(anchor, bounds, list)
        val controls = By.res("chats.selectionControls")
        scene.hold(controls)
        scene.device.pressBack()
        scene.absent(controls)
        scene.hold(tag(3))
    }

    /** A deep chat is pinned through its own menu. Only the engine's success response is synthetic. */
    @Test
    fun confirmedMenuPinFollowsTheRowToTheAbsoluteTop() {
        val scene = mount(pin = true)
        positionDeep(scene)
        scene.find(tag(PIN_INDEX)).longClick()
        val pin = scene.text(R.string.chat_row_action_pin)
        scene.hold(pin)
        scenario.scenario.traceMotionFrames("chat_pin") { mark ->
            // Compare viewport and divider coordinates on each app draw with the recorded frames.
            val draw =
                ViewTreeObserver.OnDrawListener {
                    val visible = list.layoutInfo.visibleItemsInfo
                    val divider = visible.firstOrNull { it.key == CHAT_LIST_PINNED_BOUNDARY_KEY }
                    mark("list_${list.firstVisibleItemIndex}_${list.firstVisibleItemScrollOffset}_${divider?.offset}")
                }
            scenario.scenario.onActivity {
                it.window.decorView.viewTreeObserver
                    .addOnDrawListener(draw)
            }
            try {
                scene.tap(pin)
                scene.hold(tag(0))
            } finally {
                scenario.scenario.onActivity {
                    it.window.decorView.viewTreeObserver
                        .removeOnDrawListener(draw)
                }
            }
        }
        assertHead(PIN_INDEX)
        scenario.scenario.onActivity { assertTrue(chats.items.first().pinned()) }
    }

    private fun mount(pin: Boolean = false): SettingsRecording {
        val scene =
            SettingsRecording(scenario) {
                val context = LocalContext.current.applicationContext
                val store = remember { "motion-chats-${System.nanoTime()}" }
                val state = remember { localState(context, store, pin) }
                val controller =
                    remember(state) {
                        ChatsController(state, ACCOUNT) { _, _ -> emptyList() }.apply {
                            repeat(ROW_COUNT) { applyChatListRow(row(it)) }
                            recompute(false)
                        }
                    }
                val viewport = rememberGlobalSearchViewport()
                DisposableEffect(controller, viewport) {
                    chats = controller
                    list = viewport.listState(false)
                    onDispose {
                        controller.onCleared()
                        state.profileScope.cancel()
                        state.mutationsScope.cancel()
                        context.deleteSharedPreferences(store)
                    }
                }
                // MainShellNoticeLayout shares this obstacle registry between the pen and jump button.
                val anchor = remember { FloatingDictationAnchor() }
                CompositionLocalProvider(LocalFloatingDictationAnchor provides anchor) {
                    ChatsScreen(
                        appState = state,
                        controller = controller,
                        onOpenSettings = {},
                        onOpenGroup = { _, _, _, _ -> error("The gesture must stay on the list") },
                        searchViewport = viewport,
                    )
                }
            }
        scene.hold(tag(0))
        assertHead(0)
        return scene
    }

    private fun publish(next: ChatListRowFfi) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { applyRow(next) }
    }

    /** Apply on the UI thread, including from the frame that observes an interrupted exit. */
    private fun applyRow(next: ChatListRowFfi) {
        chats.applyChatListRow(next)
        chats.recompute(false)
        val item = chats.items.single { it.id == next.groupIdHex }
        assertEquals(next.unreadCount, item.effectiveUnreadCount(ACCOUNT_ID))
        assertEquals(next.hasUnread, item.effectiveHasUnread(ACCOUNT_ID))
    }

    private fun positionDeep(scene: SettingsRecording) {
        scenario.scenario.onActivity { list.requestScrollToItem(DEEP_INDEX) }
        scene.hold(By.desc(scene.string(R.string.scroll_to_top)))
        scenario.scenario.onActivity { assertEquals(DEEP_INDEX, list.firstVisibleItemIndex) }
    }

    private fun assertHead(index: Int) {
        scenario.scenario.onActivity {
            assertEquals(id(index), firstKey)
            assertEquals(0, list.firstVisibleItemIndex)
            assertEquals(0, list.firstVisibleItemScrollOffset)
        }
    }

    private fun tag(index: Int) = By.res("chat.row.${id(index)}")
}

private const val ROW_COUNT = 40
private const val BADGE_INDEX = 2
private const val DEEP_INDEX = 18
private const val PIN_INDEX = DEEP_INDEX + 2
private const val ACCOUNT = "motion-local-chats"
private val ACCOUNT_ID = "ab".repeat(32)
private val START_SECONDS = (System.currentTimeMillis() / 1_000L - 7_200L).toULong()

private fun id(index: Int) = (index + 0x40).toString(16).repeat(32)

/** No shell settings, persisted drafts, live subscriptions or personal accounts participate. */
private fun localState(
    context: Context,
    store: String,
    pin: Boolean,
) = WhiteNoiseAppState(
    context = context,
    draftStore = DraftStore(NoDrafts),
    accountIdHexResolver = { ACCOUNT_ID },
    accounts = listOf(AccountSummaryFfi(ACCOUNT, ACCOUNT_ID, true, false, false, true, false)),
    activeAccountRef = ACCOUNT,
    profileReader = { null },
    profileDisplayNameReader = { null },
    profileRefreshRequest = {},
    preferences = context.getSharedPreferences(store, Context.MODE_PRIVATE),
    schedulePushWakeRecovery = { false },
    marmotRuntimeFactory = { error("List recording must stay offline") },
    initialMarmotRuntime = if (pin) AppMarmotRuntime("local-pin", pinResult()) else null,
).apply {
    liveSubscriptionOverrides.chatList =
        ChatListLiveSubscriptions(
            openChatListWindow = { _, _ -> error("Local rows only") },
            openChats = { _, _ -> error("Local rows only") },
        )
}

/** Only the intended local group can receive a successful pin response. */
private fun pinResult(): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, args ->
        when (method.name.substringBefore('-')) {
            "setChatPinned" -> {
                check(args != null && args[0] == ACCOUNT)
                check(args[1] == id(PIN_INDEX) && args[2] == true)
                ChatPinStateFfi(listOf(id(PIN_INDEX)))
            }
            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
            "recordHostPerformance" -> Unit
            "listMedia" -> emptyList<Any>()
            "toString" -> "LocalPin"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> error("Unexpected list recording call ${method.name}")
        }
    } as MarmotInterface

private object NoDrafts : DraftPersistence {
    override fun read(): Map<String, String> = emptyMap()

    override fun write(
        key: String,
        value: String?,
    ) = Unit
}

/** The same projection shape as ChatListContinuityAndroidTest with a stable key and changing activity. */
private fun row(
    index: Int,
    activity: ULong = (ROW_COUNT - index).toULong(),
    unread: ULong = if (index == BADGE_INDEX) 3uL else 0uL,
) = ChatListRowFfi(
    selfMembership = SelfMembershipFfi.MEMBER,
    unreadMentionCount = 0uL,
    unreadMention = false,
    groupIdHex = id(index),
    archived = false,
    pendingConfirmation = false,
    title = "Planning group ${index + 1}",
    groupName = "Planning group ${index + 1}",
    avatarUrl = null,
    avatar = null,
    lastMessage = null,
    unreadCount = unread,
    hasUnread = unread > 0uL,
    firstUnreadMessageIdHex = null,
    lastReadMessageIdHex = null,
    lastReadTimelineAt = null,
    conversationCreatedAt = START_SECONDS,
    activitySortAt = START_SECONDS + activity * 60uL,
    updatedAt = START_SECONDS + activity * 60uL,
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

/** Stationary holds after a real long press exercise the frame-driven edge loop in both directions. */
private fun dragRange(
    anchor: Rect,
    bounds: Rect,
    list: LazyListState,
) {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val down = SystemClock.uptimeMillis()
    var y = anchor.exactCenterY()

    fun send(action: Int) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, anchor.exactCenterX(), y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, action != MotionEvent.ACTION_MOVE)) { "Range touch rejected" }
        } finally {
            event.recycle()
        }
    }

    fun moveTo(target: Float) {
        val start = y
        for (step in 1..24) {
            SystemClock.sleep(10L)
            y = start + (target - start) * step / 24f
            send(MotionEvent.ACTION_MOVE)
        }
    }

    send(MotionEvent.ACTION_DOWN)
    var released = false
    try {
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 250L)
        moveTo(bounds.bottom - 24f)
        runBlocking {
            withTimeout(4_000L) {
                snapshotFlow { list.firstVisibleItemIndex }.first { it > 1 }
            }
        }
        moveTo(bounds.top + 24f)
        runBlocking {
            withTimeout(4_000L) {
                snapshotFlow { list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0 }.first { it }
            }
        }
        send(MotionEvent.ACTION_UP)
        released = true
    } finally {
        if (!released) send(MotionEvent.ACTION_CANCEL)
    }
}

/** On this AMOLED fixture the badge is the only bright content in the row's lower trailing quarter. */
private class UnreadBadgeSample(
    private val window: Window,
    row: Rect,
) {
    private val region =
        Rect(row).apply {
            top = row.centerY()
            if (window.decorView.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                right = left + row.width() / 4
            } else {
                left = right - row.width() / 4
            }
            val origin = IntArray(2)
            window.decorView.getLocationOnScreen(origin)
            offset(-origin[0], -origin[1])
        }
    private val sample = createBitmap(48, 16)
    private val pixels = IntArray(sample.width * sample.height)
    private val handler = Handler(Looper.getMainLooper())
    private var full = 0

    /** Replace the count while the actual window still paints a partially faded badge. */
    fun reverseDuringFade(
        clear: () -> Unit,
        reverse: () -> Unit,
    ) {
        runBlocking(Dispatchers.Main.immediate) {
            withTimeout(3_000L) {
                full = brightness()
                check(full > 0) { "Missing initial unread badge in $region" }
                clear()
                var level = full
                while (level >= full * 0.98f) {
                    awaitFrame()
                    level = brightness()
                }
                check(level > 0) { "The unread badge disappeared before reversal" }
                reverse()
            }
        }
    }

    /** Check the settled pixels separately from the controller's authoritative unread count. */
    fun assertVisible(visible: Boolean) {
        val level = runBlocking(Dispatchers.Main.immediate) { withTimeout(3_000L) { brightness() } }
        assertTrue(
            "Unread badge level $level of $full, visible=$visible",
            if (visible) level >= full * 0.9f else level == 0,
        )
    }

    private suspend fun brightness(): Int {
        val status =
            suspendCancellableCoroutine<Int> { continuation ->
                PixelCopy.request(window, region, sample, { continuation.resume(it) }, handler)
            }
        check(status == PixelCopy.SUCCESS) { "Badge PixelCopy failed with status $status" }
        sample.getPixels(pixels, 0, sample.width, 0, 0, sample.width, sample.height)
        return pixels.maxOf { Color.red(it) }
    }
}
