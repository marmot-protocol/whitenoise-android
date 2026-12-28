package dev.ipf.whitenoise.android.maestro

import androidx.compose.runtime.Composable
import dev.ipf.marmotkit.RelayRepairEntryFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRepairScopeFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.ui.settings.AccountRelay
import dev.ipf.whitenoise.android.ui.settings.AccountRelayRole
import dev.ipf.whitenoise.android.ui.settings.NewRelayListConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.RelayDetailsScreen
import dev.ipf.whitenoise.android.ui.settings.RelayRepairPreview
import dev.ipf.whitenoise.android.ui.settings.RelayRepairSheet

/** Read-only synthetic relay state exercises the real details editor without publishing relay lists. */
@Composable
@Suppress("FunctionNaming")
internal fun MaestroRelayPresentation(fixture: MaestroPresentationFixture) {
    if (fixture.scenario == "extra-relay-new-list") {
        NewRelayListConfirmDialog(
            onConfirm = { fixture.finish("publish-handoff") },
            onDismiss = { error("The journey confirms the new list") },
        )
        return
    }
    if (fixture.scenario == "extra-relay-repair") {
        MaestroRelayRepairPresentation(fixture)
        return
    }
    RelayDetailsScreen(
        relay = AccountRelay("wss://fixture.example.invalid", setOf(AccountRelayRole.Profile)),
        lists = null,
        busy = false,
        onBack = { fixture.finish("dismiss") },
        onSetRole = { role, enabled ->
            check(role == AccountRelayRole.Profile && !enabled)
            fixture.finish("role-handoff")
        },
        onRemove = { error("Cancellation must not remove a relay") },
    )
}

/** A synthetic repair in the real preview, whose one confirmation hands back exactly the proposal on screen. */
@Composable
@Suppress("FunctionNaming")
private fun MaestroRelayRepairPresentation(fixture: MaestroPresentationFixture) {
    RelayRepairSheet(
        preview = RelayRepairPreview(SyntheticRelayRepair),
        busy = false,
        onConfirm = { proposal, _ ->
            check(proposal == SyntheticRelayRepair)
            fixture.finish("publish-handoff")
        },
        onDismiss = { error("Confirming must not dismiss the preview by itself") },
    )
}

/** One retired inbox relay to remove, one relay to add and one to keep. */
private val SyntheticRelayRepair =
    RelayRepairProposalFfi(
        scope = RelayRepairScopeFfi.ALL,
        mode = RelayRepairModeFfi.APPLICABLE,
        proposalId = "synthetic-repair",
        baseInboxEventId = null,
        baseNip65EventId = null,
        baseInboxCreatedAt = null,
        baseNip65CreatedAt = null,
        inboxChanges = emptyList(),
        nip65Changes = emptyList(),
        adding = listOf(inboxEntry("new", RelayRepairReasonFfi.RESTORES_MINIMUM_REDUNDANCY)),
        removing = listOf(inboxEntry("retired", RelayRepairReasonFfi.RETIRED)),
        retaining = listOf(inboxEntry("kept", reason = null)),
    )

/** An inbox relay named [name] on a domain that can never resolve. */
private fun inboxEntry(
    name: String,
    reason: RelayRepairReasonFfi?,
) = RelayRepairEntryFfi("wss://$name.example.invalid", listOf(RelayRoleFfi.INBOX), reason)
