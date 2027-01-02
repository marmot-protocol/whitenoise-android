package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.marmotkit.GroupCommitRefusedRelayFfi
import dev.ipf.marmotkit.MarmotInterface

/** Controller inputs the group recovery owner reads at call time. */
internal interface ConversationGroupRecoveryHost {
    val conversationAccountRef: String?
    val groupIdHex: String
    val runtimeGeneration: Int
    val conversationRuntimeGeneration: Int
    val controllerCleared: Boolean
    val timelineSessionLock: Any
    val freshGroupCreations: FreshGroupCreationRegistry
    val groupSync: GroupSyncStatus

    /** Whether the selected account's unfinished work is being retired. */
    fun isAccountTeardownRequested(): Boolean

    /** Invalidates the details screen's advisory account-devices capability read. */
    fun advanceAccountDevicesGroupRevision()

    /** Runs a call on the current MarmotKit runtime's IO dispatcher. */
    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    /** Reads persistent refusals for this account's group. Null means the read failed. */
    suspend fun readGroupCommitRefusal(
        account: String,
        groupIdHex: String,
    ): List<GroupCommitRefusedRelayFfi>?

    /** Publishes refusals after the caller has checked its conversation lifetime. */
    fun publishGroupCommitRefusal(refused: List<GroupCommitRefusedRelayFfi>)

    /** Reports a localized mutation failure and records its native cause. */
    fun recordMutationFailure(
        @StringRes title: Int,
        operationCode: String,
        throwable: Throwable,
    )

    /** Shows a brief notice in the current conversation. */
    fun presentConversationTransient(
        @StringRes titleRes: Int,
    )

    /** Refreshes the conversation's membership after a recovery mutation. */
    suspend fun reloadMembers()

    /** Reopens the timeline for the captured account after a recovery mutation. */
    suspend fun reloadTimeline(account: String)
}
