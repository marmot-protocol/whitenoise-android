package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.notifications.NotificationConversationUnavailableException

/**
 * Reads the exact pre-read chat-list row for a notification tap, accepting an authenticated
 * ReInit lineage successor returned by MDK. Probes authoritative group details on a null row so
 * a missing group settles as unavailable while unprojected lag stays inconclusive.
 */
internal suspend fun WhiteNoiseAppState.readNotificationChatListProjection(
    accountRef: String,
    groupIdHex: String,
): ChatListRowFfi =
    rethrowExactUnknownGroupAsUnavailable(groupIdHex) {
        val row = marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(accountRef, groupIdHex) }
        if (row != null && row.groupIdHex.isNotBlank()) return@rethrowExactUnknownGroupAsUnavailable row
        val resolvedId = marmotIo { groupDetails(accountRef, groupIdHex) }.group.groupIdHex.takeIf { it.isNotBlank() }
        if (resolvedId != null && !resolvedId.equals(groupIdHex, ignoreCase = true)) {
            val successorRow = marmotIo(MarmotTraceSection.CHAT_ROW_READ) { chatListRow(accountRef, resolvedId) }
            if (successorRow != null && successorRow.groupIdHex.isNotBlank()) {
                return@rethrowExactUnknownGroupAsUnavailable successorRow
            }
        }
        throw NoSuchElementException("notification chat-list projection unavailable")
    }

/** Translates an exact-group [MarmotKitException.UnknownGroup] into [NotificationConversationUnavailableException]. */
private suspend fun <T> rethrowExactUnknownGroupAsUnavailable(
    groupIdHex: String,
    block: suspend () -> T,
): T =
    try {
        block()
    } catch (failure: MarmotKitException.UnknownGroup) {
        if (!failure.groupIdHex.equals(groupIdHex, ignoreCase = true)) throw failure
        throw NotificationConversationUnavailableException()
    }
