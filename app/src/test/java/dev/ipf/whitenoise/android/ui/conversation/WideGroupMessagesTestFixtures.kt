package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.WIDE_GROUP_MESSAGES_SETTING
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.saveSetting
import dev.ipf.whitenoise.android.state.settingOwner
import kotlinx.coroutines.runBlocking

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

/** Saves the wide-group-messages device default and waits for its commit. */
internal fun WhiteNoiseAppState.saveWideDevice(enabled: Boolean?) {
    saveWide(SettingScope.Device, enabled)
}

/** Saves [accountRef]'s wide-group-messages default and waits for its commit. */
internal fun WhiteNoiseAppState.saveWideAccount(
    enabled: Boolean?,
    accountRef: String? = activeAccountRef,
) {
    saveWide(SettingScope.Account(requireNotNull(settingOwner(accountRef))), enabled)
}

/** Saves the wide-group-messages choice of [groupIdHex] for [accountRef] and waits for its commit. */
internal fun WhiteNoiseAppState.saveWideChat(
    groupIdHex: String,
    enabled: Boolean?,
    accountRef: String? = activeAccountRef,
) {
    saveWide(SettingScope.Chat(requireNotNull(settingOwner(accountRef)), groupIdHex), enabled)
}

/** Saves [enabled] at [scope], or clears it when null, and waits for the commit. */
private fun WhiteNoiseAppState.saveWide(
    scope: SettingScope,
    enabled: Boolean?,
) {
    runBlocking { saveSetting(WIDE_GROUP_MESSAGES_SETTING, scope, enabled).getOrThrow() }
}
