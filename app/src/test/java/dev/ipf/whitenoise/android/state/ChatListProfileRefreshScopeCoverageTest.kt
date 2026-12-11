package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMemberIdsFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListSubscriptionUpdateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Enforces that chat-list profile refreshes stay bounded to rendered identities (last-message sender,
 * pending-invite welcomer/peer, and unnamed 2-person DM peer) and defer all relay refreshes while no
 * shell Activity is started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatListProfileRefreshScopeCoverageTest {
    private val controllers = mutableListOf<ChatsController>()

    @After
    fun tearDown() {
        controllers.forEach(ChatsController::onCleared)
        controllers.clear()
    }

    /** Named groups and 3+ member groups must never fan out roster/admin/welcomer refreshes on the chat list. */
    @Test
    fun namedAndLargeGroupsOnlyRefreshDisplayedIdentities() =
        runBlocking {
            val requested = CopyOnWriteArrayList<String>()
            val controller = controllerRecordingRefreshes(requested)
            installMixedChatList(controller)

            val namedGroupMembers = (1..40).map { "member-$it" } + SELF_ID
            val unnamedLargeMembers = listOf(SELF_ID, "u-peer-1", "u-peer-2", "u-peer-3")
            val dmMembers = listOf(SELF_ID, DM_PEER_ID)
            val inviteMembers = listOf(SELF_ID, INVITE_PEER_ID)

            controller.requestWindowGroupProfiles()
            controller.applyInitialMemberIdProjections(
                projections =
                    listOf(
                        AppGroupMemberIdsFfi(NAMED_GROUP_ID, namedGroupMembers, emptyList()),
                        AppGroupMemberIdsFfi(UNNAMED_LARGE_ID, unnamedLargeMembers, emptyList()),
                        AppGroupMemberIdsFfi(DM_GROUP_ID, dmMembers, emptyList()),
                        AppGroupMemberIdsFfi(PENDING_INVITE_ID, inviteMembers, emptyList()),
                    ),
                activeAccountIdHex = SELF_ID,
            )
            controller.applyFetchedMemberSnapshot(
                groupIdHex = NAMED_GROUP_ID,
                members = namedGroupMembers.map(::memberRecord),
                epoch = controller.bindEpoch,
                cacheEpoch = controller.memberCacheEpoch,
                scheduleRecomputeAfterPublish = false,
            )
            controller.applyLocalGroupProjection(
                record =
                    groupRecord(
                        groupIdHex = UNNAMED_LARGE_ID,
                        name = "",
                        admins = listOf("admin-4"),
                    ),
                members = unnamedLargeMembers.map(::memberRecord),
            )
            controller.requestChatRowProfiles(
                chatRow(NAMED_GROUP_ID, groupName = "Large Engineering Group", sender = LAST_SENDER_ID),
            )

            val expected = setOf(INVITER_ID, DM_PEER_ID, LAST_SENDER_ID)
            awaitRequests(requested, expected)
            assertEquals(expected, requested.toSet())
        }

    /** Stopped-host updates must defer all chat-list profile refreshes until the host Activity starts. */
    @Test
    fun stoppedHostDefersAllChatListProfileRefreshesUntilStart() =
        runBlocking {
            val requested = CopyOnWriteArrayList<String>()
            val controller = controllerRecordingRefreshes(requested)
            controller.setChatListHostStarted(false)

            val dmGroup = groupRecord(groupIdHex = DM_GROUP_ID, name = "")
            val inviteGroup =
                groupRecord(
                    groupIdHex = PENDING_INVITE_ID,
                    name = "",
                    welcomerAccountIdHex = INVITER_ID,
                    pendingConfirmation = true,
                )
            controller.installGroupRecordSnapshot(mapOf(DM_GROUP_ID to dmGroup, PENDING_INVITE_ID to inviteGroup))
            controller.applyChatListSubscriptionUpdate(
                ACCOUNT_REF,
                ChatListSubscriptionUpdateFfi.Snapshot(
                    trigger = ChatListUpdateTriggerFfi.SNAPSHOT_REFRESH,
                    rows =
                        listOf(
                            chatRow(DM_GROUP_ID, groupName = "", sender = LAST_SENDER_ID),
                            chatRow(PENDING_INVITE_ID, groupName = "", sender = null, pendingConfirmation = true),
                        ),
                ),
            )
            controller.requestWindowGroupProfiles()
            controller.applyInitialMemberIdProjections(
                projections = listOf(AppGroupMemberIdsFfi(DM_GROUP_ID, listOf(SELF_ID, DM_PEER_ID), emptyList())),
                activeAccountIdHex = SELF_ID,
            )

            assertTrue("stopped host must mark pendingStoppedProfileRefresh", controller.pendingStoppedProfileRefresh)
            assertTrue("stopped host must not start relay profile refreshes", requested.isEmpty())

            controller.setChatListHostStarted(true)
            val expected = setOf(LAST_SENDER_ID, INVITER_ID, DM_PEER_ID)
            awaitRequests(requested, expected)
            assertFalse(
                "starting host must clear pendingStoppedProfileRefresh",
                controller.pendingStoppedProfileRefresh,
            )
            assertEquals(expected, requested.toSet())
        }

    /** A DM row re-entering the window after a stopped-host eviction refreshes its cached peer on entry. */
    @Test
    fun reenteringDmRowRefreshesCachedPeerWhileHostStarted() =
        runBlocking {
            val requested = CopyOnWriteArrayList<String>()
            val controller = controllerRecordingRefreshes(requested)
            controller.setChatListHostStarted(false)
            controller.installGroupRecordSnapshot(
                mapOf(DM_GROUP_ID to groupRecord(groupIdHex = DM_GROUP_ID, name = "")),
            )
            controller.applyInitialMemberIdProjections(
                projections = listOf(AppGroupMemberIdsFfi(DM_GROUP_ID, listOf(SELF_ID, DM_PEER_ID), emptyList())),
                activeAccountIdHex = SELF_ID,
            )
            assertTrue("stopped host must not start refresh", requested.isEmpty())

            // Host starts while the DM row is outside the window, clearing pendingStoppedProfileRefresh.
            controller.setChatListHostStarted(true)
            assertTrue("evicted row is not refreshed while off-window", requested.isEmpty())

            // When the DM row later enters the window, requestChatRowProfiles refreshes its cached peer.
            val dmRow = chatRow(DM_GROUP_ID, groupName = "", sender = null, kind = ChatConversationKindFfi.DIRECT)
            controller.requestChatRowProfiles(dmRow)
            awaitRequests(requested, setOf(DM_PEER_ID))
            assertEquals(setOf(DM_PEER_ID), requested.toSet())
        }

    /** Incoming named row metadata takes precedence over a stale unnamed group record. */
    @Test
    fun incomingNamedTwoPersonRowDoesNotRefreshPeerFromStaleUnnamedGroupRecord() =
        runBlocking {
            val requested = CopyOnWriteArrayList<String>()
            val controller = controllerRecordingRefreshes(requested)
            controller.setChatListHostStarted(false)
            controller.installGroupRecordSnapshot(
                mapOf(DM_GROUP_ID to groupRecord(groupIdHex = DM_GROUP_ID, name = "")),
            )
            controller.applyInitialMemberIdProjections(
                projections = listOf(AppGroupMemberIdsFfi(DM_GROUP_ID, listOf(SELF_ID, DM_PEER_ID), emptyList())),
                activeAccountIdHex = SELF_ID,
            )
            controller.setChatListHostStarted(true)

            val namedRow = chatRow(DM_GROUP_ID, groupName = "Renamed Two-Person Chat", sender = LAST_SENDER_ID)
            controller.requestChatRowProfiles(namedRow)
            awaitRequests(requested, setOf(LAST_SENDER_ID))
            assertEquals(setOf(LAST_SENDER_ID), requested.toSet())
        }

    /** Source coverage: every ChatsController roster/row profile refresh path routes through the bounded helpers. */
    @Test
    fun chatsControllerSourcesEnforceBoundedHostStartedProfileRefresh() {
        val requests = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/$GROUP_REQUESTS_FILE")
        val initial = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/$INITIAL_MEMBERS_FILE")
        val snapshots = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/$MEMBER_SNAPSHOTS_FILE")
        val projection = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/$PROJECTION_FILE")
        val controller = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/$CONTROLLER_FILE")

        assertFalse("initial members must not fan out raw rosters", RAW_ROSTER_FANOUT in initial)
        assertFalse("fetched snapshots must not fan out raw rosters", RAW_ROSTER_FANOUT in snapshots)
        assertFalse("local group projection must not fan out raw rosters", RAW_ROSTER_FANOUT in projection)
        assertTrue(
            "requestGroupProfiles must gate on pendingConfirmation",
            "group.pendingConfirmation" in requests.functionBody("requestGroupProfiles"),
        )
        assertFalse(
            "requestGroupProfiles must not fan out group.admins on chat-list rows",
            "group.admins" in requests.functionBody("requestGroupProfiles"),
        )
        assertTrue(
            "requestWindowGroupProfiles must check isHostStarted",
            "presentationLifetime.isHostStarted" in requests.functionBody("requestWindowGroupProfiles"),
        )
        assertTrue(
            "requestChatRowProfiles must route through host-started gate",
            "requestChatRowProfilesIfHostStarted" in controller.functionBody("requestChatRowProfiles"),
        )
    }

    /** Installs a named large group, an unnamed 4-person group, a 2-person DM, and a pending invite. */
    private fun installMixedChatList(controller: ChatsController) {
        controller.installGroupRecordSnapshot(
            mapOf(
                NAMED_GROUP_ID to
                    groupRecord(
                        groupIdHex = NAMED_GROUP_ID,
                        name = "Large Engineering Group",
                        admins = listOf("admin-1", "admin-2", "admin-3"),
                        welcomerAccountIdHex = "old-welcomer",
                    ),
                UNNAMED_LARGE_ID to
                    groupRecord(
                        groupIdHex = UNNAMED_LARGE_ID,
                        name = "",
                        admins = listOf("admin-4"),
                    ),
                DM_GROUP_ID to groupRecord(groupIdHex = DM_GROUP_ID, name = ""),
                PENDING_INVITE_ID to
                    groupRecord(
                        groupIdHex = PENDING_INVITE_ID,
                        name = "",
                        welcomerAccountIdHex = INVITER_ID,
                        admins = listOf("invite-admin-1", "invite-admin-2"),
                        pendingConfirmation = true,
                    ),
            ),
        )
        controller.replaceChatRows(
            listOf(
                chatRow(NAMED_GROUP_ID, groupName = "Large Engineering Group", sender = LAST_SENDER_ID),
                chatRow(UNNAMED_LARGE_ID, groupName = "", sender = null),
                chatRow(DM_GROUP_ID, groupName = "", sender = null, kind = ChatConversationKindFfi.DIRECT),
                chatRow(PENDING_INVITE_ID, groupName = "", sender = null, pendingConfirmation = true),
            ),
        )
    }

    /** Creates a ChatsController backed by an AppState that records relay profile refresh requests. */
    private fun controllerRecordingRefreshes(requested: CopyOnWriteArrayList<String>): ChatsController {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoDrafts),
                accountIdHexResolver = { null },
                accounts = listOf(StateRecords.accountSummary(label = ACCOUNT_REF, accountIdHex = SELF_ID)),
                activeAccountRef = ACCOUNT_REF,
                profileReader = { null },
                profileRefreshRequest = { id -> requested += id },
            )
        return ChatsController(
            appState = appState,
            initialAccountRef = ACCOUNT_REF,
            memberSnapshotLoader = { _, _ -> emptyList() },
        ).also { controllers += it }
    }

    /** Waits briefly until the asynchronous profileScope coroutines deliver every expected refresh id. */
    private suspend fun awaitRequests(
        requested: CopyOnWriteArrayList<String>,
        expected: Set<String>,
    ) {
        val deadlineNanos = System.nanoTime() + WAIT_TIMEOUT_NANOS
        while (!requested.toSet().containsAll(expected) && System.nanoTime() < deadlineNanos) {
            CompletableDeferred<Unit>().also { it.complete(Unit) }.await()
            Thread.sleep(POLL_MS)
        }
        // Brief settle window so any unexpected extra requests also land before asserting exact equality.
        Thread.sleep(SETTLE_MS)
    }

    /** Builds a group record fixture for chat-list profile refresh tests. */
    private fun groupRecord(
        groupIdHex: String,
        name: String,
        admins: List<String> = emptyList(),
        welcomerAccountIdHex: String? = null,
        pendingConfirmation: Boolean = false,
    ) = StateRecords.groupRecord(
        groupIdHex = groupIdHex,
        nostrGroupIdHex = "nostr-$groupIdHex",
        name = name,
        admins = admins,
        welcomerAccountIdHex = welcomerAccountIdHex,
        pendingConfirmation = pendingConfirmation,
    )

    /** Builds a minimal chat-list row for profile-refresh scoping tests. */
    private fun chatRow(
        groupIdHex: String,
        groupName: String,
        sender: String?,
        pendingConfirmation: Boolean = false,
        kind: ChatConversationKindFfi = ChatConversationKindFfi.GROUP,
    ) = StateRecords.chatListRow(
        selfMembership = SelfMembershipFfi.MEMBER,
        groupIdHex = groupIdHex,
        groupName = groupName,
        title = groupName,
        pendingConfirmation = pendingConfirmation,
        lastMessage =
            sender?.let {
                StateRecords.chatListPreview(
                    messageIdHex = "msg-$groupIdHex",
                    sender = it,
                    plaintext = "hi",
                    timelineAt = 1uL,
                )
            },
        activitySortAt = 1uL,
        conversationKind = kind,
    )

    /** Builds a member record fixture with local flag matching self. */
    private fun memberRecord(accountIdHex: String) =
        AppGroupMemberRecordFfi(
            memberIdHex = accountIdHex,
            account = accountIdHex.takeIf { it == SELF_ID },
            local = accountIdHex == SELF_ID,
        )

    private object NoDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private companion object {
        const val ACCOUNT_REF = "acct-main"
        const val SELF_ID = "self-id"
        const val DM_PEER_ID = "dm-peer-id"
        const val INVITER_ID = "inviter-id"
        const val INVITE_PEER_ID = "invite-peer-id"
        const val LAST_SENDER_ID = "last-sender-id"
        const val NAMED_GROUP_ID = "group-named"
        const val UNNAMED_LARGE_ID = "group-unnamed-large"
        const val DM_GROUP_ID = "group-dm"
        const val PENDING_INVITE_ID = "group-pending-invite"
        const val GROUP_REQUESTS_FILE = "ChatsControllerGroupProfileRequests.kt"
        const val INITIAL_MEMBERS_FILE = "ChatsControllerInitialMembers.kt"
        const val MEMBER_SNAPSHOTS_FILE = "ChatsControllerMemberSnapshots.kt"
        const val PROJECTION_FILE = "ChatsControllerProjection.kt"
        const val CONTROLLER_FILE = "ChatsController.kt"
        const val RAW_ROSTER_FANOUT = ".forEach(appState::requestProfile)"
        const val WAIT_TIMEOUT_NANOS = 5_000_000_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 50L
    }
}
