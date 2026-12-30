package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.CATCH_UP_WITH_ID_METHOD
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PrivateKeyReminderStage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.noChatRowActions
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.screenshot.ShotsRobolectricTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Visual contract for #3579 on the mounted production chat list: the pinned section comes first, one
 * divider follows the last pin, and a pending invite heads the unpinned rows. The ordering itself is
 * gated by [ChatListInvitePinnedSectionCoverageTest]; these baselines pin how the mixed section reads.
 * The same mounted list also pins the reminder to save the private key above the rows (#4279).
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
@OptIn(ExperimentalCoroutinesApi::class)
class ChatListInvitePinnedSectionScreenshotTest : ShotsRobolectricTest() {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = TestScope()
    private var fixture: InvitePinnedFixture? = null

    @get:Rule val clock = ShotsClockRule()

    @After fun close() {
        rule.runOnIdle { fixture?.controller?.onCleared() }
        scope.cancel()
    }

    /** Light theme: two pins, the divider, then the invite ahead of the ordinary rows. */
    @Test fun invitePinnedSectionLight() = capture("chat_list_invite_pinned_section_light")

    /** Dark theme keeps the pins, divider and invite legible against the dark list. */
    @Test fun invitePinnedSectionDark() = capture("chat_list_invite_pinned_section_dark", dark = true)

    /** AMOLED keeps the same section boundary on the pure-black list. */
    @Test fun invitePinnedSectionAmoled() =
        capture(
            "chat_list_invite_pinned_section_amoled",
            dark = true,
            amoled = true,
        )

    /** RTL at 200% text mirrors the rows while the divider stays between the pins and the invite. */
    @Test fun invitePinnedSectionLargeFontRtl() =
        capture(
            "chat_list_invite_pinned_section_large_font_rtl",
            rtl = true,
            fontScale = 2f,
        )

    /** Same Chats fixture as [invitePinnedSectionAmoled], with the new Inbox warning. */
    @Test fun inboxWarningAmoled() =
        capture(
            "chat_list_relay_inbox_warning_amoled",
            dark = true,
            amoled = true,
            criticalRelays = true,
        )

    /** A changed but usable relay list gets its own warning in the same Chats layout. */
    @Test fun relayListChangedLight() = capture("chat_list_relay_list_changed_light", changedRelays = true)

    /** The warning and action fit at twice the font size in the RTL layout. */
    @Test fun inboxWarningLargeFontRtl() =
        capture(
            "chat_list_relay_inbox_warning_large_font_rtl",
            rtl = true,
            fontScale = 2f,
            criticalRelays = true,
        )

    /** Light theme: a Sign up account with chats sees the save-key reminder above its rows. */
    @Test fun privateKeyReminderLight() = captureReminder("light")

    /** AMOLED keeps the reminder outlined on pure black instead of a grey card. */
    @Test fun privateKeyReminderAmoled() = captureReminder("amoled", dark = true, amoled = true)

    /** RTL at 200% text wraps the reminder and keeps both actions on screen. */
    @Test fun privateKeyReminderLargeFontRtl() = captureReminder("large_font_rtl", rtl = true, fontScale = 2f)

    /** The banner can scroll to both actions while Chats keeps its own viewport. */
    @Test
    @Config(qualifiers = "en-w360dp-h320dp-mdpi")
    fun privateKeyReminderLeavesRoomForChatsInAShortWindow() {
        var saveRequests = 0
        val context = ApplicationProvider.getApplicationContext<Context>()
        mount(dark = false, amoled = false, rtl = true, fontScale = 2f, recordSignUp = true) { saveRequests++ }
        rule.onNodeWithTag("chat.row.$PIN_0").assertIsDisplayed()
        rule
            .onNodeWithText(context.getString(R.string.private_key_reminder_save))
            .performScrollTo()
            .assertIsDisplayed()
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_SAVE_TAG).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1, saveRequests) }
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG).performScrollTo().performClick()
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_TAG).assertDoesNotExist()
    }

    /** At 1.0x text in a short window, the full explanation, both actions, and chats remain reachable. */
    @Test
    @Config(qualifiers = "en-w360dp-h320dp-mdpi")
    fun privateKeyReminderAtNormalTextStaysUnclippedInAShortWindow() {
        var saveRequests = 0
        val context = ApplicationProvider.getApplicationContext<Context>()
        mount(dark = false, amoled = false, rtl = false, fontScale = 1f, recordSignUp = true) { saveRequests++ }
        rule.onNodeWithTag("chat.row.$PIN_0").assertIsDisplayed()
        rule
            .onNodeWithText(context.getString(R.string.private_key_reminder_body))
            .performScrollTo()
            .assertIsDisplayed()
        rule
            .onNodeWithText(context.getString(R.string.private_key_reminder_save))
            .performScrollTo()
            .assertIsDisplayed()
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_SAVE_TAG).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1, saveRequests) }
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG).performScrollTo().performClick()
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_TAG).assertDoesNotExist()
    }

    private fun capture(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        criticalRelays: Boolean = false,
        changedRelays: Boolean = false,
    ) {
        var reviews = 0
        val model =
            mount(dark, amoled, rtl, fontScale, relayNotice = {
                ChatRelayWarningBanner(criticalRelays, changedRelays) { reviews++ }
            })
        val invite = chatRow(INVITE).copy(title = INVITE_TITLE, activitySortAt = NEWEST, pendingConfirmation = true)
        model.rows[INVITE] = invite
        rule.runOnIdle { model.controller.applyChatListRow(invite) }
        settle()
        rule.onAllNodesWithTag(CHAT_LIST_PINNED_BOUNDARY_TAG).assertCountEquals(1)
        listOf(PIN_0, PIN_1, INVITE).forEach { rule.onNodeWithTag("chat.row.$it").assertIsDisplayed() }
        rule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        if (criticalRelays || changedRelays) {
            rule.onNodeWithTag("chats.relay.review").assertIsDisplayed().performClick()
            rule.runOnIdle { assertEquals(1, reviews) }
        }
    }

    /**
     * Mounts the list for an account created by Sign up on this device and records the reminder above the rows. Save
     * key asks the shell to open Profile keys; Not now hides the reminder for this account.
     */
    private fun captureReminder(
        variant: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
    ) {
        var saveRequests = 0
        val model = mount(dark, amoled, rtl, fontScale, recordSignUp = true) { saveRequests++ }
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_TAG).assertIsDisplayed()
        listOf(PIN_0, PIN_1).forEach { rule.onNodeWithTag("chat.row.$it").assertIsDisplayed() }
        rule.onRoot().captureRoboImage("src/test/snapshots/chat_list_private_key_reminder_$variant.png")
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_SAVE_TAG).performClick()
        rule.runOnIdle { assertEquals(1, saveRequests) }
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_NOT_NOW_TAG).performClick()
        rule.onNodeWithTag(PRIVATE_KEY_REMINDER_TAG).assertDoesNotExist()
        rule.runOnIdle {
            assertEquals(PrivateKeyReminderStage.Dismissed, model.state.privateKeyReminders.stage(ACCOUNT_ID))
        }
    }

    private fun mount(
        dark: Boolean,
        amoled: Boolean,
        rtl: Boolean,
        fontScale: Float,
        recordSignUp: Boolean = false,
        relayNotice: @Composable () -> Unit = {},
        onSavePrivateKey: (() -> Unit)? = null,
    ): InvitePinnedFixture {
        val model = InvitePinnedFixture(scope).also { fixture = it }
        if (recordSignUp) model.state.privateKeyReminders.recordSignUp(ACCOUNT_ID)
        rule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale, rtl = rtl) {
                ChatsScreen(
                    model.state,
                    model.controller,
                    {},
                    { _, _, _, _ -> },
                    onSavePrivateKey = onSavePrivateKey,
                    relayNotice = relayNotice,
                )
            }
        }
        settle()
        return model
    }

    private fun settle() {
        repeat(2) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
    }

    private class InvitePinnedFixture(
        scope: TestScope,
    ) {
        val rows = ConcurrentHashMap<String, ChatListRowFfi>()
        val state: WhiteNoiseAppState
        val controller: ChatsController

        init {
            rows[PIN_0] =
                chatRow(PIN_0).copy(title = "Family", activitySortAt = 10uL, pinned = true, pinnedPosition = 0u)
            rows[PIN_1] =
                chatRow(PIN_1).copy(
                    title = "Weekend hikers",
                    activitySortAt = 900uL,
                    pinned = true,
                    pinnedPosition = 1u,
                )
            ORDINARY.forEachIndexed { index, (id, title) ->
                rows[id] = chatRow(id).copy(title = title, activitySortAt = 800uL - index.toULong())
            }
            val context = ApplicationProvider.getApplicationContext<Context>()
            state =
                WhiteNoiseAppState(
                    context = context,
                    draftStore = DraftStore.forContext(context),
                    accountIdHexResolver = { ACCOUNT_ID },
                    accounts = listOf(ShotsFixtures.account(ACCOUNT, ACCOUNT_ID)),
                    activeAccountRef = ACCOUNT,
                    initialMarmotRuntime = AppMarmotRuntime("invite-pinned-screenshot", native()),
                    marmotIoDispatcher = StandardTestDispatcher(scope.testScheduler),
                )
            state.liveSubscriptionOverrides.chatList =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, _ -> error("unused window") },
                    openChats = { _, _ -> error("unused groups") },
                    presentedChatList = { _, _ -> rows.values.map(::presented) },
                    presentedRowByGroup = { _, id -> rows[id.lowercase()]?.let(::presented) },
                )
            controller =
                ChatsController(
                    appState = state,
                    initialAccountRef = ACCOUNT,
                    memberSnapshotLoader = { _, _ -> emptyList() },
                )
            controller.setChatListVisible(false)
            rows.values.forEach(controller::applyChatListRow)
            controller.setChatListVisible(true)
        }

        /** The presented row for [value], titled by its row title, with the ordinary row actions. */
        private fun presented(value: ChatListRowFfi): PresentedChatRowFfi {
            val base = presentedRow(value.groupIdHex)
            return base.copy(
                row = value,
                presentation = base.presentation.copy(title = PresentationTextFfi.Literal(value.title)),
                actions = noChatRowActions().copy(canPin = true, canUnpin = true, canMarkRead = true),
            )
        }

        /** The native runtime: row reads only; any other call fails loudly. */
        private fun native(): MarmotInterface =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "chatListRow" -> rows[(args!![1] as String).lowercase()]
                    "listMedia" -> emptyList<Any>()
                    "catchUpAccounts", CATCH_UP_WITH_ID_METHOD, "catchUpAccountsWithId" -> 0UL
                    "toString" -> "InvitePinnedScreenshotNative"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> error("Unexpected invite-pinned native call: ${method.name}")
                }
            } as MarmotInterface
    }
}

private const val ACCOUNT = "invite-pinned-screenshot-account"
private val ACCOUNT_ID = "c8".repeat(32)
private const val NEWEST = 5_000uL
private const val INVITE_TITLE = "Book club"
private val PIN_0 = "%032x".format(0xf000)
private val PIN_1 = "%032x".format(0xf001)
private val INVITE = "%032x".format(0xf100)
private val ORDINARY =
    listOf("Design review", "Climbing partners", "Neighbours").mapIndexed { index, title ->
        "%032x".format(0xf200 + index) to title
    }
