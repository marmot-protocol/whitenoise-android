package dev.ipf.whitenoise.android.ui.chats

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatFolderRule
import dev.ipf.whitenoise.android.state.ErrorPresentation
import dev.ipf.whitenoise.android.state.chatRow
import dev.ipf.whitenoise.android.state.noteOffWindowChange
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ChatsScreenUnreadReadLifetimeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scope = TestScope()
    private val mounted = mutableStateOf(true)
    private var fixture: OffWindowActionFixture? = null
    private var releaseRead: CompletableDeferred<Unit>? = null
    private var composed = false

    @After fun close() {
        releaseRead?.complete(Unit)
        rule.runOnIdle { mounted.value = false }
        rule.waitForIdle()
        val model = fixture
        rule.runOnIdle { model?.state?.mutationsScope?.cancel() }
        try {
            awaitProgress {
                model
                    ?.state
                    ?.mutationsScope
                    ?.coroutineContext
                    ?.get(Job)
                    ?.isCompleted != false
            }
        } finally {
            rule.runOnIdle { model?.controller?.onCleared() }
            scope.cancel()
        }
    }

    /**
     * A burst of arriving chats cannot cancel the first read or enqueue more than one latest follow-up. Once
     * the filter is closed, row-level revisions start no read, since retained rows override the snapshot.
     */
    @Test fun mountedUnreadReadFinishesDuringProjectionBurstAndCoalescesLatestRefresh() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        val release = CompletableDeferred<Unit>().also { releaseRead = it }
        var cancelled = 0
        model.beforeSnapshotRead = {
            if (model.snapshotReads == 1) {
                try {
                    release.await()
                } catch (failure: CancellationException) {
                    cancelled++
                    throw failure
                }
            }
        }
        mount(model)
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads == 1 }
        repeat(4) { index ->
            rule.runOnIdle { model.controller.applyChatListRow(chatRow("%032x".format(0xf000 + index))) }
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
        assertEquals(0, cancelled)
        assertEquals(1, model.snapshotReads)
        release.complete(Unit)
        awaitProgress { model.snapshotReads == 2 }
        rule.waitForIdle()
        rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertExists()
        rule.onNodeWithTag("chats.unread_refresh").assertDoesNotExist()
        assertEquals(2, model.snapshotReads)
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        // Closed once the pill is gone and the off-window chat, which only the filter shows, has left the list.
        awaitProgress {
            rule.onAllNodesWithTag("chats.unread_filter").fetchSemanticsNodes().isEmpty() &&
                rule.onAllNodesWithTag("chat.row.$ACTION_TARGET").fetchSemanticsNodes().isEmpty()
        }
        rule.waitForIdle()
        val closedReads = model.snapshotReads
        repeat(3) { index ->
            rule.runOnIdle {
                model.controller.applyChatListRow(model.retainedRow.get().copy(activitySortAt = (index + 1).toULong()))
            }
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            rule.waitForIdle()
        }
        scope.testScheduler.runCurrent()
        assertEquals("closed, row-level revisions start no account-wide read", closedReads, model.snapshotReads)
    }

    /** #5946: with the filter open, messages in a loaded chat start no read, because its row overrides the snapshot. */
    @Test fun messagesInALoadedChatReadNothingWhileTheFilterIsOpen() {
        val model = openFilter()
        val opened = model.snapshotReads
        repeat(10) { index ->
            val count = (index + 1).toULong()
            val row = model.retainedRow.get().copy(hasUnread = true, unreadCount = count, activitySortAt = count)
            rule.runOnIdle { model.controller.applyChatListRow(row) }
            settle()
        }
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        settle()
        assertEquals(opened, model.snapshotReads)
    }

    /** #5946: a chat outside the loaded rows that another device reads still leaves the open filter. */
    @Test fun anUnloadedChatReadElsewhereLeavesTheOpenFilter() {
        val model = openFilter()
        rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertExists()
        model.row.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        rule.runOnIdle { model.controller.noteOffWindowChange(ACTION_TARGET) }
        awaitProgress { rule.onAllNodesWithTag("chat.row.$ACTION_TARGET").fetchSemanticsNodes().isEmpty() }
    }

    /** Mounts the list with the Unread filter open and its reads finished. */
    private fun openFilter(): OffWindowActionFixture {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        mount(model)
        awaitProgress { model.snapshotReads == 1 }
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { rule.onAllNodesWithTag("chat.row.$ACTION_TARGET").fetchSemanticsNodes().isNotEmpty() }
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        settle()
        return model
    }

    /**
     * #3586: while the filter is closed, a membership change the prepared snapshot still serves starts no account-wide
     * read, such as an off-window chat entering the window. A chat the read never saw, or a removal of unknown cause,
     * starts exactly one.
     */
    @Test fun mountedClosedMembershipChangesReadOnlyWhenThePreparedSnapshotStopsServing() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        mount(model)
        awaitProgress { model.snapshotReads == 1 }
        settle()
        rule.runOnIdle { model.controller.applyChatListRow(model.row.get()) }
        settle()
        assertTrue(model.controller.containsGroup(ACTION_TARGET))
        assertEquals("a presented chat entering the window starts no read", 1, model.snapshotReads)

        val created = "f8".repeat(16)
        model.snapshotExtras = listOf(chatRow(created))
        rule.runOnIdle { model.controller.applyChatListRow(chatRow(created)) }
        awaitProgress { model.snapshotReads == 2 }
        settle()
        rule.runOnIdle {
            model.controller.applyChatListSubscriptionUpdate(
                ACTION_ACCOUNT,
                ChatListSubscriptionUpdateFfi.RemoveRow(ChatListUpdateTriggerFfi.REMOVED, created),
            )
        }
        awaitProgress { model.snapshotReads == 3 }
        settle()
        assertEquals("each stale membership change starts one read", 3, model.snapshotReads)
    }

    /**
     * A released top pull opens the prepared filter, including off-window unread, without waiting for a read;
     * the opening starts at most one reconciling read behind it.
     */
    @Test fun mountedChatsTopPullActivatesOnReleaseAndIncludesOffWindowUnread() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.state.swipePreferences.setPullUnread(true)
        mount(model)
        awaitProgress { model.snapshotReads >= 1 }
        settle()
        val preparedReads = model.snapshotReads
        val row = rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR")
        awaitProgress { row.fetchSemanticsNode().config.contains(SemanticsActions.OnLongClick) }
        val distance = with(rule.density) { 100.dp.toPx() }
        row.performTouchInput {
            down(Offset(width * 0.6f, 10f))
            moveTo(Offset(width * 0.6f, 10f + distance), 120)
        }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        row.performTouchInput { up() }
        rule.waitForIdle()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_filtered)).assertExists()
        rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertExists()
        rule.onNodeWithTag("chats.unread_refresh").assertDoesNotExist()
        assertTrue("one reconciling read at most", model.snapshotReads <= preparedReads + 1)
        assertTrue("pulling must not issue a read, pin, archive or mute command", model.calls.isEmpty())
        rule.onNodeWithTag("chats.unread_surface").performTouchInput {
            down(Offset(width * 0.6f, height * 0.3f))
            moveBy(Offset(0f, distance), 120)
            up()
        }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
    }

    /** The persisted preference gates fresh pulls and cancels an armed pull before a later re-enabled gesture. */
    @Test fun mountedPullUnreadPreferenceCancelsHeldGestureAndRecovers() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.state.swipePreferences.setPullUnread(false)
        mount(model)
        val surface = rule.onNodeWithTag("chats.unread_surface")
        val row = rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR")
        val distance = with(rule.density) { 100.dp.toPx() }

        fun pull(release: Boolean = true) {
            awaitProgress { row.fetchSemanticsNode().config.contains(SemanticsActions.OnLongClick) }
            row.performTouchInput {
                down(Offset(width * 0.6f, 10f))
                moveTo(Offset(width * 0.6f, 10f + distance), 120)
                if (release) up()
            }
        }
        pull()
        settle()
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.runOnIdle { model.state.swipePreferences.setPullUnread(true) }
        rule.waitForIdle()
        pull()
        settle()
        rule.onNodeWithTag("chats.unread_filter").assertExists()
        surface.performUnreadFilterAction(rule)
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        val readsBeforeCancelledPull = model.snapshotReads
        val restingTop = row.fetchSemanticsNode().boundsInRoot.top
        pull(release = false)
        assertTrue(row.fetchSemanticsNode().boundsInRoot.top > restingTop)
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.runOnIdle { model.state.swipePreferences.setPullUnread(false) }
        rule.waitForIdle()
        row.performTouchInput { up() }
        settle()
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        assertEquals(readsBeforeCancelledPull, model.snapshotReads)
        rule.runOnIdle { model.state.swipePreferences.setPullUnread(true) }
        rule.waitForIdle()
        pull()
        settle()
        rule.onNodeWithTag("chats.unread_filter").assertExists()
        rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertExists()
        assertTrue(model.calls.isEmpty())
    }

    /** A successful zero-match read uses the caught-up state while keeping Show all available. */
    @Test fun mountedPullFilterWithOnlyReadChatsShowsUnreadEmptyState() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.state.swipePreferences.setPullUnread(true)
        model.row.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.retainedRow.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.controller.applyChatListRow(model.retainedRow.get())
        settle()
        mount(model)
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads >= 1 }
        rule.waitForIdle()
        rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_no_unread_title)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_no_unread_detail)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_filtered)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_no_chats_title)).assertDoesNotExist()
        val distance = with(rule.density) { 100.dp.toPx() }
        rule.onNodeWithTag("chats.unread_surface").performTouchInput {
            down(Offset(width * 0.6f, height * 0.3f))
            moveBy(Offset(0f, distance), 120)
            up()
        }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR").assertExists()
    }

    /** A failed unread read offers Retry on the scrolled empty page and still allows a pull to clear the filter. */
    @Test
    @Config(qualifiers = "en-w240dp-h300dp-mdpi")
    fun mountedUnreadRetryAllowsPullAfterScrolledEmptyState() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.state.swipePreferences.setPullUnread(true)
        model.row.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.retainedRow.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.controller.applyChatListRow(model.retainedRow.get())
        settle()
        mount(model, fontScale = 2f)
        val surface = rule.onNodeWithTag("chats.unread_surface")
        surface.performUnreadFilterAction(rule)
        scrollUnreadEmptyPage()

        rule.runOnIdle {
            model.beforeSnapshotRead = { error("Synthetic unread read refusal") }
            model.controller.noteOffWindowChange(ACTION_TARGET)
        }
        val failure = rule.activity.getString(R.string.pull_unread_load_failed)
        awaitProgress { rule.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_retry)).assertExists()
        val distance = with(rule.density) { 100.dp.toPx() }
        surface.performTouchInput {
            down(Offset(width * 0.75f, height * 0.5f))
            moveBy(Offset(0f, distance), 120)
            up()
        }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR").assertExists()
    }

    /** An ordinary full-screen load failure replaces the scrolled empty page and still allows a pull to clear. */
    @Test
    @Config(qualifiers = "en-w240dp-h300dp-mdpi")
    fun mountedSourceFailureAllowsPullAfterScrolledEmptyState() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.state.swipePreferences.setPullUnread(true)
        model.controller.isLoading = false
        val folders = model.state.chatFolderPreferences
        val folder = checkNotNull(folders.createFolder(ACTION_ACCOUNT, "Archived chats"))
        folders.setFolderRule(ACTION_ACCOUNT, folder.id, ChatFolderRule(archivedOnly = true, includeMuted = true))
        mount(model, folder.id, fontScale = 2f)
        val surface = rule.onNodeWithTag("chats.unread_surface")
        surface.performUnreadFilterAction(rule)
        scrollUnreadEmptyPage()

        rule.runOnIdle {
            model.controller.publishInitialLoadFailureForTest(
                ErrorPresentation(AppText.Resource(R.string.error_try_again), "Synthetic list failure"),
            )
        }
        val error = rule.onNodeWithText(rule.activity.getString(R.string.couldnt_load_chats))
        error.assertExists()
        val distance = with(rule.density) { 100.dp.toPx() }
        surface.performTouchInput {
            down(Offset(width * 0.75f, height * 0.5f))
            moveBy(Offset(0f, distance), 120)
            up()
        }
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        error.assertExists()
    }

    private fun scrollUnreadEmptyPage() {
        val title = rule.activity.getString(R.string.chat_rows_no_unread_title)
        awaitProgress { rule.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        val page = rule.onNode(hasScrollAction() and hasAnyDescendant(hasText(title)), useUnmergedTree = true)
        val scrollRange = page.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        page.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, scrollRange.maxValue()) }
        rule.waitForIdle()
        assertTrue("The unread empty page must be scrolled", scrollRange.value() > 0f)
    }

    /** An unrelated read chat with no roster cannot fail an unread participant-folder request. */
    @Test fun mountedParticipantFolderDoesNotResolveUnrelatedReadRoster() {
        val member = "d8".repeat(32)
        val unrelated = "e8".repeat(16)
        val requested = mutableListOf<String>()
        val model =
            OffWindowActionFixture(scope, memberLoader = { _, id ->
                requested += id
                if (id == ACTION_TARGET) {
                    listOf(
                        AppGroupMemberRecordFfi(ACTION_ACCOUNT_ID, null, true),
                        AppGroupMemberRecordFfi(member, null, false),
                    )
                } else {
                    emptyList()
                }
            }).also { fixture = it }
        model.snapshotExtras = listOf(chatRow(unrelated))
        model.retainedRow.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.controller.applyChatListRow(model.retainedRow.get())
        settle()
        val folder = model.state.chatFolderPreferences.createFolder(ACTION_ACCOUNT, "Selected participant")!!
        model.state.chatFolderPreferences.setFolderRule(
            ACTION_ACCOUNT,
            folder.id,
            ChatFolderRule(includeMemberPubkeys = setOf(member), includeMuted = true),
        )
        mount(model, folder.id)
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads >= 1 && model.controller.hasMemberSnapshot(ACTION_TARGET) }
        settle()
        rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_load_failed)).assertDoesNotExist()
        assertTrue(ACTION_TARGET in requested)
        assertTrue("the unrelated off-window read chat must never require a roster", unrelated !in requested)
    }

    /** A genuinely unknown possible match retains Retry without withholding other established matches. */
    @Test fun mountedParticipantFolderKeepsMatchingRowsWhenAnotherCandidateRosterFails() {
        val member = "d9".repeat(32)
        val unknown = "e9".repeat(16)
        val model =
            OffWindowActionFixture(scope, memberLoader = { _, id ->
                if (id == ACTION_TARGET) {
                    listOf(
                        AppGroupMemberRecordFfi(ACTION_ACCOUNT_ID, null, true),
                        AppGroupMemberRecordFfi(member, null, false),
                    )
                } else {
                    emptyList()
                }
            }).also { fixture = it }
        model.snapshotExtras = listOf(chatRow(unknown).copy(manuallyMarkedUnread = true))
        model.retainedRow.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.controller.applyChatListRow(model.retainedRow.get())
        settle()
        val folder = model.state.chatFolderPreferences.createFolder(ACTION_ACCOUNT, "Selected participant")!!
        model.state.chatFolderPreferences.setFolderRule(
            ACTION_ACCOUNT,
            folder.id,
            ChatFolderRule(includeMemberPubkeys = setOf(member), includeMuted = true),
        )
        mount(model, folder.id)
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.controller.hasMemberSnapshot(ACTION_TARGET) }
        settle()
        rule.onNodeWithTag("chat.row.$ACTION_TARGET").assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_retry)).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_no_unread_title)).assertDoesNotExist()
        rule.onNodeWithTag(dev.ipf.whitenoise.android.ui.common.FULL_SCREEN_LOADING_TEST_TAG).assertDoesNotExist()
    }

    /** Binding retirement is unavailability, not a failed read that can be retried under another binding. */
    @Test fun mountedUnreadBindingChangeDoesNotOfferFailureRetry() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        val release = CompletableDeferred<Unit>().also { releaseRead = it }
        model.beforeSnapshotRead = { if (model.snapshotReads == 1) release.await() }
        mount(model)
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads == 1 }
        val rebound = scope.launch { model.controller.bind(null) }
        awaitProgress { rebound.isCompleted }
        release.complete(Unit)
        settle()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_load_failed)).assertDoesNotExist()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_retry)).assertDoesNotExist()
        rule.onNodeWithText(rule.activity.getString(R.string.pull_unread_filtered)).assertDoesNotExist()
    }

    /** Each production dismissal path restores read pinned predecessors above the surviving unread row. */
    @Test fun mountedUnreadPillDismissalRestoresPinnedHead() = assertPinnedHeadRestored(Exit.Pill)

    /** A second pull dismisses the filter and restores the read pinned predecessor. */
    @Test fun mountedUnreadSecondPullRestoresPinnedHead() = assertPinnedHeadRestored(Exit.Pull)

    /** The accessible toggle dismisses the filter and restores the read pinned predecessor. */
    @Test fun mountedUnreadAccessibilityDismissalRestoresPinnedHead() = assertPinnedHeadRestored(Exit.Accessibility)

    private fun assertPinnedHeadRestored(exit: Exit) {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        model.state.swipePreferences.setPullUnread(true)
        model.retainedRow.updateAndGet { it.copy(manuallyMarkedUnread = false, pinned = true, pinnedPosition = 0u) }
        model.controller.applyChatListRow(model.retainedRow.get())
        model.controller.applyChatListRow(model.row.get())
        mount(model)
        val listId = rule.onNodeWithTag("chats.list").fetchSemanticsNode().id
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads >= 1 }
        val row = rule.onNodeWithTag("chat.row.$ACTION_TARGET")
        awaitProgress { row.fetchSemanticsNode().config.contains(SemanticsActions.OnLongClick) }
        when (exit) {
            Exit.Pill -> rule.onNodeWithTag("chats.unread_filter").performClick()
            Exit.Accessibility -> rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
            Exit.Pull -> {
                val distance = with(rule.density) { 100.dp.toPx() }
                row.performTouchInput {
                    down(Offset(width * 0.6f, 10f))
                    moveBy(Offset(0f, distance), 120)
                    up()
                }
            }
        }
        rule.waitForIdle()
        val pinned = rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR")
        awaitProgress {
            pinned.fetchSemanticsNode().boundsInRoot.top ==
                rule
                    .onNodeWithTag("chats.list")
                    .fetchSemanticsNode()
                    .boundsInRoot.top
        }
        assertEquals(listId, rule.onNodeWithTag("chats.list").fetchSemanticsNode().id)
        assertTrue(pinned.fetchSemanticsNode().boundsInRoot.top < row.fetchSemanticsNode().boundsInRoot.top)
        assertTrue(model.calls.isEmpty())
    }

    /** A pending read preserves known unread rows and cannot reinstate filtering after dismissal. */
    @Test fun mountedPendingUnreadKeepsListAndRejectsLateResultAfterClear() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        val release = CompletableDeferred<Unit>().also { releaseRead = it }
        model.beforeSnapshotRead = {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                release.await()
            }
        }
        mount(model)
        val listId = rule.onNodeWithTag("chats.list").fetchSemanticsNode().id
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads == 1 }
        rule.onNodeWithTag("chat.row.$ACTION_SURVIVOR").assertExists()
        rule.onNodeWithTag("chats.unread_refresh").assertExists()
        assertEquals(listId, rule.onNodeWithTag("chats.list").fetchSemanticsNode().id)
        rule.onNodeWithTag("chats.unread_filter").performClick()
        release.complete(Unit)
        settle()
        rule.onNodeWithTag("chats.unread_filter").assertDoesNotExist()
        rule.onNodeWithTag("chats.unread_refresh").assertDoesNotExist()
        assertEquals(listId, rule.onNodeWithTag("chats.list").fetchSemanticsNode().id)
        assertTrue(model.calls.isEmpty())
    }

    /** Ordinary empty folder overlays retain sole ownership of recovery and the list stays unmounted. */
    @Test fun mountedEmptyFolderHasOneInlineErrorRecovery() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        val folder = model.state.chatFolderPreferences.createFolder(ACTION_ACCOUNT, "Empty selection")!!
        model.controller.publishInitialLoadFailureForTest(
            ErrorPresentation(AppText.Resource(R.string.error_try_again), "Synthetic list failure"),
        )
        mount(model, folder.id)
        rule.onNodeWithTag("chats.list").assertDoesNotExist()
        assertEquals(
            1,
            rule
                .onAllNodesWithText(rule.activity.getString(R.string.error_try_again))
                .fetchSemanticsNodes()
                .size,
        )
        assertEquals(1, rule.onAllNodesWithText(rule.activity.getString(R.string.retry)).fetchSemanticsNodes().size)
    }

    /** A failed message-search batch keeps the list and offers one localized retry at its boundary. */
    @Test fun mountedMessageSearchFailureOffersRetryAtTheListBoundary() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        mount(model, globalSearchState = GlobalSearchState(isOpen = true, query = "no-matching-conversation"))
        awaitProgress {
            rule
                .onAllNodesWithText(rule.activity.getString(R.string.search_message_content_failed))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        rule.onNodeWithTag("chats.list").assertExists()
        assertEquals(1, rule.onAllNodesWithText(rule.activity.getString(R.string.retry)).fetchSemanticsNodes().size)
        rule.onNodeWithText(rule.activity.getString(R.string.couldnt_load_chats)).assertDoesNotExist()
        rule.onNodeWithText(rule.activity.getString(R.string.no_results)).assertDoesNotExist()
    }

    /** No known matches remain pending until native completion; failure must never look caught up. */
    @Test fun mountedZeroLocalUnreadPreservesPendingAndFailureStates() {
        val model = OffWindowActionFixture(scope).also { fixture = it }
        val release = CompletableDeferred<Unit>().also { releaseRead = it }
        model.row.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.retainedRow.updateAndGet { it.copy(manuallyMarkedUnread = false) }
        model.controller.applyChatListRow(model.retainedRow.get())
        model.beforeSnapshotRead = {
            release.await()
            error("Synthetic unread read refusal")
        }
        mount(model)
        val listId = rule.onNodeWithTag("chats.list").fetchSemanticsNode().id
        rule.onNodeWithTag("chats.unread_surface").performUnreadFilterAction(rule)
        awaitProgress { model.snapshotReads == 1 }
        rule.onNodeWithTag(dev.ipf.whitenoise.android.ui.common.FULL_SCREEN_LOADING_TEST_TAG).assertExists()
        rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_no_unread_title)).assertDoesNotExist()
        assertEquals(listId, rule.onNodeWithTag("chats.list").fetchSemanticsNode().id)
        release.complete(Unit)
        awaitProgress {
            rule
                .onAllNodesWithText(rule.activity.getString(R.string.pull_unread_load_failed))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        assertEquals(
            1,
            rule
                .onAllNodesWithText(rule.activity.getString(R.string.pull_unread_retry))
                .fetchSemanticsNodes()
                .size,
        )
        rule.onNodeWithTag("chats.unread_refresh").assertDoesNotExist()
        rule.onNodeWithTag(dev.ipf.whitenoise.android.ui.common.FULL_SCREEN_LOADING_TEST_TAG).assertDoesNotExist()
        rule.onNodeWithText(rule.activity.getString(R.string.chat_rows_no_unread_title)).assertDoesNotExist()
        assertEquals(listId, rule.onNodeWithTag("chats.list").fetchSemanticsNode().id)
    }

    private enum class Exit { Pill, Pull, Accessibility }

    /** Shows the production chat list over [model] until the test unmounts it. */
    private fun mount(
        model: OffWindowActionFixture,
        folderId: String? = null,
        globalSearchState: GlobalSearchState = GlobalSearchState(),
        fontScale: Float = 1f,
    ) {
        composed = true
        rule.setContent {
            if (mounted.value) {
                WhiteNoiseTheme(fontScale = fontScale) {
                    ChatsScreen(
                        model.state,
                        model.controller,
                        {},
                        { _, _, _, _ -> },
                        selectedFolderId = folderId,
                        currentSearch = { globalSearchState },
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    /** Pumps the fixture's test scheduler and main looper until [ready] holds. */
    private fun awaitProgress(ready: () -> Boolean) = rule.awaitChatsProgress(scope, ready)

    /** Runs pending work; before [mount] there is no compose root, so waiting for Compose would only time out. */
    private fun settle() {
        scope.testScheduler.runCurrent()
        ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
        if (composed) rule.waitForIdle()
        scope.testScheduler.runCurrent()
    }
}
