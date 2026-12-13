package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot

/** Transcript fixtures for Wide group messages: a named incoming sender in a three-member group. */
open class WideGroupMessagesTestFixtures : ConversationRowSpacingFixtures() {
    /** Account ID of the incoming fixture messages' sender. */
    protected val incomingSender: String = message(1).record.sender

    /** Names the incoming sender so the in-bubble sender label renders visible text. */
    protected fun nameIncomingSender() {
        pollState.setContactNickname(incomingSender, SENDER_NAME)
    }

    /** Opens the poll fixture group with the self account, the incoming sender and one more member. */
    protected fun threeMemberController(): ConversationController {
        val roster = authoritativeRoster()
        val self = roster.members.first()
        val others =
            listOf(incomingSender, THIRD_MEMBER_ID).map { id ->
                self.copy(
                    memberIdHex = id,
                    account = null,
                    local = false,
                    isAdmin = false,
                    isSelf = false,
                    npub = "npub-$id",
                )
            }
        val members = listOf(self) + others
        return ConversationController(
            appState = pollState,
            initialGroup = group(),
            initialMemberSnapshot =
                GroupMemberSnapshot(
                    members.map { AppGroupMemberRecordFfi(it.memberIdHex, account = it.account, local = it.local) },
                ),
            groupRosterReader = { _, _ -> roster.copy(members = members, memberCount = members.size.toUInt()) },
            clockMillis = { pollClockMillis },
        )
    }

    protected companion object {
        const val SENDER_NAME = "Avery Lin"
        const val THIRD_MEMBER_ID = "0300000000000000000000000000000000000000000000000000000000000000"
    }
}
