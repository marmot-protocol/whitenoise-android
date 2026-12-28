package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.state.StateRecords

/** Creates a fresh named conversation record with the shared legacy media defaults. */
internal fun conversationTestGroup(
    groupId: String,
    name: String,
    adminId: String,
): AppGroupRecordFfi =
    StateRecords.groupRecord(
        groupIdHex = groupId,
        profilePresent = true,
        name = name,
        admins = listOf(adminId),
        nostrGroupIdHex = "03".repeat(32),
    )
