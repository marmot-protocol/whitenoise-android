package dev.ipf.whitenoise.android.ui.navigation

import android.os.Looper
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.SavedStateHandle
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.chatTitle
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.common.LocalWindowLayout
import dev.ipf.whitenoise.android.ui.common.WindowLayout
import dev.ipf.whitenoise.android.ui.screenshot.ShotsClockRule
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Rule
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The tablet chat layout: the list beside an empty pane, then beside an open chat (#3685), and the
 * list-favoring split on a phone held horizontally (#3866). The light phone captures add a camera cutout
 * on the list's edge, so incoming messages must still start next to the divider. The exchange captures
 * open a chat with long incoming and outgoing messages, showing where bubbles wrap, that the header
 * has no back arrow beside the list, and the centred reading column on a desktop-sized window.
 */
@Config(qualifiers = "en-w1280dp-h800dp-mdpi")
class TwoPaneChatLayoutScreenshotTest : ShotsComposeV2Test() {
    /** Pins dates and times to UTC, so baselines match on CI and on any developer's machine. */
    @get:Rule val clock = ShotsClockRule()

    @Test fun listBesideEmptyPaneLight() = capture(darkTheme = false, openChat = false, name = "two_pane_empty_light")

    @Test fun listBesideEmptyPaneDark() = capture(darkTheme = true, openChat = false, name = "two_pane_empty_dark")

    @Test fun listBesideOpenChatLight() = capture(darkTheme = false, openChat = true, name = "two_pane_open_chat_light")

    @Test fun listBesideOpenChatDark() = capture(darkTheme = true, openChat = true, name = "two_pane_open_chat_dark")

    /** Golden: phone landscape with an open chat and a start-edge cutout, light theme. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun phoneLandscapeOpenChatLight() {
        capture(
            darkTheme = false,
            openChat = true,
            name = "two_pane_phone_landscape_light",
            window = PHONE,
            cutout = Insets.of(CUTOUT_PX, 0, 0, 0),
        )
    }

    /** Golden: phone landscape with an open chat, dark theme. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun phoneLandscapeOpenChatDark() {
        capture(darkTheme = true, openChat = true, name = "two_pane_phone_landscape_dark", window = PHONE)
    }

    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w960dp-h432dp-mdpi")
    fun phoneLandscapeOpenChatRtl() {
        capture(darkTheme = true, openChat = true, name = "two_pane_phone_landscape_rtl", window = PHONE)
    }

    /** Golden: phone landscape with no chat open and large text. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun phoneLandscapeEmptyPaneLargeText() {
        RuntimeEnvironment.setFontScale(LARGE_FONT_SCALE)
        try {
            capture(darkTheme = true, openChat = false, name = "two_pane_phone_landscape_large_text", window = PHONE)
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    /** Golden: a tablet's conversation beside the list, with long messages and no header back arrow. */
    @Test fun tabletExchange() = captureExchange("two_pane_exchange_tablet_light", TABLET)

    /** Golden: a phone held horizontally with a camera cutout beside the list. */
    @Test
    @Config(qualifiers = "en-w915dp-h412dp-mdpi")
    fun phoneLandscapeExchange() {
        captureExchange("two_pane_exchange_phone_cutout_light", NARROW_PHONE, Insets.of(CUTOUT_PX, 0, 0, 0))
    }

    /** Golden: the same phone right to left, where the list and its cutout sit on the right. */
    @Test
    @Config(qualifiers = "ar-rEG-ldrtl-w915dp-h412dp-mdpi")
    fun phoneLandscapeExchangeRtl() {
        captureExchange("two_pane_exchange_phone_cutout_rtl", NARROW_PHONE, Insets.of(0, 0, CUTOUT_PX, 0))
    }

    /** Golden: an unfolded book-style foldable held in landscape. */
    @Test
    @Config(qualifiers = "en-w841dp-h701dp-mdpi")
    fun unfoldedLandscapeExchange() {
        captureExchange("two_pane_exchange_foldable_landscape_light", DpSize(841.dp, 701.dp))
    }

    /** Golden: an unfolded book-style foldable in portrait, at the narrowest proportional list. */
    @Test
    @Config(qualifiers = "en-w673dp-h841dp-mdpi")
    fun unfoldedPortraitExchange() {
        captureExchange("two_pane_exchange_foldable_portrait_dark", DpSize(673.dp, 841.dp), darkTheme = true)
    }

    /** Golden: a desktop-sized window centres the transcript and composer in one reading column. */
    @Test
    @Config(qualifiers = "en-w1920dp-h1080dp-mdpi")
    fun desktopExchange() = captureExchange("two_pane_exchange_desktop_light", DpSize(1920.dp, 1080.dp))

    /** Golden: a phone held horizontally with the divider at the end, so the chat list fills the window (#6449). */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun chatListOnlyLight() = captureStop("two_pane_stop_list_light", ChatPaneStop.ListOnly)

    /** Golden: the chat list on its own in the dark theme. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun chatListOnlyDark() = captureStop("two_pane_stop_list_dark", ChatPaneStop.ListOnly, darkTheme = true)

    /** Golden: both panes with the handle on the divider between them. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun bothPanesLight() = captureStop("two_pane_stop_both_light", ChatPaneStop.Both)

    /** Golden: both panes and the handle in the dark theme. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun bothPanesDark() = captureStop("two_pane_stop_both_dark", ChatPaneStop.Both, darkTheme = true)

    /** Golden: the divider at the start, so the chat fills the window and has its back arrow. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun chatOnlyLight() = captureStop("two_pane_stop_chat_light", ChatPaneStop.ConversationOnly)

    /** Golden: the chat on its own in the dark theme. */
    @Test
    @Config(qualifiers = PHONE_LANDSCAPE)
    fun chatOnlyDark() = captureStop("two_pane_stop_chat_dark", ChatPaneStop.ConversationOnly, darkTheme = true)

    /** Records an open chat with real messages on a phone held horizontally, with the divider at [stop]. */
    private fun captureStop(
        name: String,
        stop: ChatPaneStop,
        darkTheme: Boolean = false,
    ) = capture(darkTheme, openChat = true, name = name, window = PHONE, exchange = true, stop = stop)

    /** Records an open chat with a real message exchange in [window] as the baseline [name]. */
    private fun captureExchange(
        name: String,
        window: DpSize,
        cutout: Insets? = null,
        darkTheme: Boolean = false,
    ) = capture(darkTheme = darkTheme, openChat = true, name = name, window = window, cutout = cutout, exchange = true)

    /** Records the shell in [window] with the divider at [stop], maybe with a chat open and a cutout, as [name]. */
    private fun capture(
        darkTheme: Boolean,
        openChat: Boolean,
        name: String,
        window: DpSize = TABLET,
        cutout: Insets? = null,
        exchange: Boolean = false,
        stop: ChatPaneStop = ChatPaneStop.Both,
    ) {
        lateinit var view: View
        val fixture = if (exchange) wideExchangeFixture() else ReturnFixture()
        val mounted = mutableStateOf(true)
        val holder = MainShellStateHolder(fixture.appState, SavedStateHandle())
        val controller =
            holder.chatsController(ConversationTimelineTestIds.ACCOUNT_REF, fixture.appState.runtimeGeneration)
        fixture.appState.setAppInForeground(true)
        composeRule.setContent {
            view = LocalView.current
            if (mounted.value) {
                CompositionLocalProvider(LocalWindowLayout provides WindowLayout.fromSize(window)) {
                    WhiteNoiseTheme(darkTheme = darkTheme) {
                        MainShell(appState = fixture.appState, stateHolder = holder)
                    }
                }
            }
        }
        try {
            awaitCondition { controller.items.size == fixture.rows.size && !controller.isLoading }
            composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + 500L)
            composeRule.waitForIdle()
            if (openChat) openAndSettleChat(fixture, holder, exchange)
            if (stop != ChatPaneStop.Both) {
                composeRule.runOnIdle { holder.paneStops.chosen = stop }
                composeRule.mainClock.advanceTimeBy(1_000)
                composeRule.waitForIdle()
            }
            if (cutout != null) {
                composeRule.runOnUiThread {
                    val insets =
                        WindowInsetsCompat
                            .Builder()
                            .setInsets(WindowInsetsCompat.Type.displayCutout(), cutout)
                            .build()
                    ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
                }
                composeRule.waitForIdle()
            }
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        } finally {
            composeRule.runOnIdle {
                mounted.value = false
                holder.release()
            }
            composeRule.waitForIdle()
        }
    }

    /** Opens the fixture's target chat and waits until its transcript has rendered. */
    private fun openAndSettleChat(
        fixture: ReturnFixture,
        holder: MainShellStateHolder,
        exchange: Boolean,
    ) {
        val targetId = fixture.target.groupIdHex
        val row = "chat.row.$targetId"
        // A short phone window shows only the first rows; bring the target into view first.
        composeRule.onNodeWithTag("chats.list").performScrollToNode(hasTestTag(row))
        composeRule.onNodeWithTag(row).performClick()
        val groupName = conversationTimelineTestGroup().name
        // The settled empty pane includes the notice from the fixture's failed recovery read.
        awaitCondition {
            val conversation =
                fixture.appState.attachedConversationControllers().singleOrNull { it.group.groupIdHex == targetId }
                    ?: return@awaitCondition false
            val pageReady = conversation.hasPublishedAuthoritativeTimeline && conversation.error == null
            val metadataReady =
                !conversation.isLoading && conversation.group.name == groupName && conversation.groupRecoveryReadFailed
            holder.selectedChat.value?.id == targetId && pageReady && metadataReady
        }
        composeRule.mainClock.advanceTimeBy(1_000)
        awaitCondition { fixture.appState.chatTitle(ConversationTimelineTestIds.ACCOUNT_REF, targetId) == groupName }
        // An exchange's transcript must have drawn its rows; an empty fixture has none to wait for.
        if (exchange) {
            awaitCondition {
                composeRule
                    .onAllNodes(hasText(WIDE_EXCHANGE_OUTGOING, substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
        composeRule.waitForIdle()
    }

    private companion object {
        val TABLET = DpSize(1280.dp, 800.dp)
        val PHONE = DpSize(960.dp, 432.dp)
        val NARROW_PHONE = DpSize(915.dp, 412.dp)
        const val PHONE_LANDSCAPE = "en-w960dp-h432dp-mdpi"
        const val LARGE_FONT_SCALE = 1.3f

        /** A Pixel camera cutout in landscape, 59dp at mdpi. */
        const val CUTOUT_PX = 59
    }
}
