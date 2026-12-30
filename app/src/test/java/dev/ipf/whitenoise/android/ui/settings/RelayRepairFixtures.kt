package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.marmotkit.RelayRepairApplyOutcomeFfi
import dev.ipf.marmotkit.RelayRepairEntryFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRepairScopeFfi
import dev.ipf.marmotkit.RelayRepairTagChangeFfi
import dev.ipf.marmotkit.RelayRepairTagDispositionFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.core.MarmotClient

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
    nip65Changes: List<RelayRepairTagChangeFfi> = emptyList(),
) = RelayRepairProposalFfi(
    scope = scope,
    mode = mode,
    proposalId = id,
    baseInboxEventId = null,
    baseNip65EventId = null,
    baseInboxCreatedAt = null,
    baseNip65CreatedAt = null,
    inboxChanges = emptyList(),
    nip65Changes = nip65Changes,
    adding = adding,
    removing = removing,
    retaining = retaining,
)

/** The Profile relays list's own change that drops [url] for [reason], which [repairEntry] merges with the inbox's. */
internal fun postingRemoval(
    url: String,
    reason: RelayRepairReasonFfi,
) = RelayRepairTagChangeFfi(
    disposition = RelayRepairTagDispositionFfi.REMOVED,
    url = url,
    rawFields = listOf("r", url),
    roles = POSTING_ROLES,
    reason = reason,
)

/** What MDK proposes for a new account's posting relays: [dropped] go because of their size limit, the rest stay. */
internal fun sizeLimitRepair(
    scope: RelayRepairScopeFfi,
    dropped: List<String>,
) = repairProposal(
    id = scope.name,
    scope = scope,
    removing = dropped.map { repairEntry(it, RelayRepairReasonFfi.EVENT_LIMIT_TOO_SMALL, POSTING_ROLES) },
    retaining = (MarmotClient.accountRelays - dropped.toSet()).map { repairEntry(it, roles = POSTING_ROLES) },
    nip65Changes = dropped.map { postingRemoval(it, RelayRepairReasonFfi.EVENT_LIMIT_TOO_SMALL) },
)

private val POSTING_ROLES = listOf(RelayRoleFfi.WRITE, RelayRoleFfi.READ)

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
