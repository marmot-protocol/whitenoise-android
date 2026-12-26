package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.MutableState
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupMutationResultFfi
import dev.ipf.marmotkit.InviteMembersWithPlanResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A native group whose roster, rights and replies each test sets. Every removal and every change of an admin role is
 * recorded. [self] is the account's member id and [accountRef] its account.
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

    /** The role changes that reached native, as the member and whether they were to be an admin. */
    val roleCalls = CopyOnWriteArrayList<Pair<String, Boolean>>()

    /** People this device no longer lists although no relay has confirmed the change, so everyone else still does. */
    val unpublished = CopyOnWriteArrayList<String>()

    /** Real public keys by member id, for a test that shows or copies one. Everyone else gets a placeholder. */
    @Volatile var npubs = emptyMap<String, String>()

    /**
     * Runs whenever the group is read again, after the answer is settled and before it arrives. So a test can change
     * the app or the group while that answer is still on its way.
     */
    @Volatile var onRead: () -> Unit = {}

    @Volatile var onRemove: suspend (List<String>) -> GroupMutationResultFfi = { remove(it) }

    @Volatile var onRole: suspend (String, Boolean) -> GroupMutationResultFfi = { id, admin -> setRole(id, admin) }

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

    /**
     * Replies as MDK does: unlike [remove] for people, it gives [id] the role on this device only once a relay has the
     * change. [shown] says otherwise.
     */
    fun setRole(
        id: String,
        admin: Boolean,
        disposition: SendAcceptDispositionFfi = SendAcceptDispositionFfi.PUBLISHED,
        shown: Boolean = disposition == SendAcceptDispositionFfi.PUBLISHED,
    ): GroupMutationResultFfi {
        if (shown) admins = if (admin) admins + id else admins - id
        if (disposition != SendAcceptDispositionFfi.PUBLISHED) unpublished += id
        return state().also { it.summary = it.summary.copy(acceptDisposition = disposition) }
    }

    /** Records one role change, then replies as the test scripted. */
    private suspend fun changeRole(
        id: String,
        admin: Boolean,
    ): GroupMutationResultFfi {
        roleCalls += id to admin
        return onRole(id, admin)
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

                /** Makes someone an admin as the test scripted. */
                override suspend fun promoteAdminDetailed(
                    accountRef: String,
                    groupIdHex: String,
                    memberRef: String,
                ) = changeRole(memberRef, admin = true)

                /** Takes the role from someone else as the test scripted. */
                override suspend fun demoteAdminDetailed(
                    accountRef: String,
                    groupIdHex: String,
                    memberRef: String,
                ) = changeRole(memberRef, admin = false)

                /** Takes the role from the account itself as the test scripted. */
                override suspend fun selfDemoteAdminDetailed(
                    accountRef: String,
                    groupIdHex: String,
                ) = changeRole(self, admin = false)

                /** The members and rights on this device, or an error while the list is unreadable. */
                override suspend fun groupDetails(
                    accountRef: String,
                    groupIdHex: String,
                ): GroupDetailsFfi {
                    val answer = state().details
                    onRead()
                    if (!readable) throw MarmotKitException.Runtime("unreadable")
                    return answer
                }

                /** The fresh read of members and rights, counted, or an error while the list is unreadable. */
                override suspend fun groupConversationSnapshot(
                    accountRef: String,
                    groupIdHex: String,
                ): GroupConversationSnapshotFfi {
                    reads += 1
                    val answer = state()
                    onRead()
                    if (!readable) throw MarmotKitException.Runtime("unreadable")
                    return GroupConversationSnapshotFfi(answer.details, answer.managementState)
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

                /** Continue on the undelivered warning always succeeds. */
                override suspend fun acknowledgeGroupCommitUndelivered(
                    accountRef: String,
                    groupIdHex: String,
                ) = true

                /** Nobody's keys have changed. */
                override suspend fun peerPqKeyAlerts(accountRef: String) = emptyList<PeerPqKeyAlertFfi>()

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

/** Goes to bob's account and back, each as its own request. The label is alice's again, in a later activation. */
internal fun WhiteNoiseAppState.visitAnotherAccountForTest() {
    for (account in listOf("bob", "alice")) {
        val request = accountSwitchHandoff.beginRequest(account)
        switchActiveAccountForTest(account)
        accountSwitchHandoff.finishRequest(request)
    }
}
