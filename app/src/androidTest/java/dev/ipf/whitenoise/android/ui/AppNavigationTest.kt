package dev.ipf.whitenoise.android.ui

import android.content.Context
import android.os.SystemClock
import android.view.inspector.WindowInspector
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isForConversation
import dev.ipf.whitenoise.android.ui.account.AccountAvatarButton
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_HEAD_INPUT_GATE_MILLIS
import dev.ipf.whitenoise.android.ui.chats.CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS
import dev.ipf.whitenoise.android.ui.common.GLOBAL_TRANSIENT_NOTICE_TAG
import dev.ipf.whitenoise.android.ui.common.LoadingScreen
import dev.ipf.whitenoise.android.ui.common.LocalTopNoticeHost
import dev.ipf.whitenoise.android.ui.common.STARTUP_LOADING_TEST_TAG
import dev.ipf.whitenoise.android.ui.common.StartupLoadingScreen
import dev.ipf.whitenoise.android.ui.common.TopNoticeHost
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShell
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Shell navigation on a real device: avatar entry, startup and loading surfaces, and conversation routing. */
@PullRequestDeviceSmoke
class AppNavigationTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** The first visible list of the newly selected account must accept the first real row tap. */
    @Test
    fun firstTargetFrameTakesTheFirstChatTap() {
        QuickAccountSwitchScenario(composeRule).exerciseFirstTap(usePicker = false)
    }

    /** The long-press picker hands off its first ready row through the same chat-list shell. */
    @Test
    fun firstPickerFrameTakesTheFirstChatTap() {
        QuickAccountSwitchScenario(composeRule).exerciseFirstTap(usePicker = true)
    }

    /** A folder selected on the source account must never filter the destination's first frame. */
    @Test
    fun pickerFromArchivedOpensActiveChatOnFirstFrame() {
        QuickAccountSwitchScenario(composeRule).exerciseFirstTap(usePicker = true, fromArchived = true)
    }

    /** The account avatar is the settings entry: monogram shown, no drawer affordance, one click opens settings. */
    @Test
    fun avatarButtonOpensSettingsWithoutDrawerNavigation() {
        var settingsClicks = 0

        composeRule.setContent {
            WhiteNoiseTheme {
                AccountAvatarButton(
                    title = "Ada Lovelace",
                    seed = "ada",
                    pictureUrl = null,
                    size = 40.dp,
                    onClick = { settingsClicks += 1 },
                )
            }
        }

        composeRule.onNodeWithContentDescription("Open navigation").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open settings", substring = true).assertIsDisplayed()
        // The prototype's monogram is a single glyph, so "Ada Lovelace" reads "A".
        composeRule.onNodeWithText("A").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Open settings", substring = true).performClick()
        composeRule.runOnIdle { assertEquals(1, settingsClicks) }
    }

    /** Without unread, the avatar description names only the settings action and the account. */
    @Test
    fun avatarWithoutUnreadDoesNotAnnounceUnread() {
        composeRule.setContent {
            WhiteNoiseTheme {
                AccountAvatarButton(
                    title = "Ada Lovelace",
                    seed = "ada",
                    pictureUrl = null,
                    size = 40.dp,
                    onClick = {},
                    showUnreadDot = false,
                )
            }
        }

        composeRule.onNodeWithContentDescription("Open settings", substring = true).assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription("This account has unread messages", substring = true)
            .assertDoesNotExist()
    }

    /** With unread, the avatar description announces that this account has unread messages. */
    @Test
    fun avatarWithUnreadAnnouncesThisAccountUnread() {
        composeRule.setContent {
            WhiteNoiseTheme {
                AccountAvatarButton(
                    title = "Ada Lovelace",
                    seed = "ada",
                    pictureUrl = null,
                    size = 40.dp,
                    onClick = {},
                    showUnreadDot = true,
                )
            }
        }

        composeRule
            .onNodeWithContentDescription("This account has unread messages", substring = true)
            .assertIsDisplayed()
    }

    /** Settings top bar returns to chat list with back link. */
    @Test
    fun settingsTopBarReturnsToChatListWithBackLink() {
        var backClicks = 0

        composeRule.setContent {
            WhiteNoiseTheme {
                WhiteNoiseTopBar(title = "Settings", onBack = { backClicks += 1 })
            }
        }

        composeRule.onNodeWithText("Settings").assertIsDisplayed()
        composeRule.onNodeWithText("Chats").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Open navigation").assertDoesNotExist()

        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        composeRule.runOnIdle { assertEquals(1, backClicks) }
    }

    /** The bare loading screen carries no branding copy or logo. */
    @Test
    fun loadingScreenHasNoBrandingText() {
        // LoadingScreen is a bare centered spinner — no branding text. Its visual
        // rendering is covered by the Roborazzi screenshot pilot; this just guards
        // that stray branding copy doesn't creep back onto it.
        composeRule.setContent {
            WhiteNoiseTheme {
                LoadingScreen()
            }
        }

        composeRule.onNodeWithText("Loading White Noise").assertDoesNotExist()
        composeRule.onNodeWithText("Starting Marmot").assertDoesNotExist()
        composeRule.onNodeWithText("White Noise").assertDoesNotExist()
        composeRule.onNodeWithText("Starting securely…").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("White Noise logo").assertDoesNotExist()
    }

    /** The startup page is a spinner with one status line: no logo or branding copy. */
    @Test
    fun startupLoadingScreenShowsProgressMessageWithoutBranding() {
        composeRule.setContent {
            WhiteNoiseTheme {
                StartupLoadingScreen()
            }
        }

        composeRule.onNodeWithTag(STARTUP_LOADING_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithText("Starting White Noise…").assertIsDisplayed()
        composeRule.onNodeWithText("Starting securely…").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("White Noise logo").assertDoesNotExist()
    }

    /** A group's confirmation stays inside its own conversation and never shifts the visible one's header. */
    @Test
    fun groupConfirmationStaysInsideItsOriginatingConversationWithoutMovingHeader() {
        val appState = appState()
        composeRule.setContent {
            WhiteNoiseTheme {
                MainShell(appState = appState)
            }
        }
        val chatsController = awaitAttachedChatsController(appState)
        composeRule.runOnIdle {
            seedGroup(chatsController, GROUP_A, GROUP_A_NAME, activity = 2uL)
            seedGroup(chatsController, GROUP_B, GROUP_B_NAME, activity = 1uL)
        }
        composeRule.waitForIdle()

        openConversation(GROUP_A_NAME)

        val deliverGroupAResult = CompletableDeferred<Unit>()
        composeRule.runOnIdle {
            appState.launchMutation {
                deliverGroupAResult.await()
                appState.presentConversationTransient(
                    accountRef = ACCOUNT_REF,
                    groupIdHex = GROUP_A,
                    title = AppText.Plain(NOTICE_TEXT),
                )
            }
        }

        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        awaitChatList()
        openConversation(GROUP_B_NAME)
        val headerBefore = composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot

        composeRule.runOnIdle { deliverGroupAResult.complete(Unit) }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            appState.transientNotice?.isForConversation(ACCOUNT_REF, GROUP_A) == true
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(NOTICE_TEXT).assertDoesNotExist()
        val headerAfter =
            composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals(headerBefore, headerAfter)
    }

    /** A global confirmation follows navigation and leaves the Settings profile row steady and tappable. */
    @Test
    fun globalConfirmationKeepsSettingsProfileRowSteadyAndTappable() {
        val appState = appState()
        // This shell fixture has no native profile to encode for the Share & connect QR.
        appState.profiles.npubs.put(ACCOUNT_ID, ACCOUNT_NPUB)
        val noticeHost = TopNoticeHost(SnackbarHostState(), notice = { appState.transientNotice })
        composeRule.setContent {
            CompositionLocalProvider(LocalTopNoticeHost provides noticeHost) {
                WhiteNoiseTheme {
                    MainShell(appState = appState)
                }
            }
        }
        awaitAttachedChatsController(appState)

        val settingsEntry = composeRule.onNodeWithContentDescription("Open settings", substring = true)
        val profile = composeRule.onNodeWithTag("settings.active_profile")
        settingsEntry.performClick()
        val originalProfileBounds = profile.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
        settingsEntry.assertIsDisplayed()

        composeRule.runOnIdle {
            appState.presentTransient(AppText.Plain(GLOBAL_NOTICE_TEXT))
        }
        settingsEntry.performClick()

        val notice = composeRule.onNodeWithTag(GLOBAL_TRANSIENT_NOTICE_TAG).assertIsDisplayed()
        val noticeBounds = notice.fetchSemanticsNode().boundsInRoot
        val title = composeRule.onNodeWithText("Settings").fetchSemanticsNode().boundsInRoot
        val profileBounds =
            profile
                .assertIsDisplayed()
                .assertHasClickAction()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue("the bubble sits below the Settings bar", title.bottom <= noticeBounds.top)
        assertEquals(originalProfileBounds, profileBounds)

        val touch = noticeBounds.center
        assertTrue("the touch passes through the bubble to the profile row", profileBounds.contains(touch))
        profile.performTouchInput { click(touch - profileBounds.topLeft) }
        composeRule.onNodeWithTag("share_connect.screen").assertIsDisplayed()
    }

    /** The actual shell admits one focused editor and real IME; explicit close resets the query before re-entry. */
    @Test
    fun actualSearchCloseAndReentryKeepOneEditorAndExistingClearPolicy() {
        val appState = appState()
        composeRule.setContent { WhiteNoiseTheme { MainShell(appState = appState) } }
        val controller = awaitAttachedChatsController(appState)
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.chat_list_search_open)).performClick()
            composeRule.onAllNodes(hasSetTextAction()).assertCountEquals(1)
            composeRule.onNodeWithTag("chats.searchField").assertIsFocused().performTextInput("local query")
            composeRule.waitUntil(timeoutMillis = 10_000) { realImeVisible() }
            assertEquals(
                "local query",
                composeRule
                    .onNodeWithTag("chats.searchField")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.EditableText]
                    .text,
            )
            composeRule.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
            composeRule.onNodeWithTag("chats.searchField").assertDoesNotExist()
            composeRule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
            composeRule.onNodeWithContentDescription(context.getString(R.string.chat_list_search_open)).performClick()
            composeRule.onAllNodes(hasSetTextAction()).assertCountEquals(1)
            composeRule.onNodeWithTag("chats.searchField").assertIsFocused()
            assertEquals(
                "closing search deliberately clears its query",
                "",
                composeRule
                    .onNodeWithTag("chats.searchField")
                    .fetchSemanticsNode()
                    .config[SemanticsProperties.EditableText]
                    .text,
            )
        } finally {
            composeRule.runOnIdle { controller.onCleared() }
        }
    }

    /** The real Appearance route keeps readability simulations local and Reset restores its inherited text layout. */
    @Test
    fun actualAppearanceSampleResetsWithoutChangingAppOrSystemPreferences() {
        val appState = appState()
        val appFont = appState.appFont
        val appScale = appState.fontScale
        val appTheme = appState.themeMode
        val systemScale = context.resources.configuration.fontScale
        val systemDirection = context.resources.configuration.layoutDirection
        composeRule.setContent { WhiteNoiseTheme { MainShell(appState = appState) } }
        val controller = awaitAttachedChatsController(appState)
        try {
            composeRule.onNodeWithContentDescription("Open settings", substring = true).performClick()
            composeRule.onNodeWithText(context.getString(R.string.appearance)).performScrollTo().performClick()
            // The preview starts collapsed; expand it so its switches and sample exist.
            composeRule
                .onNodeWithTag("settings.list")
                .performScrollToNode(hasTestTag("appearance.accessibility.preview"))
            composeRule
                .onNodeWithText(context.getString(R.string.appearance_accessibility_preview))
                .performScrollTo()
                .performClick()
            val initial = appearanceSampleLayout().layoutInput
            // Compose's text input retains a live Density; snapshot its value before changing the preview.
            val initialFontScale = initial.density.fontScale
            val initialDirection = initial.layoutDirection
            composeRule
                .onNodeWithText(context.getString(R.string.appearance_preview_rtl))
                .performScrollTo()
                .performClick()
            composeRule
                .onNodeWithText(context.getString(R.string.appearance_preview_large_text))
                .performScrollTo()
                .performClick()
            val simulated = appearanceSampleLayout().layoutInput
            assertEquals(initialFontScale * 2f, simulated.density.fontScale)
            assertEquals(androidx.compose.ui.unit.LayoutDirection.Rtl, simulated.layoutDirection)
            composeRule
                .onNodeWithText(context.getString(R.string.appearance_preview_reset))
                .performScrollTo()
                .performClick()
            val restored = appearanceSampleLayout().layoutInput
            assertEquals(initialFontScale, restored.density.fontScale)
            assertEquals(initialDirection, restored.layoutDirection)
            composeRule.runOnIdle {
                assertEquals(appFont, appState.appFont)
                assertEquals(appScale, appState.fontScale)
                assertEquals(appTheme, appState.themeMode)
                assertEquals(systemScale, context.resources.configuration.fontScale)
                assertEquals(systemDirection, context.resources.configuration.layoutDirection)
            }
        } finally {
            composeRule.runOnIdle { controller.onCleared() }
        }
    }

    /** Reads actual sample text metrics after scrolling the production Appearance screen to it. */
    private fun appearanceSampleLayout(): TextLayoutResult {
        composeRule.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("appearance.accessibility.preview"))
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNode(
                hasText(context.getString(R.string.font_size_sample_received)) and
                    hasAnyAncestor(hasTestTag("appearance.accessibility.sample")),
                useUnmergedTree = true,
            ).performScrollTo()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    /** Observes the actual focused Android window instead of inferring keyboard visibility from focus alone. */
    private fun realImeVisible(): Boolean =
        composeRule.runOnUiThread {
            WindowInspector.getGlobalWindowViews().any { view ->
                view.hasWindowFocus() &&
                    ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** One running local account with no engine behind it, enough for the shell to compose. */
    private fun appState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(DiscardedDrafts),
            accountIdHexResolver = { ACCOUNT_ID },
            accounts =
                listOf(
                    AccountSummaryFfi(
                        label = ACCOUNT_REF,
                        accountIdHex = ACCOUNT_ID,
                        localSigning = true,
                        externalSigning = false,
                        signedOut = false,
                        running = true,
                        unlinked = false,
                    ),
                ),
            activeAccountRef = ACCOUNT_REF,
        )

    /** Waits until the shell has bound a chats controller to the test account and it has finished loading. */
    private fun awaitAttachedChatsController(appState: WhiteNoiseAppState): ChatsController {
        var controller: ChatsController? = null
        composeRule.waitUntil(timeoutMillis = 5_000) {
            controller = appState.chatsController
            controller?.boundAccountRef == ACCOUNT_REF && controller?.isLoading == false
        }
        return requireNotNull(controller)
    }

    /**
     * Taps a chat row until its conversation renders. Seeding promotes a new list head, which closes
     * row input for the head-reorder and row-placement gate windows while the row stays semantically
     * enabled (a disabled ListItem would flash grey), so `isEnabled()` no longer tells when a tap lands.
     * Both gates count down on the compose clock, which only moves while the test waits, so the clock is
     * advanced past the longest window before each tap.
     */
    private fun openConversation(name: String) {
        val deadline = SystemClock.uptimeMillis() + OPEN_CONVERSATION_TIMEOUT_MS
        while (!conversationOpen()) {
            check(SystemClock.uptimeMillis() < deadline) { "Tapping $name never opened its conversation" }
            composeRule.mainClock.advanceTimeBy(CHAT_LIST_HEAD_INPUT_GATE_MILLIS + CHAT_LIST_ROW_PLACEMENT_MAX_MILLIS)
            composeRule.waitForIdle()
            composeRule.onAllNodes(hasText(name)).onFirst().performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
        composeRule.onAllNodes(hasText(name)).onFirst().assertIsDisplayed()
    }

    /** Waits for the conversation to leave so the next row tap targets the list, not the exiting header. */
    private fun awaitChatList() {
        composeRule.waitUntil(timeoutMillis = OPEN_CONVERSATION_TIMEOUT_MS) { !conversationOpen() }
    }

    /** Whether a conversation header is composed, i.e. a conversation route is on screen. */
    private fun conversationOpen(): Boolean {
        val headers = composeRule.onAllNodes(hasTestTag(CONVERSATION_TOP_BAR_TAG)).fetchSemanticsNodes()
        return headers.isNotEmpty()
    }

    /** Applies one synthetic chat-list row so the list shows a group without an engine. */
    private fun seedGroup(
        controller: ChatsController,
        groupId: String,
        name: String,
        activity: ULong,
    ) = controller.applyChatListRow(chatRow(groupId, name, activity))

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

    /** Draft persistence that keeps nothing, so the test never touches real storage. */
    private object DiscardedDrafts : DraftPersistence {
        /** No drafts are ever restored. */
        override fun read(): Map<String, String> = emptyMap()

        /** Writes are dropped. */
        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "alice"
        val ACCOUNT_ID = "a0".repeat(32)
        const val ACCOUNT_NPUB = "npub15zs2pg9q5zs2pg9q5zs2pg9q5zs2pg9q5zs2pg9q5zs2pg9q5zsqun85q9"
        val GROUP_A = "c2".repeat(32)
        val GROUP_B = "c3".repeat(32)
        const val GROUP_A_NAME = "Group A"
        const val GROUP_B_NAME = "Group B"
        const val NOTICE_TEXT = "Admin added"
        const val GLOBAL_NOTICE_TEXT = "Notifications enabled"
        const val OPEN_CONVERSATION_TIMEOUT_MS = 5_000L
    }
}
