package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.isHexAccountId
import dev.ipf.whitenoise.android.state.noteOffWindowChange
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.share.profile
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.cancel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Three people called Alice who share the loaded [GROUP] with the user: [FRIEND] is followed, [KNOWN] has a direct chat
 * that a test puts into the [complete] chat list, and [STRANGER] has none. This device has the names in [stored], and
 * unless the start is [cold] the app has read them already.
 */
internal class DirectChatPeersFixture(
    stored: Map<String, String> = PEOPLE.associateWith { NAME },
    cold: Boolean = false,
) {
    /** How often the complete chat list was read. */
    val reads = AtomicInteger()

    /** Members of each chat, for the reads that ask for them. */
    val rosters = ConcurrentHashMap<String, List<AppGroupMemberRecordFfi>>()

    /** The chats whose members were read, once per read. */
    val rosterReads = ConcurrentLinkedQueue<String>()

    /** Runs in every such read before it ends. */
    @Volatile
    var duringRosterRead: suspend (String) -> Unit = {}

    /** Names that this device has without a profile. */
    val names = ConcurrentHashMap<String, String>()

    /** Everyone without a stored profile whose name was looked up, once per lookup. */
    val nameReads = ConcurrentLinkedQueue<String>()

    /** Runs in every such lookup before it ends. */
    @Volatile
    var duringNameRead: suspend (String) -> Unit = {}

    /** Everyone whose profile the relays were asked for. */
    val profileRequests = ConcurrentLinkedQueue<String>()

    private val conversations = mutableListOf<ConversationController>()

    /** What reading the complete chat list returns. */
    @Volatile
    var complete: suspend () -> List<PresentedChatRowFfi> = { emptyList() }

    val state =
        emptyAppState(
            profiles = stored.mapValuesTo(mutableMapOf()) { (_, name) -> profile(name) },
            profileRefresh = { profileRequests.add(it) },
            profileDisplayName = { person ->
                nameReads.add(person)
                duringNameRead(person)
                names[person]
            },
            accounts = listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_REF, "b9".repeat(32))),
            accountIdHex = { it.takeIf(::isHexAccountId) },
        ).also { state ->
            state.liveSubscriptionOverrides.chatList =
                ChatListLiveSubscriptions(
                    openChatListWindow = { _, _ -> error("no live window") },
                    openChats = { _, _ -> error("no live feed") },
                    presentedChatList = { _, _ ->
                        reads.incrementAndGet()
                        complete()
                    },
                )
            if (!cold) {
                stored.forEach { (person, name) ->
                    state.profiles.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(person, null, name, null))
                }
            }
        }

    val chats =
        ChatsController(
            state,
            initialAccountRef = ACCOUNT_REF,
            initialLocalSnapshot =
                AccountSwitchLocalSnapshot(
                    ACCOUNT_REF,
                    ACCOUNT_HEX,
                    emptyList(),
                    listOf(group(GROUP)),
                    emptyList(),
                    emptyList(),
                ),
            memberSnapshotLoader = { _, id ->
                rosterReads.add(id)
                duringRosterRead(id)
                checkNotNull(rosters[id]) { "roster failed" }
            },
        ).also {
            it.applyChatListRow(presentedRow(GROUP).row)
            it.applyLocalGroupDetails(group(GROUP), roster(*PEOPLE.toTypedArray()))
            state.attachChatsController(it)
        }

    /** Loads the direct chat with [person], as a message that arrives in it does; [change] changes its row. */
    fun load(
        id: String,
        person: String,
        change: ChatListRowFfi.() -> ChatListRowFfi = { this },
    ) {
        chats.applyChatListRow(directRow(id, change = change).row)
        chats.applyLocalGroupDetails(group(id).copy(name = ""), roster(person))
    }

    /** Reports that the user left the direct chat [id] on another device. Only the next complete list says so. */
    fun leaveElsewhere(id: String) {
        complete = { listOf(directRow(id) { copy(selfMembership = SelfMembershipFfi.LEFT) }) }
        chats.noteOffWindowChange(id)
    }

    /** Opens the loaded [GROUP], or while [pending] an invitation to it from [inviter]; [close] ends it. */
    fun conversation(
        pending: Boolean,
        inviter: String? = null,
    ) = ConversationController(
        appState = state,
        initialGroup = group(GROUP).copy(pendingConfirmation = pending, welcomerAccountIdHex = inviter),
        initialMemberSnapshot = GroupMemberSnapshot(roster(*PEOPLE.toTypedArray())),
        accountRefOverride = ACCOUNT_REF,
        groupRosterReader = { _, id -> groupRoster(id) },
    ).also { conversations += it }

    /** Replaces the block list with one that holds [person]. */
    fun block(person: String) {
        val blocked = BlockedUserFfi(person, isPrivate = false, createdAtMs = 1L)
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(1uL, listOf(blocked)), ACCOUNT_REF)
    }

    /** Activates [accountRef] without the surrounding runtime, whose setter is production-private. */
    fun activate(accountRef: String) {
        state.javaClass
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(state, accountRef)
    }

    /** Shows [content] for a user who follows [FRIEND] only. */
    fun show(
        rule: ComposeContentTestRule,
        content: @Composable () -> Unit,
    ) = show(rule::setContent, content)

    /** Shows [content] with the same account context when a saved-state tester owns composition. */
    fun show(
        setContent: (@Composable () -> Unit) -> Unit,
        content: @Composable () -> Unit,
    ) = setContent {
        val follows = FollowedPeople.of(listOf(FRIEND), ACCOUNT_HEX, checkNotNull(state.activeAccountRef))
        CompositionLocalProvider(LocalFollowedPeople provides follows) { content() }
    }

    /** Ends what the controller and the app state started. */
    fun close() {
        conversations.forEach { it.onCleared() }
        chats.onCleared()
        state.runtimeMirrors.blocks.stop()
        state.mutationsScope.cancel()
    }

    companion object {
        const val WARNING = "Similar name"
        const val NAME = "Alice"
        const val OTHER_REF = "bob"
        val GROUP = "c1".repeat(32)
        val OLDER = "c2".repeat(32)
        val FRIEND = "d1".repeat(32)
        val KNOWN = "d2".repeat(32)
        val STRANGER = "d3".repeat(32)
        val PEOPLE = listOf(FRIEND, KNOWN, STRANGER)

        /** The user and [others]. */
        fun roster(vararg others: String): List<AppGroupMemberRecordFfi> {
            val self = member(ACCOUNT_HEX, local = true)
            return listOf(self) + others.map { member(it, local = false) }
        }

        /** The user and the three people as current members of [id], none of them named by the group. */
        private fun groupRoster(id: String): GroupRosterFfi {
            val members =
                (PEOPLE + ACCOUNT_HEX).map { person ->
                    val self = person == ACCOUNT_HEX
                    GroupMemberDetailsFfi(
                        memberIdHex = person,
                        account = null,
                        local = self,
                        isAdmin = false,
                        isSelf = self,
                        npub = "npub-$person",
                        displayName = null,
                    )
                }
            return GroupRosterFfi(
                id,
                members,
                1uL,
                1uL,
                SelfMembershipFfi.MEMBER,
                members.size.toUInt(),
                GroupLifecycleStateFfi.STABLE,
            )
        }

        /** A row of the accepted direct chat [id] that may name [person]; [change] makes it another chat. */
        fun directRow(
            id: String,
            person: String? = null,
            change: ChatListRowFfi.() -> ChatListRowFfi = { this },
        ): PresentedChatRowFfi {
            val plain = presentedRow(id)
            val direct = plain.row.copy(title = "", groupName = "", conversationKind = ChatConversationKindFfi.DIRECT)
            return plain.copy(row = direct.change(), presentation = plain.presentation.copy(peerId = person))
        }
    }
}
