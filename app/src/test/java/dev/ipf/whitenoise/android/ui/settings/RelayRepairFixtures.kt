package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.RelayRepairApplyOutcomeFfi
import dev.ipf.marmotkit.RelayRepairEntryFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRepairScopeFfi
import dev.ipf.marmotkit.RelayRoleFfi

/** One relay in a repair proposal, about the inbox list unless told otherwise. MDK gives kept relays no reason. */
internal fun repairEntry(
    url: String,
    reason: RelayRepairReasonFfi? = null,
    roles: List<RelayRoleFfi> = listOf(RelayRoleFfi.INBOX),
) = RelayRepairEntryFfi(url = url, roles = roles, reason = reason)

/** MDK's repair proposal [id] with the given changes, which MDK can apply unless [mode] says otherwise. */
internal fun repairProposal(
    id: String = "proposal",
    mode: RelayRepairModeFfi = RelayRepairModeFfi.APPLICABLE,
    scope: RelayRepairScopeFfi = RelayRepairScopeFfi.ALL,
    adding: List<RelayRepairEntryFfi> = emptyList(),
    removing: List<RelayRepairEntryFfi> = emptyList(),
    retaining: List<RelayRepairEntryFfi> = emptyList(),
) = RelayRepairProposalFfi(
    scope = scope,
    mode = mode,
    proposalId = id,
    baseInboxEventId = null,
    baseNip65EventId = null,
    baseInboxCreatedAt = null,
    baseNip65CreatedAt = null,
    inboxChanges = emptyList(),
    nip65Changes = emptyList(),
    adding = adding,
    removing = removing,
    retaining = retaining,
)

/** What MDK reports after applying a repair: the lists that were published and why another was not. */
internal fun repairOutcome(
    inbox: Boolean = false,
    nip65: Boolean = false,
    inboxError: String? = null,
    nip65Error: String? = null,
) = RelayRepairApplyOutcomeFfi(
    inboxPublished = inbox,
    nip65Published = nip65,
    inboxEventId = null,
    nip65EventId = null,
    inboxError = inboxError,
    nip65Error = nip65Error,
    health = health(),
)
