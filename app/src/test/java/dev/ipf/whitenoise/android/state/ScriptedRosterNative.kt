package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableState
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A native group whose roster, rights and removal reply each test sets. Every removal call is recorded. [self] is the
 * account's member id and [accountRef] its account.
 */
internal class ScriptedRosterNative(
    @Volatile var roster: List<String>,
    private val self: String = "alice",
    private val accountRef: String = "alice",
) {
    @Volatile var admins = listOf(self)

    @Volatile var readable = true

    @Volatile var reads = 0
    val calls = CopyOnWriteArrayList<List<String>>()
    val invited = CopyOnWriteArrayList<List<String>>()

    /** People this device no longer lists although no relay has confirmed the change, so everyone else still does. */
    val unpublished = CopyOnWriteArrayList<String>()

    /** Real public keys by member id, for a test that shows or copies one. Everyone else gets a placeholder. */
    @Volatile var npubs = emptyMap<String, String>()

    @Volatile var onRemove: suspend (List<String>) -> GroupMutationResultFfi = { remove(it) }

    /**
     * Replies as MDK does: it takes [ids] off this device's roster as soon as it accepts the change, also when
     * [disposition] says that no relay has confirmed it. [stillListed] of them stay on the roster all the same.
     */
    fun remove(
        ids: List<String>,
        disposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
        stillListed: List<String> = emptyList(),
    ): GroupMutationResultFfi {
        roster = roster - (ids - stillListed.toSet()).toSet()
        if (disposition != SendAcceptDispositionFfi.PUBLISHED) unpublished += ids
        return state().also { it.summary = it.summary.copy(acceptDisposition = disposition) }
    }

    /** The current roster and rights as one native reply. */
    fun state(): GroupMutationResultFfi =
        testGroupMutationResult(roster, admins, self, accountRef).also {
            it.details.group = memberAdministrationTestGroup(admins)
            it.details.mlsState = it.details.mlsState.copy(groupIdHex = "group")
        }

    /** Wraps this script in the runtime the controller calls. */
    fun runtime(): AppMarmotRuntime {
        val delegated = invitationFailureRuntime(IllegalStateException("synthetic"), mutableListOf()).marmot
        val native =
            object : MarmotInterface by delegated {
                /** A member row opens a profile, and so can be held, only once the person's public key is known. */
                override fun npub(accountIdHex: String): String = npubs[accountIdHex] ?: "npub1$accountIdHex"

                /** Records the call, then replies as the test scripted. */
                override suspend fun removeMembersDetailed(
                    accountRef: String,
                    groupIdHex: String,
                    memberRefs: List<String>,
                ): GroupMutationResultFfi {
                    calls += memberRefs.toList()
                    return onRemove(memberRefs)
                }

                /** The fresh read of members and rights, counted, or an error while the list is unreadable. */
                override suspend fun groupConversationSnapshot(
                    accountRef: String,
                    groupIdHex: String,
                ): GroupConversationSnapshotFfi {
                    reads += 1
                    if (!readable) throw MarmotKitException.Runtime("unreadable")
                    return state().let { GroupConversationSnapshotFfi(it.details, it.managementState) }
                }

                /** Records the invited people and adds them at once. */
                override suspend fun inviteMembersWithPlan(
                    accountRef: String,
                    groupIdHex: String,
                    memberRefs: List<String>,
                    initialAdminRefs: List<String>,
                ): InviteMembersWithPlanResultFfi {
                    invited += memberRefs.toList()
                    roster = roster + memberRefs
                    return state().asTestPlanInviteResult(memberRefs)
                }

                /** Continue on the device warning always succeeds. */
                override suspend fun acknowledgeGroupCatchingUp(
                    accountRef: String,
                    groupIdHex: String,
                ) = true

                /** No delivery is tracked for this group. */
                override suspend fun groupCommitDelivery(
                    accountRef: String,
                    groupIdHex: String,
                ) = null
            }
        return AppMarmotRuntime("scripted-roster-test", native)
    }
}

/** Moves the active account the way a switch does, without the rest of the switch. */
@Suppress("UNCHECKED_CAST")
internal fun WhiteNoiseAppState.switchActiveAccountForTest(accountRef: String) {
    val field = WhiteNoiseAppState::class.java.getDeclaredField("activeAccountRef\$delegate")
    field.isAccessible = true
    (field.get(this) as MutableState<String?>).value = accountRef
}
