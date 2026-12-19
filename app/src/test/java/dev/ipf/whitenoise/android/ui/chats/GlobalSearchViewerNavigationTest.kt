package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.AccountAttachmentCursor
import dev.ipf.marmotkit.AccountAttachmentPageReadFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.search.GlobalSearchContentFilterSelection
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOpenRequest
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOwner
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerSessionState
import dev.ipf.whitenoise.android.ui.medialibrary.AccountAttachmentFixture
import dev.ipf.whitenoise.android.ui.medialibrary.AccountAttachmentReader
import dev.ipf.whitenoise.android.ui.medialibrary.accountEntry
import dev.ipf.whitenoise.android.ui.navigation.ConversationOpenContext
import dev.ipf.whitenoise.android.ui.navigation.MainShellGlobalSearchStateHolder
import dev.ipf.whitenoise.android.ui.navigation.ShellNavEvent
import dev.ipf.whitenoise.android.ui.navigation.ShellNavigator
import dev.ipf.whitenoise.android.ui.navigation.ShellRoute
import dev.ipf.whitenoise.android.ui.navigation.rememberMainShellGlobalSearchState
import dev.ipf.whitenoise.android.ui.navigation.searchOwner
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Search source ownership while media viewers stay open in either pane. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class GlobalSearchViewerNavigationTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = TestScope()
    private val mounted = mutableStateOf(true)
    private lateinit var search: MainShellGlobalSearchStateHolder
    private var fixture: OffWindowActionFixture? = null
    private val sourceOpens = mutableListOf<Pair<String, String>>()
    private val navigator = ShellNavigator()
    private val conversationSurface = ConversationSurfaceState()

    private val sourceSelection get() = search.viewport.selection

    /** Disposes the screen and its native test fixtures. */
    @After fun close() {
        rule.runOnIdle { mounted.value = false }
        rule.runOnIdle { fixture?.controller?.onCleared() }
        scope.cancel()
    }

    /** A source on a later refresh page still opens through the first tap. */
    @Test fun viewerKeepsTheSourceTapWhileItsGroupedLibraryRefreshes() {
        checkGroupedLibrarySourceTap(dismissViewer = false)
        assertEquals(listOf(ACTION_SURVIVOR to "message-1"), sourceOpens)
        assertEquals(GlobalSearchSelectedResult(ACTION_SURVIVOR, "message-1", 3), sourceSelection.selected)
    }

    /** Closing the viewer retires the tap even while its exit animation still has the photo. */
    @Test fun closingTheViewerCancelsItsPendingSourceTap() {
        checkGroupedLibrarySourceTap(dismissViewer = true)
        assertTrue(sourceOpens.isEmpty())
    }

    /** Exercises Go to message while new group media pushes the original slot past the first native page. */
    private fun checkGroupedLibrarySourceTap(dismissViewer: Boolean) {
        val model = prepared()
        val entry = accountEntry(1, group = ACTION_SURVIVOR, index = 3u)
        val newEntries = List(30) { accountEntry(it + 2, group = NEW_GROUP) }
        val extraEntries = if (dismissViewer) List(30) { accountEntry(it + 32, group = NEW_GROUP) } else emptyList()
        val reader = AccountAttachmentFixture(listOf(entry), size = newEntries.size)
        val refresh = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val laterPage = CompletableDeferred<Unit>()
        val releaseLater = CompletableDeferred<Unit>()
        model.attachmentReader =
            object : AccountAttachmentReader by reader {
                override suspend fun page(cursor: AccountAttachmentCursor?): AccountAttachmentPageReadFfi {
                    if (NEW_GROUP in model.attachmentQueries.last().groups) {
                        if (cursor == null) {
                            entered.complete(Unit)
                            refresh.await()
                            reader.rows = newEntries + extraEntries + entry
                        } else {
                            laterPage.complete(Unit)
                            releaseLater.await()
                        }
                    }
                    return reader.page(cursor)
                }
            }
        openSearch(
            GlobalSearchState(
                isOpen = true,
                chatTypeFilters = setOf(GlobalSearchChatType.GROUPS),
                contentFilterSelection =
                    GlobalSearchContentFilterSelection(setOf(GlobalSearchContentKind.IMAGES_VIDEO)),
            ),
        )
        val cardTag = "global.library.item.$ACTION_SURVIVOR.message-1#3"
        val card = rule.onNodeWithTag(cardTag)
        val more = rule.onNodeWithContentDescription(rule.activity.getString(R.string.more_options))
        try {
            awaitReads { rule.onAllNodesWithTag(cardTag).fetchSemanticsNodes().isNotEmpty() }
            card.assertIsDisplayed().performClick()
            rule.runOnIdle { model.controller.applyChatListRow(chatRow(NEW_GROUP)) }
            awaitReads { entered.isCompleted }
            card.assertDoesNotExist()
            more.assertIsDisplayed().performClick()
            rule.onNodeWithText(rule.activity.getString(R.string.shared_content_go_to_message)).performClick()
            refresh.complete(Unit)
            awaitReads { laterPage.isCompleted }
            more.assertIsDisplayed()
            assertTrue(sourceOpens.isEmpty())
            if (dismissViewer) {
                rule.mainClock.autoAdvance = false
                rule.onNodeWithContentDescription(rule.activity.getString(R.string.close)).performClick()
            }
            releaseLater.complete(Unit)
            if (dismissViewer) {
                repeat(4) {
                    ShadowLooper.idleMainLooper(25, TimeUnit.MILLISECONDS)
                    rule.mainClock.advanceTimeByFrame()
                }
                rule.mainClock.autoAdvance = true
                settle()
            } else {
                awaitReads { sourceOpens.isNotEmpty() }
            }
            more.assertDoesNotExist()
            assertNull(model.state.toast)
        } finally {
            refresh.complete(Unit)
            releaseLater.complete(Unit)
            rule.mainClock.autoAdvance = true
        }
    }

    /** A new viewer in the right pane supersedes a held search tap immediately. */
    @Test fun aConversationPhotoSupersedesThePendingSource() {
        val model = prepared()
        val route = ShellRoute.Conversation(ACTION_ACCOUNT, ACTION_SURVIVOR, ConversationOpenContext())
        rule.runOnIdle { navigator.dispatch(ShellNavEvent.OpenConversation(route)) }
        val reply = CompletableDeferred<Unit>().also { model.releaseLookup = it }
        val message = timelineRecord(SOURCE_MESSAGE, 20uL, "Quarterly report").copy(groupIdHex = ACTION_TARGET)
        model.timelineResults = timelinePage(message)
        openSearch(GlobalSearchState(isOpen = true, query = "report"))
        awaitReads { model.keyedReads >= 1 }
        rule.onNodeWithTag("global.search.result.$ACTION_TARGET:$SOURCE_MESSAGE").assertIsDisplayed().performClick()
        awaitReads { model.keyedReads >= 2 }
        val viewer =
            ConversationMediaViewerSessionState(
                ConversationMediaViewerOwner(ACTION_ACCOUNT, ACTION_SURVIVOR, model.state.runtimeGeneration),
                conversationSurface::onMediaOpened,
            )
        val item = checkNotNull(accountEntry(1, group = ACTION_SURVIVOR).toLibraryItem { it })
        rule.runOnIdle {
            assertTrue(
                viewer.open(
                    ConversationMediaViewerOpenRequest(
                        item.messageIdHex,
                        listOf(IndexedValue(item.attachmentIndex, checkNotNull(item.reference))),
                        item.attachmentIndex,
                        item.sender,
                        item.timelineAt,
                        false,
                    ),
                ),
            )
            reply.complete(Unit)
        }
        settle()
        assertEquals(route, navigator.stack.last())
        assertEquals(item.messageIdHex, viewer.active?.selectedAttachment?.messageIdHex)
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
    }

    /** Mounts the real search screen and captures its source navigation callback. */
    private fun prepared(): OffWindowActionFixture {
        val model = OffWindowActionFixture(scope, nativeFolderReads = true).also { fixture = it }
        rule.setContent {
            if (mounted.value) {
                WhiteNoiseTheme {
                    val searchState =
                        rememberMainShellGlobalSearchState(model.state.activeAccountRef, model.state.runtimeGeneration)
                    SideEffect { search = searchState }
                    ChatsScreen(
                        model.state,
                        model.controller,
                        {},
                        { item, message, _, _ ->
                            if (message != null) sourceOpens += item.group.groupIdHex to message
                        },
                        selectedFolderId = null,
                        globalSearchState = searchState.scopedState,
                        onGlobalSearchStateChange = searchState.update,
                        searchViewport = searchState.viewport,
                        searchNavigationOwner = { navigator.searchOwner(0L, searchState, conversationSurface) },
                    )
                }
            }
        }
        awaitReads { model.snapshotReads >= 1 }
        return model
    }

    /** Updates search through the shell's normal state owner. */
    private fun openSearch(state: GlobalSearchState) {
        rule.runOnIdle { search.update { state.copy(accountScopeToken = it.accountScopeToken) } }
        rule.waitForIdle()
    }

    /** Pumps the fixture and UI while waiting for the named native or presentation boundary. */
    private fun awaitReads(ready: () -> Boolean) {
        rule.waitUntil(timeoutMillis = 10_000) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            ready()
        }
        rule.waitForIdle()
    }

    /** Delivers the released native reply even when the expected outcome is no open. */
    private fun settle() {
        repeat(40) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
    }
}

private val SOURCE_MESSAGE = "d7".repeat(32)
private val NEW_GROUP = "f7".repeat(16)
