package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountAttentionEntryFfi
import dev.ipf.marmotkit.AccountAttentionSnapshotFfi
import dev.ipf.marmotkit.AccountAttentionStateFfi
import dev.ipf.marmotkit.AccountAttentionTotalFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ConversationPresentationFfi
import dev.ipf.marmotkit.PresentationResolutionFfi
import dev.ipf.marmotkit.PresentationSourceFfi
import dev.ipf.marmotkit.PresentationTextFfi
import dev.ipf.marmotkit.SelectedAvatarFfi
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatListItemTitle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTrace

/** Counts full chat-list projections while a conversation covers the list, using the production trace slice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatsControllerHiddenProjectionTest {
    /** Starts each case with an empty, enabled platform trace so only its own projections count. */
    @Before
    fun enableTracing() {
        ShadowTrace.reset()
        ShadowTrace.setEnabled(true)
    }

    /** Leaves no fake trace state for another test. */
    @After
    fun resetTracing() = ShadowTrace.reset()

    /** A Ready native total owns the badge, so hidden updates project nothing and return projects once. */
    @Test
    fun readyTotalSkipsHiddenProjectionsAndReturnPublishesTheLatestRowsOnce() {
        val appState = testAppState()
        appState.runtimeMirrors.attention.install(readySnapshot(unread = 7uL))
        withController(appState) { controller ->
            val revision = controller.forwardTargetsRevision
            val badge = appState.unreadCountForAccount(ACCOUNT_REF)
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            controller.setChatListVisible(false)
            repeat(3) { update ->
                controller.applyChatListRow(unreadRow(count = (update + 2).toULong()))
                controller.recompute()
            }
            assertEquals("hidden updates must not project the list", 0, projections())
            assertTrue("mounted sheets still observe hidden updates", controller.forwardTargetsRevision > revision)
            assertEquals("a fold must not replace a Ready total", badge, appState.unreadCountForAccount(ACCOUNT_REF))
            controller.setChatListVisible(true)
            assertEquals("return projects the latest rows exactly once", 1, projections())
            val shown = controller.items.single()
            assertEquals(4uL, shown.projection?.unreadCount)
            assertEquals(badge, appState.unreadCountForAccount(ACCOUNT_REF))
        }
    }

    /** Without a Ready total the hidden recompute still projects, because its fold is the badge's only source. */
    @Test
    fun missingTotalKeepsTheHiddenUnreadFallback() {
        val appState = testAppState()
        withController(appState) { controller ->
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            controller.setChatListVisible(false)
            controller.applyChatListRow(unreadRow(count = 5uL))
            controller.recompute()
            assertTrue(projections() > 0)
            assertEquals(5uL, appState.unreadCountForAccount(ACCOUNT_REF))
        }
    }

    /** Launcher shortcuts take the list that was just published, and project again only while an update waits. */
    @Test
    fun launcherTargetsReuseThePublishedListUntilAnUpdateWaits() {
        withController(testAppState()) { controller ->
            assertTrue("the seeded list is published", controller.items.isNotEmpty())
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            val published = controller.launcherTargets()
            assertEquals("a published list needs no second projection", 0, projections())
            assertEquals(controller.forwardTargets(), published)

            controller.applyChatListRow(unreadRow(count = 3uL))
            controller.scheduleRecompute()
            assertEquals(3uL, launcherUnread(controller))

            controller.recompute()
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            assertEquals(3uL, launcherUnread(controller))
            assertEquals("the new publication is reused again", 0, projections())

            controller.setChatListVisible(false)
            controller.applyChatListRow(unreadRow(count = 4uL))
            controller.recompute()
            assertEquals("a hidden update is not published", 4uL, launcherUnread(controller))
        }
    }

    /** Reused rows follow the same rules as freshly projected ones: archived chats stay and invites are left out. */
    @Test
    fun reusedLauncherTargetsMatchAFreshProjection() {
        withController(testAppState()) { controller ->
            addChat(controller, "newest", sortAt = 9uL)
            addChat(controller, "archived", sortAt = 5uL) { it.copy(archived = true) }
            addChat(controller, "invite", sortAt = 7uL) { it.copy(pendingConfirmation = true) }
            controller.recompute()
            assertEquals(listOf("archived"), controller.archivedItems.map { it.group.groupIdHex })
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            val reused = controller.launcherTargets()
            assertEquals(0, projections())
            assertEquals(listOf("newest", "archived", GROUP), reused.map { it.group.groupIdHex })
            assertEquals(controller.forwardTargets(), reused)
        }
    }

    /** A new binding replaces the rows some time before it publishes; the launcher must not offer the old ones. */
    @Test
    fun launcherTargetsFollowRowsReplacedBeforeTheirPublication() {
        withController(testAppState()) { controller ->
            assertEquals(listOf(GROUP), controller.launcherTargets().map { it.group.groupIdHex })
            controller.replacePresentedChatRows(emptyList())
            assertEquals("the list still shows the old rows", GROUP, controller.items.single().id)
            assertEquals(emptyList<ChatListItem>(), controller.launcherTargets())

            controller.recompute()
            controller.installGroupRecordSnapshot(emptyMap())
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            controller.launcherTargets()
            assertEquals("new group records are projected before they are published", 1, projections())
        }
    }

    /** A keyed read can bring a new title with an unchanged row, which schedules no publication (#5602). */
    @Test
    fun launcherTargetsFollowATitleReplacedWithoutAPublication() {
        withController(testAppState()) { controller ->
            assertEquals(GROUP, launcherTitle(controller))
            controller.selectedPresentationsByGroup += GROUP to namedPresentation("Renamed")
            controller.foldChatRow(row())
            assertEquals("Renamed", launcherTitle(controller))

            controller.recompute()
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            assertEquals("Renamed", launcherTitle(controller))
            assertEquals("the new publication is reused again", 0, projections())
        }
    }

    /** An open chat can replace the account's cached roster, which names a chat that has none of its own yet. */
    @Test
    fun launcherTargetsFollowACachedRosterReplacedWithoutAPublication() {
        val appState = testAppState()
        appState.cacheGroupMemberSnapshot(ACCOUNT_REF, GROUP, roster("b"))
        withController(appState) { controller ->
            assertEquals("b".repeat(64), launcherPeer(controller))
            appState.cacheGroupMemberSnapshot(ACCOUNT_REF, GROUP, roster("c"))
            assertEquals("c".repeat(64), launcherPeer(controller))
            assertEquals("unpublished", "b".repeat(64), controller.items.single().presentationOtherMemberAccount)

            controller.recompute()
            ShadowTrace.reset()
            ShadowTrace.setEnabled(true)
            assertEquals("c".repeat(64), launcherPeer(controller))
            assertEquals("the new publication is reused again", 0, projections())
        }
    }

    /** Chats alike in name and time keep one order, active before archived, whichever the list itself puts first. */
    @Test
    fun alikeChatsKeepOneOrderInTheLauncher() {
        withController(testAppState()) { controller ->
            listOf("twin-b", "twin-a").forEach { id -> addChat(controller, id, sortAt = 0uL, name = "Twins") }
            addChat(controller, "twin-0", sortAt = 0uL, name = "Twins") { it.copy(archived = true) }
            controller.recompute()
            val reused = controller.launcherTargets()
            assertEquals(listOf(GROUP, "twin-a", "twin-b", "twin-0"), reused.map { it.group.groupIdHex })
            assertEquals(controller.forwardTargets(), reused)
        }
    }

    /** Folds one more named chat into the controller without publishing it. */
    private fun addChat(
        controller: ChatsController,
        id: String,
        sortAt: ULong,
        name: String = id,
        change: (AppGroupRecordFfi) -> AppGroupRecordFfi = { it },
    ) {
        val group = change(StateRecords.groupRecord(groupIdHex = id, nostrGroupIdHex = "nostr-$id", name = name))
        val chat = row().copy(groupIdHex = id, title = name, groupName = name, activitySortAt = sortAt)
        controller.applyChatListRow(
            chat.copy(
                // Without any time, arrival order doesn't decide between chats either.
                conversationCreatedAt = sortAt,
                updatedAt = sortAt,
                archived = group.archived,
                pendingConfirmation = group.pendingConfirmation,
            ),
        )
        controller.applyLocalGroupUpdate(group)
    }

    /** A direct chat's roster: the test account and the person whose id repeats [peer]. */
    private fun roster(peer: String): List<AppGroupMemberRecordFfi> {
        val members = listOf(ACCOUNT_ID, peer.repeat(64))
        return members.map { StateRecords.groupMember(it, local = it == ACCOUNT_ID) }
    }

    /** The other person in the only launcher target, who names it. */
    private fun launcherPeer(controller: ChatsController): String? {
        val target = controller.launcherTargets().single()
        return target.presentationOtherMemberAccount
    }

    /** The unread count of the only launcher target. */
    private fun launcherUnread(controller: ChatsController): ULong? {
        val target = controller.launcherTargets().single()
        return target.projection?.unreadCount
    }

    /** The title of the only launcher target, as its shortcut shows it. */
    private fun launcherTitle(controller: ChatsController): String {
        val target = controller.launcherTargets().single()
        return chatListItemTitle(target, { null }, { "unknown" }, TITLES)
    }

    /** What MDK selects for a chat called [title]. */
    private fun namedPresentation(title: String) =
        ConversationPresentationFfi(
            PresentationTextFfi.Literal(title),
            SelectedAvatarFfi.Placeholder(GROUP, PresentationSourceFfi.GROUP_FALLBACK),
            PresentationSourceFfi.GROUP_FALLBACK,
            PresentationSourceFfi.GROUP_FALLBACK,
            null,
            PresentationResolutionFfi.FALLBACK,
        )

    /** Seeds one published row through the real controller, runs [block] and clears the controller. */
    private fun withController(
        appState: WhiteNoiseAppState,
        block: (ChatsController) -> Unit,
    ) {
        val controller =
            ChatsController(
                appState = appState,
                initialAccountRef = ACCOUNT_REF,
                memberSnapshotLoader = { _, _ -> emptyList() },
            )
        try {
            controller.setChatListVisible(false)
            controller.applyChatListRow(row())
            controller.applyLocalGroupUpdate(
                StateRecords.groupRecord(groupIdHex = GROUP, nostrGroupIdHex = "nostr-$GROUP", name = GROUP),
            )
            controller.setChatListVisible(true)
            block(controller)
        } finally {
            controller.onCleared()
        }
    }

    /** Full retained-window projections recorded since the last trace reset. */
    private fun projections(): Int = ShadowTrace.getPreviousSections().count { it == CHAT_LIST_PROJECTION_TRACE }

    /** The seeded native row with no unread messages. */
    private fun row() =
        StateRecords.chatListRow(
            groupIdHex = GROUP,
            title = GROUP,
            conversationCreatedAt = 1uL,
            activitySortAt = 1uL,
        )

    /** A newer native update carrying [count] unread messages. */
    private fun unreadRow(count: ULong) = row().copy(hasUnread = true, unreadCount = count, updatedAt = 1uL + count)

    /** A complete MDK attention total for the test account. */
    private fun readySnapshot(unread: ULong): AccountAttentionSnapshotFfi {
        val total = AccountAttentionTotalFfi(unread, 0uL, unread, 0uL)
        val entry = AccountAttentionEntryFfi(ACCOUNT_ID, AccountAttentionStateFfi.Ready(total))
        return AccountAttentionSnapshotFfi("generation", 1uL, listOf(entry))
    }

    /** An in-memory account shell with no native runtime. */
    private fun testAppState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = ApplicationProvider.getApplicationContext<Context>(),
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { null },
            accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = ACCOUNT_ID)),
            activeAccountRef = ACCOUNT_REF,
        )

    private companion object {
        const val ACCOUNT_REF = "account"
        const val GROUP = "group-a"
        val ACCOUNT_ID = "a".repeat(64)
        val TITLES = GroupTitleCopy("Invite from %1\$s", { count -> "Group of $count people" }, "unknown")
    }
}
