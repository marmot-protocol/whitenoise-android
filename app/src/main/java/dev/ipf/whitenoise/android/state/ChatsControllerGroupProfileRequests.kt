package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi

/** Requests the welcomer and admin profiles a group row names. */
internal fun ChatsController.requestGroupProfiles(group: AppGroupRecordFfi) {
    appState.requestProfiles(listOfNotNull(group.welcomerAccountIdHex) + group.admins)
}

/**
 * Requests group profiles only for rows in the retained chat-list window. A group with no row is not drawn, and a
 * row entering the window later requests its group's profiles through [requestChatRowProfiles], so bind never fans
 * out over every group the account holds.
 */
internal fun ChatsController.requestWindowGroupProfiles() {
    groupRecordsById.values
        .filter { chatRowsByGroup.containsKey(chatRowKey(it.groupIdHex)) }
        .forEach(::requestGroupProfiles)
}
