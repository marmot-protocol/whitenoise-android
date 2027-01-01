package dev.ipf.whitenoise.android.maestro

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.state.GroupRosterChangeResult
import dev.ipf.whitenoise.android.state.MessageDeleteCapability
import dev.ipf.whitenoise.android.state.OptimisticGroupRosterMutation
import dev.ipf.whitenoise.android.state.ProfileGroupPickerState
import dev.ipf.whitenoise.android.state.SubmittedMemberLabel
import dev.ipf.whitenoise.android.state.canAdministerMembersFromAuthoritativeRoster
import dev.ipf.whitenoise.android.state.cancelPendingInvite
import dev.ipf.whitenoise.android.state.currentRosterChangeOwner
import dev.ipf.whitenoise.android.state.refreshMembers
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.ui.conversation.AgentOperationDeleteDialog
import dev.ipf.whitenoise.android.ui.conversation.share.LocationPickerScreen
import dev.ipf.whitenoise.android.ui.group.DmAddToGroupsScreen
import dev.ipf.whitenoise.android.ui.group.GroupPendingInvite
import dev.ipf.whitenoise.android.ui.group.GroupPendingInviteRow
import kotlinx.coroutines.CompletableDeferred

/** Native-owned group/message identity is retained; the UI ports cannot delete, share or publish anything. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroNativePresentation(fixture: MaestroPresentationFixture) {
    when {
        fixture.scenario.startsWith("extra-native-viewer-") -> MaestroNativeViewerPresentation(fixture)
        fixture.scenario == "extra-native-shared-viewer" -> MaestroSharedLibraryViewerPresentation(fixture)
        fixture.scenario == "extra-native-library-menu" -> MaestroLibraryPresentation(fixture)
        fixture.scenario == "extra-native-agent-activity" -> MaestroAgentActivityPresentation(fixture)
        fixture.scenario == "extra-native-pending-invite-menu" -> PendingInviteMenuPresentation(fixture)
        fixture.scenario == "extra-native-dm-add-to-groups" ->
            DmAddToGroupsScreen(
                controller = checkNotNull(fixture.nativeController),
                target = RecipientSearch.Candidate(fixture.peerAccountIdHex, "Maestro Bob", npub = ""),
                state = ProfileGroupPickerState.empty(),
                onClose = { fixture.finish("dismiss") },
                onRetry = { error("A loaded group list must not offer Retry") },
                onAdd = { error("Dismissal must not add anyone to a group") },
            )
        fixture.scenario == "extra-native-location-cancel" ->
            LocationPickerScreen(
                hasFineGrant = false,
                onDismiss = { fixture.finish("dismiss") },
                onPick = { error("Cancellation must not hand off a location") },
                useDataConnection = false,
                locationLookup = { _, _ -> null },
            )
        else -> {
            val chat = checkNotNull(fixture.nativeChat)
            AgentOperationDeleteDialog(
                record = checkNotNull(chat.latest),
                controller = checkNotNull(fixture.nativeController),
                appState = fixture.appState,
                capability = MessageDeleteCapability(canDeleteForMe = true, canDeleteForEveryone = true),
                mine = true,
                senderDisplayName = "Maestro Alice",
                onDismiss = { fixture.finish("dismiss") },
            )
        }
    }
}

/** Exercises the actual pending row and local cancellation against the fixture's verified roster. */
@Composable
@Suppress("FunctionNaming")
private fun PendingInviteMenuPresentation(fixture: MaestroPresentationFixture) {
    val appState = fixture.appState
    val controller = checkNotNull(fixture.nativeController)
    val peer = checkNotNull(fixture.pendingInviteAccountIdHex)
    check(appState.accounts.any { it.accountIdHex == peer })
    val removed = remember { CompletableDeferred<Unit>() }
    var expectedNpub by remember { mutableStateOf("") }
    LaunchedEffect(controller) {
        controller.refreshMembers()
        check(controller.canAdministerMembersFromAuthoritativeRoster())
        check(controller.members.none { it.memberIdHex.equals(peer, ignoreCase = true) })
        expectedNpub = appState.resolveNpubForDisplay(peer)
        check(expectedNpub.startsWith("npub1"))
        val owner = checkNotNull(controller.currentRosterChangeOwner())
        val invite =
            OptimisticGroupRosterMutation.Invite(
                memberRefs = listOf(peer),
                memberLabels = mapOf(peer to SubmittedMemberLabel("Maestro Carol", expectedNpub)),
            )
        val confirmed =
            appState.groupRosterChanges.submit(owner, invite) { _, _ ->
                // This presentation fixture never hands the pending invitation to native.
                removed.await()
                GroupRosterChangeResult(listOf(false))
            }
        check(!confirmed && controller.pendingInviteMemberRefs.isEmpty())
        fixture.finish("remove-pending")
    }
    if (peer in controller.pendingInviteMemberRefs) {
        GroupPendingInviteRow(
            appState = appState,
            invite = GroupPendingInvite(peer, queued = false),
            controller = controller,
            onCopy = { copied ->
                check(copied == expectedNpub)
                fixture.record("copy-key")
            },
            onCancel = { target ->
                check(target == peer && controller.cancelPendingInvite(target))
                check(removed.complete(Unit))
            },
        )
    }
}
