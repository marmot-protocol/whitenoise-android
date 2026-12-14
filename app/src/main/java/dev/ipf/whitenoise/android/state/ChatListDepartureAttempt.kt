package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi

/** Captured invocation state only; native membership is re-read before each departure or retry. */
internal class ChatListDepartureAttempt(
    val account: String,
    val groupId: String,
    val activeAccountId: String?,
    val isCurrent: () -> Boolean,
    val onStage: (ChatDepartureStage) -> Unit,
) {
    var members = emptyList<AppGroupMemberRecordFfi>()
    var cleanupOnly = false
    var retiredPredecessorOnly = false
    var demoted = false
    var soleMemberResult: Boolean? = null
}

/**
 * Raised at commit time when a retired predecessor's group id now resolves to an active or stitched successor group,
 * so local-only cleanup aborts without erasing the current group's history.
 */
internal class RetiredChatTargetChangedException(
    val row: ChatListRowFfi?,
    val group: AppGroupRecordFfi? = null,
) : IllegalStateException("Retired chat target changed before local cleanup")
