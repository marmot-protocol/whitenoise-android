package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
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
import dev.ipf.whitenoise.android.ui.settings.SettingsRecording
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy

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
        scene.tap(By.desc(scene.string(R.string.scroll_to_top)))
        scene.hold(tag(DEEP_INDEX + 1))
        assertHead(DEEP_INDEX + 1)
    }

    /** Keep the same lazy key through emphasis, an interrupted fade and a complete removal. */
    @Test
    fun unreadCountReversesAnExitBeforeClearing() {
        val scene = mount()
        publish(row(BADGE_INDEX, unread = 4uL))
        scene.hold(tag(BADGE_INDEX))
        publish(row(BADGE_INDEX, unread = 0uL))
        val exitStarted = SystemClock.uptimeMillis()
        SystemClock.sleep(64L)
        publish(row(BADGE_INDEX, unread = 1uL))
        assertTrue("The unread update missed the exit", SystemClock.uptimeMillis() - exitStarted < 120L)
        scene.hold(tag(BADGE_INDEX))
        publish(row(BADGE_INDEX, unread = 0uL))
        scene.hold(tag(BADGE_INDEX))
        publish(row(BADGE_INDEX, unread = 3uL))
        scene.hold(tag(BADGE_INDEX))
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
        assertTrue(scene.device.pressBack())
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
        scene.tap(pin)
        scene.hold(tag(0))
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
                ChatsScreen(
                    appState = state,
                    controller = controller,
                    onOpenSettings = {},
                    onOpenGroup = { _, _, _, _ -> error("The gesture must stay on the list") },
                    searchViewport = viewport,
                )
            }
        scene.hold(tag(0))
        assertHead(0)
        return scene
    }

    private fun publish(next: ChatListRowFfi) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            chats.applyChatListRow(next)
            chats.recompute(false)
            val item = chats.items.single { it.id == next.groupIdHex }
            assertEquals(next.unreadCount, item.effectiveUnreadCount(ACCOUNT_ID))
            assertEquals(next.hasUnread, item.effectiveHasUnread(ACCOUNT_ID))
        }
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
        SystemClock.sleep(480L)
        val deep = list.firstVisibleItemIndex
        assertTrue("Held selection did not scroll toward later chats", deep > 1)
        moveTo(bounds.top + 24f)
        SystemClock.sleep(950L)
        assertTrue("The reversed selection did not scroll back", list.firstVisibleItemIndex < deep)
        send(MotionEvent.ACTION_UP)
        released = true
    } finally {
        if (!released) send(MotionEvent.ACTION_CANCEL)
    }
}
