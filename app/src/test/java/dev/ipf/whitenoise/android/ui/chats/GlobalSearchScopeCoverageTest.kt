package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalCursorBlinkEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AccountAttachmentCursor
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.search.GlobalSearchContentFilterSelection
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.ConversationSurfaceState
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOpenRequest
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerOwner
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationMediaViewerSessionState
import dev.ipf.whitenoise.android.ui.group.ChatDetailsDestination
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** Covers account-wide search (#3720) and one-tap source navigation while the chat loads (#5619). */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class GlobalSearchScopeCoverageTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = TestScope()
    private val mounted = mutableStateOf(true)
    private lateinit var search: MainShellGlobalSearchStateHolder
    private var fixture: OffWindowActionFixture? = null
    private val sourceOpens = mutableListOf<Pair<String, String>>()
    private var sourceSelection: GlobalSearchSelectionOwner? = null
    private var navigationGeneration = 0L
    private val navigator = ShellNavigator()
    private val conversationSurface = ConversationSurfaceState()

    /** Unmounts the screen, releases the controller and cancels the fixture scope after each test. */
    @After fun close() {
        rule.mainClock.autoAdvance = true
        rule.runOnIdle { mounted.value = false }
        rule.runOnIdle { fixture?.controller?.onCleared() }
        scope.cancel()
    }

    /** A chat beyond the retained window is found by its title with no filter. */
    @Test fun offWindowTitleMatchShowsAsAChatRow() {
        prepared()
        openSearch(GlobalSearchState(isOpen = true, query = "b7b7"))
        awaitReads { rule.onAllNodesWithTag("chat.row.$ACTION_TARGET").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR").assertDoesNotExist()
    }

    /** Groups scopes the message search to every group, including off-window ones, and never a direct chat. */
    @Test fun groupsFilterScopesMessageSearchToCompleteGroups() {
        val model = prepared()
        openSearch(
            GlobalSearchState(isOpen = true, query = "hello", chatTypeFilters = setOf(GlobalSearchChatType.GROUPS)),
        )
        awaitReads { model.scopedGroups.size >= 3 }
        assertEquals(setOf(ACTION_TARGET, ACTION_SURVIVOR, GROUP_EXTRA), model.scopedGroups)
    }

    @Test fun directFilterScopesMessageSearchToCompleteDirectChats() {
        val model = prepared()
        openSearch(
            GlobalSearchState(isOpen = true, query = "hello", chatTypeFilters = setOf(GlobalSearchChatType.DIRECT)),
        )
        awaitReads { model.scopedGroups.isNotEmpty() }
        assertEquals(setOf(DIRECT_EXTRA), model.scopedGroups)
    }

    /** A folder whose native query names an off-window member scopes the message search to it. */
    @Test fun folderFilterIncludesOffWindowMember() {
        val model = prepared()
        model.chatListQueryIds = { _, _ -> listOf(ACTION_TARGET) }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitReads { model.scopedGroups.isNotEmpty() }
        assertEquals(setOf(ACTION_TARGET), model.scopedGroups)
    }

    /** Explicitly chosen chats stay in scope, whether in the snapshot or in no row at all. */
    @Test fun explicitlySelectedChatsAreNeverDropped() {
        val model = prepared()
        val chosen =
            setOf(GlobalSearchChatFilter(ACTION_TARGET, "Target"), GlobalSearchChatFilter(EVICTED_CHAT, "Evicted"))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", chatFilters = chosen))
        awaitReads { model.scopedGroups.size >= 2 }
        assertEquals(setOf(ACTION_TARGET, EVICTED_CHAT), model.scopedGroups)
    }

    @Test fun explicitChatOutsideTheRowsStaysInAFolderThatNamesIt() {
        val model = prepared()
        model.chatListQueryIds = { _, _ -> listOf(ACTION_TARGET, EVICTED_CHAT) }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        val chosen =
            setOf(GlobalSearchChatFilter(EVICTED_CHAT, "Evicted"), GlobalSearchChatFilter(OUTSIDE_CHAT, "Outside"))
        openSearch(
            GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder), chatFilters = chosen),
        )
        awaitReads { model.scopedGroups.isNotEmpty() }
        settle()
        assertEquals(setOf(EVICTED_CHAT), model.scopedGroups)
    }

    /** A folder that stays not ready shows Retry, never No Results or a window-only search, then resolves. */
    @Test fun notReadyScopeShowsRetryThenResolvesOnTheNextRevision() {
        val model = prepared()
        var ready = false
        model.chatListQueryIds = { _, _ ->
            if (!ready) throw MarmotKitException.ChatPresentationNotReady()
            listOf(ACTION_TARGET)
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitFailedWithRetry()
        assertTrue("no query may run on an unproven scope", model.timelineQueries.isEmpty())
        assertTrue(
            rule.onAllNodesWithText(rule.activity.getString(R.string.no_results)).fetchSemanticsNodes().isEmpty(),
        )
        ready = true
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
        awaitReads { model.scopedGroups.isNotEmpty() }
        assertEquals(setOf(ACTION_TARGET), model.scopedGroups)
    }

    /** A refresh that cannot prove the folder again withdraws the published scope instead of searching with it. */
    @Test fun failedRefreshWithdrawsThePublishedScope() {
        val model = prepared()
        var ready = true
        model.chatListQueryIds = { _, _ ->
            if (!ready) throw MarmotKitException.ChatPresentationNotReady()
            listOf(ACTION_TARGET)
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitReads { model.scopedGroups.isNotEmpty() }
        ready = false
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
        awaitFailedWithRetry()
        model.timelineQueries.clear()
        openSearch(GlobalSearchState(isOpen = true, query = "hello again", folderFilters = setOf(folder)))
        afterDebounce()
        assertTrue("a withdrawn scope must not search: ${model.timelineQueries}", model.timelineQueries.isEmpty())
        awaitFailedWithRetry()
    }

    /** After a membership change, a changed query waits for the new scope instead of searching the previous one. */
    @Test fun previousScopeIsNotAppliedToANewerSnapshot() {
        val model = prepared()
        var calls = 0
        val release = CompletableDeferred<Unit>()
        model.chatListQueryIds = { _, _ ->
            calls += 1
            if (calls == 1) {
                listOf(ACTION_TARGET)
            } else {
                release.await()
                listOf(ACTION_TARGET, GROUP_EXTRA)
            }
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitReads { model.scopedGroups.isNotEmpty() }
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
        awaitReads { calls >= 2 }
        model.timelineQueries.clear()
        openSearch(GlobalSearchState(isOpen = true, query = "hello again", folderFilters = setOf(folder)))
        afterDebounce()
        assertTrue("the old scope must not search: ${model.timelineQueries}", model.timelineQueries.isEmpty())
        rule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertExists()
        release.complete(Unit)
        awaitReads { model.scopedGroups.size >= 2 }
        assertEquals(setOf(ACTION_TARGET, GROUP_EXTRA), model.scopedGroups)
    }

    /** While a newer snapshot resolves, the same query keeps its proven scope, so results neither pause nor blink. */
    @Test fun sameQueryKeepsItsScopeWhileANewerSnapshotResolves() {
        val model = prepared()
        var calls = 0
        val release = CompletableDeferred<Unit>()
        model.chatListQueryIds = { _, _ ->
            calls += 1
            if (calls == 1) {
                listOf(ACTION_TARGET)
            } else {
                release.await()
                listOf(ACTION_TARGET, GROUP_EXTRA)
            }
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitReads { model.scopedGroups.isNotEmpty() }
        settle()
        model.timelineQueries.clear()
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
        awaitReads { calls >= 2 }
        settle()
        assertTrue("the held scope is not searched again: ${model.timelineQueries}", model.timelineQueries.isEmpty())
        rule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertDoesNotExist()
        release.complete(Unit)
        awaitReads { GROUP_EXTRA in model.scopedGroups }
        assertTrue("never a window-only search", model.timelineQueries.all { it.second.groupIdHex != null })
    }

    /** A scope answered after the account changed is dropped, so no query runs for the old account's chats. */
    @Test fun lateScopeAfterAccountSwitchIsDropped() {
        val model = prepared()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        model.chatListQueryIds = { _, _ ->
            entered.complete(Unit)
            release.await()
            listOf(ACTION_TARGET)
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitReads { entered.isCompleted }
        rule.runOnIdle { model.replaceAccount() }
        rule.waitForIdle()
        release.complete(Unit)
        repeat(40) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
        assertTrue("a late scope must not search: ${model.timelineQueries}", model.timelineQueries.isEmpty())
    }

    /** An unfiltered search stays account-wide: a null scope, and it never waits for the complete snapshot. */
    @Test fun unfilteredSearchPassesANullScope() {
        val model = prepared()
        openSearch(GlobalSearchState(isOpen = true, query = "hello"))
        awaitReads { model.timelineQueries.isNotEmpty() }
        assertTrue(model.timelineQueries.all { it.second.groupIdHex == null })
    }

    /** A scope read that fails for any reason but "not ready" shows the failed state with Retry, never a crash. */
    @Test fun unexpectedScopeFailureShowsRetryAndRecovers() {
        val model = prepared()
        var broken = true
        model.chatListQueryIds = { _, _ ->
            if (broken) throw IllegalStateException("native read failed")
            listOf(ACTION_TARGET)
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitFailedWithRetry()
        assertTrue("a failed scope must not search: ${model.timelineQueries}", model.timelineQueries.isEmpty())
        broken = false
        rule.onNodeWithText(rule.activity.getString(R.string.retry)).performClick()
        awaitReads { model.scopedGroups.isNotEmpty() }
        assertEquals(setOf(ACTION_TARGET), model.scopedGroups)
    }

    /**
     * A removal of unknown cause ends the prepared snapshot's proof, so the scope makes its own account-wide read;
     * if that read fails the search reaches the failed state with Retry instead of loading forever, and Retry
     * recovers.
     */
    @Test fun failedAccountWideReadShowsRetryAndRecovers() {
        val model = prepared()
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
        settle()
        model.beforeSnapshotRead = { throw IllegalStateException("snapshot unavailable") }
        rule.runOnIdle {
            model.controller.applyChatListSubscriptionUpdate(
                ACTION_ACCOUNT,
                ChatListSubscriptionUpdateFfi.RemoveRow(ChatListUpdateTriggerFfi.REMOVED, ARRIVED_CHAT),
            )
        }
        openSearch(
            GlobalSearchState(isOpen = true, query = "hello", chatTypeFilters = setOf(GlobalSearchChatType.GROUPS)),
        )
        awaitFailedWithRetry()
        assertTrue("a failed scope must not search: ${model.timelineQueries}", model.timelineQueries.isEmpty())
        model.beforeSnapshotRead = null
        rule.onNodeWithText(rule.activity.getString(R.string.retry)).performClick()
        awaitReads { model.scopedGroups.size >= 3 }
        assertEquals(setOf(ACTION_TARGET, ACTION_SURVIVOR, GROUP_EXTRA), model.scopedGroups)
    }

    /** A participant folder waits for unresolved rosters, then scopes to the chats whose roster names the member. */
    @Test fun participantFolderWaitsForRostersThenScopes() {
        val release = CompletableDeferred<Unit>()
        val model = prepared(memberLoader = rosterLoader(release))
        val folder = createFolder(model, ChatFolderRule(includeMemberPubkeys = setOf(MEMBER)))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        settle()
        assertTrue("no query may run before rosters resolve: ${model.timelineQueries}", model.timelineQueries.isEmpty())
        rule.onNodeWithTag(GLOBAL_SEARCH_RESULTS_LOADING_TAG).assertExists()
        release.complete(Unit)
        awaitReads { model.scopedGroups.isNotEmpty() }
        assertEquals(setOf(GROUP_EXTRA), model.scopedGroups)
    }

    /** A roster that cannot be resolved fails the scope, so no chat is silently dropped from a participant folder. */
    @Test fun participantFolderWithUnresolvedRosterFailsWithRetry() {
        val model = prepared(memberLoader = { _, _ -> throw IllegalStateException("roster unavailable") })
        val folder = createFolder(model, ChatFolderRule(includeMemberPubkeys = setOf(MEMBER)))
        openSearch(GlobalSearchState(isOpen = true, query = "hello", folderFilters = setOf(folder)))
        awaitFailedWithRetry()
        assertTrue("a failed scope must not search: ${model.timelineQueries}", model.timelineQueries.isEmpty())
    }

    /** Files and media browsing queries the library with the complete scope, and only once it is proven. */
    @Test fun attachmentLibraryGetsCompleteScopeAndWaitsWhilePending() {
        val model = prepared()
        var ready = false
        model.chatListQueryIds = { _, _ ->
            if (!ready) throw MarmotKitException.ChatPresentationNotReady()
            listOf(ACTION_TARGET, GROUP_EXTRA)
        }
        val folder = createFolder(model, ChatFolderRule(includeMuted = true))
        openSearch(
            GlobalSearchState(
                isOpen = true,
                folderFilters = setOf(folder),
                contentFilterSelection =
                    GlobalSearchContentFilterSelection(setOf(GlobalSearchContentKind.FILES_DOCUMENTS)),
            ),
        )
        awaitFailedWithRetry()
        assertTrue("no library query may run on an unproven scope", model.attachmentQueries.isEmpty())
        ready = true
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
        awaitReads { model.attachmentQueries.isNotEmpty() }
        val groups = model.attachmentQueries.first().groups
        assertEquals(setOf(ACTION_TARGET, GROUP_EXTRA), groups?.toSet())
    }

    /** A visible body hit needs only one tap while its title's keyed lookup waits. */
    @Test
    @Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-notnight-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstBodyTapOpensItsOffWindowSource() {
        val model = prepared(trackSourceNavigation = true)
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
        rule.onRoot().captureRoboImage("src/test/snapshots/global_search_source_pending_light.png")
        rule.runOnIdle {
            assertTrue(sourceOpens.isEmpty())
            assertNull(model.state.toast)
            assertEquals(GlobalSearchSelectedResult(), sourceSelection?.selected)
        }
        reply.complete(Unit)
        awaitReads { sourceOpens.isNotEmpty() }
        assertEquals(listOf(ACTION_TARGET to SOURCE_MESSAGE), sourceOpens)
        assertEquals(GlobalSearchSelectedResult(ACTION_TARGET, SOURCE_MESSAGE), sourceSelection?.selected)
        assertNull(model.state.toast)
    }

    /** A membership change during the keyed read must not turn a single tap into an unavailable notice. */
    @Test fun anUnrelatedChatArrivalRetriesThePendingSourceLookup() {
        val model = prepared(trackSourceNavigation = true)
        rule.runOnIdle { openOtherConversation(model) }
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
        rule.runOnIdle {
            val revision = model.controller.materializedGroupsRevision
            val owner = currentSearchOwner()
            model.controller.applyChatListRow(chatRow(ARRIVED_CHAT))
            navigator.dispatch(ShellNavEvent.ConversationRowReconciled(model.state.activeAccountRef, ACTION_SURVIVOR))
            assertTrue(model.controller.materializedGroupsRevision > revision)
            assertEquals(owner, currentSearchOwner())
        }
        reply.complete(Unit)
        awaitReads { sourceOpens.isNotEmpty() }
        assertEquals(listOf(ACTION_TARGET to SOURCE_MESSAGE), sourceOpens)
        assertNull(model.state.toast)
    }

    /** Go to message in the attachment grid keeps the picked slot for Back. */
    @Test fun firstAttachmentSourceTapOpensItsOffWindowMessage() {
        val model = prepared(trackSourceNavigation = true)
        val reply = CompletableDeferred<Unit>().also { model.releaseLookup = it }
        model.attachmentReader = AccountAttachmentFixture(listOf(accountEntry(1, group = ACTION_TARGET, index = 3u)))
        openSearch(
            GlobalSearchState(
                isOpen = true,
                contentFilterSelection =
                    GlobalSearchContentFilterSelection(setOf(GlobalSearchContentKind.IMAGES_VIDEO)),
            ),
        )
        awaitReads { model.keyedReads >= 1 }
        val card = rule.onNodeWithTag("global.library.item.$ACTION_TARGET.message-1#3")
        card.assertIsDisplayed().performTouchInput { longClick() }
        awaitReads { model.keyedReads >= 2 }
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
        reply.complete(Unit)
        awaitReads { sourceOpens.isNotEmpty() }
        assertEquals(listOf(ACTION_TARGET to "message-1"), sourceOpens)
        assertEquals(GlobalSearchSelectedResult(ACTION_TARGET, "message-1", 3), sourceSelection?.selected)
        assertNull(model.state.toast)
    }

    /** The visible photo stays open until the reread can verify the exact slot named by the tap. */
    @Test fun viewerKeepsTheSourceTapWhileItsGroupedLibraryRefreshes() {
        val model = prepared(trackSourceNavigation = true)
        val entry = accountEntry(1, group = ACTION_SURVIVOR, index = 3u)
        val reader = AccountAttachmentFixture(listOf(entry))
        val refresh = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        model.attachmentReader =
            object : AccountAttachmentReader by reader {
                override suspend fun page(cursor: AccountAttachmentCursor?) =
                    if (model.attachmentQueries
                            .last()
                            .groups
                            .orEmpty()
                            .contains(ARRIVED_CHAT)
                    ) {
                        entered.complete(Unit)
                        refresh.await()
                        reader.page(cursor)
                    } else {
                        reader.page(cursor)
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
        awaitReads { rule.onAllNodesWithTag(cardTag).fetchSemanticsNodes().isNotEmpty() }
        card.assertIsDisplayed().performClick()
        val more = rule.onNodeWithContentDescription(rule.activity.getString(R.string.more_options))
        more.assertIsDisplayed()
        try {
            rule.runOnIdle { model.controller.applyChatListRow(chatRow(ARRIVED_CHAT)) }
            awaitReads { entered.isCompleted }
            card.assertDoesNotExist()
            more.performClick()
            rule.onNodeWithText(rule.activity.getString(R.string.shared_content_go_to_message)).performClick()
            more.assertIsDisplayed()
            assertTrue(sourceOpens.isEmpty())
        } finally {
            refresh.complete(Unit)
        }
        awaitReads { sourceOpens.isNotEmpty() }
        assertEquals(listOf(ACTION_SURVIVOR to "message-1"), sourceOpens)
        assertEquals(GlobalSearchSelectedResult(ACTION_SURVIVOR, "message-1", 3), sourceSelection?.selected)
        assertNull(model.state.toast)
    }

    /** A newer result in a retained chat opens while the older lookup is still held. */
    @Test fun aNewerCachedResultSupersedesThePendingSource() {
        val model = prepared(trackSourceNavigation = true)
        val reply = holdOffWindowMessage(model, includeRetained = true)
        tapHeldMessage(model)
        rule.onNodeWithTag("global.search.result.$ACTION_SURVIVOR:$RETAINED_MESSAGE").performClick()
        rule.runOnIdle { assertEquals(listOf(ACTION_SURVIVOR to RETAINED_MESSAGE), sourceOpens) }
        reply.complete(Unit)
        settle()
        assertEquals(listOf(ACTION_SURVIVOR to RETAINED_MESSAGE), sourceOpens)
        assertNull(model.state.toast)
    }

    /** Keeps the message in the new result set to exercise filter ownership independently of membership. */
    @Test fun aFilterChangeDiscardsThePendingTapEvenWhenTheMessageStillMatches() {
        val model = prepared(trackSourceNavigation = true)
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
        val textFilter = GlobalSearchContentFilterSelection(setOf(GlobalSearchContentKind.TEXT))
        rule.mainClock.autoAdvance = false
        rule.runOnIdle {
            search.update { it.copy(contentFilterSelection = textFilter) }
            assertEquals(GlobalSearchContentFilterSelection.EMPTY, search.scopedState.contentFilterSelection)
            assertNull(currentSearchOwner())
            reply.complete(Unit)
        }
        settle()
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
        assertEquals(GlobalSearchSelectedResult(), sourceSelection?.selected)
    }

    /** A notification or another shell destination can supersede source navigation while the list stays mounted. */
    @Test fun aNewShellDestinationDiscardsAReplyWithoutShowingAnUnavailableNotice() {
        val model = prepared(trackSourceNavigation = true)
        model.targetReadUnavailable = true
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
        rule.runOnIdle { navigationGeneration++ }
        reply.complete(Unit)
        settle()
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
        assertEquals(GlobalSearchSelectedResult(), sourceSelection?.selected)
    }

    /** A destination in the other pane changes the live stack while the Chats list remains on screen. */
    @Test fun aChatDetailsScreenSupersedesThePendingSource() {
        val model = prepared(trackSourceNavigation = true)
        rule.runOnIdle { openOtherConversation(model) }
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
        val details = ChatDetailsDestination.ChatSettings
        rule.runOnIdle { navigator.dispatch(ShellNavEvent.OpenChatDetailsScreen(details)) }
        reply.complete(Unit)
        settle()
        assertEquals(ShellRoute.ChatDetailsScreen(details), navigator.stack.last())
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
    }

    /** Opening and closing conversation Details still takes ownership from a held search tap. */
    @Test fun aConversationDetailsOverlaySupersedesThePendingSource() {
        assertOverlaySupersedesPendingSource(conversationSurface.showDetails)
    }

    /** Opening and closing composer settings takes ownership without changing the route stack. */
    @Test fun aComposerSettingsOverlaySupersedesThePendingSource() {
        assertOverlaySupersedesPendingSource(conversationSurface.showComposerSettings)
    }

    /** A new viewer in the right pane supersedes a held search tap immediately. */
    @Test fun aConversationPhotoSupersedesThePendingSource() {
        val model = prepared(trackSourceNavigation = true)
        rule.runOnIdle { openOtherConversation(model) }
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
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
        assertEquals(item.messageIdHex, viewer.active?.selectedAttachment?.messageIdHex)
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
    }

    /** Holds a real source tap while the other conversation handles a pane-local settings route. */
    private fun assertOverlaySupersedesPendingSource(overlay: MutableState<Boolean>) {
        val model = prepared(trackSourceNavigation = true)
        rule.runOnIdle { openOtherConversation(model) }
        val reply = holdOffWindowMessage(model)
        tapHeldMessage(model)
        rule.runOnIdle {
            val destination = navigator.stack.last()
            overlay.value = true
            overlay.value = false
            assertEquals(destination, navigator.stack.last())
            reply.complete(Unit)
        }
        settle()
        assertTrue(sourceOpens.isEmpty())
        assertNull(model.state.toast)
    }

    /** Reads the same live shell and conversation owners as the production callback. */
    private fun currentSearchOwner(state: MainShellGlobalSearchStateHolder = search): SearchNavigationOwner? =
        navigator.searchOwner(navigationGeneration, state, conversationSurface)

    /** Opens the retained chat in the pane beside search. */
    private fun openOtherConversation(model: OffWindowActionFixture) {
        val accountRef = requireNotNull(model.state.activeAccountRef)
        val route = ShellRoute.Conversation(accountRef, ACTION_SURVIVOR, ConversationOpenContext())
        navigator.dispatch(ShellNavEvent.OpenConversation(route))
    }

    /** A stable source miss takes precedence over a display title hydrated during the tap. */
    @Test fun aCurrentMissShowsTheUnavailableNoticeAfterLookup() {
        val model = prepared(trackSourceNavigation = true)
        val titleReply = holdOffWindowMessage(model)
        val sourceReply = CompletableDeferred<Unit>()
        rule.runOnIdle { model.releaseLookup = sourceReply }
        tapHeldMessage(model)
        titleReply.complete(Unit)
        awaitReads { rule.onAllNodesWithText(ACTION_TARGET, substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertNull(model.state.toast)
        rule.runOnIdle {
            model.targetReadUnavailable = true
            sourceReply.complete(Unit)
        }
        awaitReads { model.state.toast != null }
        assertEquals(AppText.Resource(R.string.toast_original_message_unavailable), model.state.toast?.title)
        assertTrue(sourceOpens.isEmpty())
        assertEquals(GlobalSearchSelectedResult(), sourceSelection?.selected)
    }

    /** Seeds an older match and waits until its title's lookup reaches the held boundary. */
    private fun holdOffWindowMessage(
        model: OffWindowActionFixture,
        includeRetained: Boolean = false,
    ): CompletableDeferred<Unit> {
        val reply = CompletableDeferred<Unit>().also { model.releaseLookup = it }
        val offWindow = timelineRecord(SOURCE_MESSAGE, 20uL, "Quarterly report").copy(groupIdHex = ACTION_TARGET)
        val retained = timelineRecord(RETAINED_MESSAGE, 10uL, "Earlier report").copy(groupIdHex = ACTION_SURVIVOR)
        model.timelineResults = if (includeRetained) timelinePage(offWindow, retained) else timelinePage(offWindow)
        openSearch(GlobalSearchState(isOpen = true, query = "report"))
        awaitReads { model.keyedReads >= 1 }
        return reply
    }

    /** Taps the fallback-titled row and waits for the tap's separate keyed read. */
    private fun tapHeldMessage(model: OffWindowActionFixture) {
        rule.onNodeWithTag("global.search.result.$ACTION_TARGET:$SOURCE_MESSAGE").assertIsDisplayed().performClick()
        awaitReads { model.keyedReads >= 2 }
    }

    /** Waits for the shared results failed state and its Retry action. */
    private fun awaitFailedWithRetry() {
        val retry = rule.activity.getString(R.string.retry)
        awaitReads { rule.onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(retry).assertExists()
    }

    /** A roster loader that holds every load until [release], then names [MEMBER] only in [GROUP_EXTRA]. */
    private fun rosterLoader(release: CompletableDeferred<Unit>): RosterLoader =
        { _, groupId ->
            release.await()
            if (groupId == GROUP_EXTRA) listOf(memberRecord(MEMBER)) else listOf(memberRecord(OTHER_MEMBER))
        }

    /** Creates a folder named "Scoped" with [folderRule] and returns its id. */
    private fun createFolder(
        model: OffWindowActionFixture,
        folderRule: ChatFolderRule,
    ): String {
        val preferences = model.state.chatFolderPreferences
        return requireNotNull(preferences.createFolder(ACTION_ACCOUNT, "Scoped")).id.also {
            preferences.setFolderRule(ACTION_ACCOUNT, it, folderRule)
        }
    }

    /** Publishes [state] as the global search state and waits for composition to settle. */
    private fun openSearch(state: GlobalSearchState) {
        rule.runOnIdle { search.update { state.copy(accountScopeToken = it.accountScopeToken) } }
        rule.waitForIdle()
    }

    /** Lets the keystroke debounce elapse, so a search the current scope allows would start, then settles. */
    private fun afterDebounce() {
        rule.mainClock.advanceTimeBy(CHAT_LIST_SEARCH_DEBOUNCE_MS * 2)
        settle()
    }

    /** Drives the test scheduler and main looper for a bounded stretch, so pending work finishes or stays blocked. */
    private fun settle() {
        repeat(40) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
    }

    /** Pumps the test scheduler and main looper until [ready] holds, failing after ten seconds. */
    private fun awaitReads(ready: () -> Boolean) {
        rule.waitUntil(timeoutMillis = 10_000) {
            scope.testScheduler.runCurrent()
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
            ready()
        }
        scope.testScheduler.runCurrent()
        rule.waitForIdle()
    }

    /** Mounts production ChatsScreen with one window chat and off-window group, direct and unknown chats. */
    private fun prepared(
        trackSourceNavigation: Boolean = false,
        memberLoader: RosterLoader = { _, _ -> emptyList() },
    ): OffWindowActionFixture {
        val model =
            OffWindowActionFixture(scope, memberLoader = memberLoader, nativeFolderReads = true)
                .also { fixture = it }
        model.snapshotExtras =
            listOf(chatRow(GROUP_EXTRA), chatRow(DIRECT_EXTRA).copy(conversationKind = ChatConversationKindFfi.DIRECT))
        rule.setContent {
            if (mounted.value) {
                CompositionLocalProvider(LocalCursorBlinkEnabled provides false) {
                    WhiteNoiseTheme {
                        val searchState =
                            rememberMainShellGlobalSearchState(
                                model.state.activeAccountRef,
                                model.state.runtimeGeneration,
                            )
                        val viewport = searchState.viewport.takeIf { trackSourceNavigation }
                        SideEffect {
                            search = searchState
                            sourceSelection = viewport?.selection
                        }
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
                            searchViewport = viewport,
                            searchNavigationOwner = { currentSearchOwner(searchState) },
                        )
                    }
                }
            }
        }
        awaitReads { model.snapshotReads >= 1 }
        return model
    }
}

private val SOURCE_MESSAGE = "d7".repeat(32)
private val RETAINED_MESSAGE = "e7".repeat(32)

/** The chat ids that scoped message searches were limited to. */
private val OffWindowActionFixture.scopedGroups: Set<String>
    get() = timelineQueries.mapNotNullTo(HashSet()) { it.second.groupIdHex }

private fun memberRecord(pubkey: String) = AppGroupMemberRecordFfi(pubkey, null, false)

private val MEMBER = "ab".repeat(32)
private val OTHER_MEMBER = "cd".repeat(32)
private val GROUP_EXTRA = "d7".repeat(16)
private val DIRECT_EXTRA = "e7".repeat(16)
private val ARRIVED_CHAT = "f7".repeat(16)
private val EVICTED_CHAT = "9a".repeat(16)
private val OUTSIDE_CHAT = "6c".repeat(16)

private typealias RosterLoader = suspend (String, String) -> List<AppGroupMemberRecordFfi>
