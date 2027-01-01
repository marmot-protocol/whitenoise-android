@file:Suppress("FunctionNaming", "MatchingDeclarationName") // PascalCase composables, file named for its feature.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.RelayRepairApplyOutcomeFfi
import dev.ipf.marmotkit.RelayRepairEntryFfi
import dev.ipf.marmotkit.RelayRepairModeFfi
import dev.ipf.marmotkit.RelayRepairProposalFfi
import dev.ipf.marmotkit.RelayRepairReasonFfi
import dev.ipf.marmotkit.RelayRepairScopeFfi
import dev.ipf.marmotkit.RelayRepairTagDispositionFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.RelayPublicationGuard
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.canonicalRelayForHealth
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/** Why the preview is shown again after a confirmed repair. */
internal enum class RelayRepairNotice(
    @param:StringRes val titleRes: Int,
    @param:StringRes val detailRes: Int,
) {
    /** The lists or their health changed since the preview, so MDK published nothing. */
    Stale(R.string.relay_repair_stale_title, R.string.relay_repair_stale_detail),

    /** Only profile relays were published, and they read back as previewed. */
    InboxNotPublished(R.string.relay_repair_partial_title, R.string.relay_repair_partial_inbox),

    /** Only the inbox list was published, and it reads back as previewed. */
    PostingNotPublished(R.string.relay_repair_partial_title, R.string.relay_repair_partial_posting),

    /** No list was confirmed: no relay accepted one, or the signer refused. */
    Failed(R.string.relay_repair_failed_title, R.string.relay_repair_failed_detail),

    /** Relays accepted a list, but it reads back differently or not at all. The other one may be unpublished. */
    Unconfirmed(R.string.relay_repair_unconfirmed_title, R.string.relay_repair_unconfirmed_detail),
}

/** What a confirmed repair ran into, with the [error] that ended a [RelayRepairNotice.Failed] attempt. */
internal data class RelayRepairProblem(
    val notice: RelayRepairNotice,
    val error: Throwable? = null,
)

/**
 * What the sheet shows: the [proposal] a confirmation would publish, if any, under what the last attempt ran into.
 * [unread] marks a proposal with changes the person has not seen, which they open before they can publish it.
 */
internal data class RelayRepairPreview(
    val proposal: RelayRepairProposalFfi?,
    val problem: RelayRepairProblem? = null,
    val unread: Boolean = false,
)

/**
 * MDK's repair for one account's relay lists. MDK alone decides what changes and why; this holds the latest
 * [proposal] Fix setup may offer and the [preview] the person is reading. The preview changes only through [open],
 * [close] and an attempt, so a confirmation always covers exactly what was on screen, and MDK refuses it once that is
 * out of date.
 */
@Stable
internal class RelayRepairState(
    private val propose: suspend (RelayRepairScopeFfi) -> RelayRepairProposalFfi,
    private val apply: suspend (RelayRepairProposalFfi) -> RelayRepairApplyOutcomeFfi,
    private val published: suspend (RelayListKind) -> List<String>,
    private val recordEdit: (RelayListChange) -> Unit = {},
) {
    var proposal by mutableStateOf<RelayRepairProposalFfi?>(null)
        private set
    var preview by mutableStateOf<RelayRepairPreview?>(null)
        private set

    /** Whether MDK has a repair that isn't offered, because each one [costsPostingRelays]. */
    var heldBack by mutableStateOf(false)
        private set

    /** Asks MDK for a repair while [warned]; without an active warning there is nothing to offer. */
    suspend fun plan(warned: Boolean) {
        val planned = if (warned) runCatchingCancellable { proposeAny() } else null
        proposal = planned?.getOrNull()
        heldBack = planned?.isSuccess == true && proposal == null
    }

    /** Opens the preview of the current proposal when MDK can apply it. */
    fun open() {
        preview = applicable()?.let(::RelayRepairPreview)
    }

    fun close() {
        preview = null
    }

    /**
     * Publishes [confirmed], the proposal that was on screen, and reads the lists back. Returns null once they match
     * it. Otherwise returns what went wrong, and an open preview then shows that with a new proposal, which needs a
     * new confirmation. An account this device was unlinked from can't publish at all, so it gets no new proposal.
     */
    suspend fun confirm(confirmed: RelayRepairProposalFfi): RelayRepairProblem? {
        val attempt = runCatchingCancellable { apply(confirmed) }
        val problem =
            attempt.fold(
                onSuccess = { outcome -> verify(confirmed, outcome)?.let(::RelayRepairProblem) },
                onFailure = { error ->
                    if (error is MarmotKitException.StaleRelayRepairProposal) {
                        RelayRepairProblem(RelayRepairNotice.Stale)
                    } else {
                        RelayRepairProblem(RelayRepairNotice.Failed, error)
                    }
                },
            )
        plan(warned = true)
        if (problem != null && preview != null) {
            val next = applicable().takeUnless { problem.error is MarmotKitException.AccountUnlinked }
            val seen = problem.notice != RelayRepairNotice.Stale && confirmed.shows(next)
            preview = RelayRepairPreview(next, problem, unread = next != null && !seen)
        }
        return problem
    }

    /**
     * Records the lists [outcome] says were published and compares each with what [confirmed] previewed. Only a list
     * that matches may be called updated, also when the other one was not published.
     */
    private suspend fun verify(
        confirmed: RelayRepairProposalFfi,
        outcome: RelayRepairApplyOutcomeFfi,
    ): RelayRepairNotice? {
        val kinds =
            listOfNotNull(
                RelayListKind.Inbox.takeIf { outcome.inboxPublished },
                RelayListKind.Nip65.takeIf { outcome.nip65Published },
            )
        kinds.forEach { kind -> confirmed.edit(kind)?.let(recordEdit) }
        return when {
            !kinds.all { kind -> readsBack(confirmed, kind) } -> RelayRepairNotice.Unconfirmed
            outcome.inboxError != null -> RelayRepairNotice.InboxNotPublished
            outcome.nip65Error != null -> RelayRepairNotice.PostingNotPublished
            else -> null
        }
    }

    /** Whether the account's [kind] list can be read and now names exactly the relays [confirmed] kept or added. */
    private suspend fun readsBack(
        confirmed: RelayRepairProposalFfi,
        kind: RelayListKind,
    ): Boolean {
        val expected = (confirmed.retaining + confirmed.adding).addresses(kind)
        return runCatchingCancellable { published(kind) }.getOrNull()?.map(::address)?.toSet() == expected
    }

    /**
     * MDK's proposal for both lists. When that needs manual review or [costsPostingRelays], one list may still have a
     * repair of its own, which MDK then proposes without touching the other: the inbox list first. Null when every
     * repair costs posting relays, so none is offered.
     */
    private suspend fun proposeAny(): RelayRepairProposalFfi? {
        val both = propose(RelayRepairScopeFfi.ALL)
        if (both.mode == RelayRepairModeFfi.NO_CHANGES || both.offered) return both
        return listOf(RelayRepairScopeFfi.INBOX_ONLY, RelayRepairScopeFfi.NIP65_ONLY)
            .firstNotNullOfOrNull { scope -> propose(scope).takeIf { it.offered } }
            ?: both.takeIf { it.mode == RelayRepairModeFfi.MANUAL_REVIEW }
    }

    private fun applicable() = proposal?.takeIf { it.mode == RelayRepairModeFfi.APPLICABLE }
}

/** Whether Fix setup may offer this repair: MDK can apply it, and it doesn't cost posting relays. */
private val RelayRepairProposalFfi.offered: Boolean
    get() = mode == RelayRepairModeFfi.APPLICABLE && !costsPostingRelays

/**
 * Whether this repair takes a relay out of profile relays only for its size limit. MDK measures that limit against
 * group events, which profile relays don't carry, so it would drop working relays, including ones new accounts start
 * with. The list's own changes say so; [RelayRepairProposalFfi.removing] merges a relay's reasons from both lists
 * into one. Goes away once MDK applies the limit to the inbox list only:
 * https://github.com/marmot-protocol/mdk/issues/4947
 */
private val RelayRepairProposalFfi.costsPostingRelays: Boolean
    get() =
        nip65Changes.any {
            it.disposition == RelayRepairTagDispositionFfi.REMOVED &&
                it.reason == RelayRepairReasonFfi.EVENT_LIMIT_TOO_SMALL
        }

/** The published lists this entry is about, Inbox first. Reading and posting are both the profile relays list. */
internal val RelayRepairEntryFfi.lists: List<RelayListKind>
    get() = roles.map { if (it == RelayRoleFfi.INBOX) RelayListKind.Inbox else RelayListKind.Nip65 }.distinct()

/** Every relay and role this repair removes or adds, to tell changes the person has read from new ones. */
private val RelayRepairProposalFfi.changes: Set<Triple<Boolean, String, RelayRoleFfi>>
    get() =
        listOf(false to removing, true to adding)
            .flatMap { (adds, entries) ->
                entries.flatMap { entry -> entry.roles.map { Triple(adds, address(entry.url), it) } }
            }.toSet()

/** Whether a person who read this repair has seen every change of the [next] one. */
private fun RelayRepairProposalFfi.shows(next: RelayRepairProposalFfi?) = changes.containsAll(next?.changes.orEmpty())

/** The addresses these entries name in one list. */
private fun List<RelayRepairEntryFfi>.addresses(kind: RelayListKind): Set<String> {
    val listed = filter { kind in it.lists }
    return listed.map { address(it.url) }.toSet()
}

/** The change a published repair made to one list, or null when it only dropped a duplicate or a role. */
private fun RelayRepairProposalFfi.edit(kind: RelayListKind): RelayListChange? {
    val kept = retaining.addresses(kind)
    val added = adding.addresses(kind) - kept
    val removed = removing.addresses(kind) - kept - added
    return RelayListChange(kind, added, removed).takeIf { added.isNotEmpty() || removed.isNotEmpty() }
}

/** One spelling per relay, so a list entry and MDK's canonical address compare equal. */
private fun address(url: String): String = canonicalRelayForHealth(url) ?: url.trim()

/**
 * The repair flow of [account], made anew for each account or runtime, so a preview never outlives its account. It is
 * planned again whenever [health] or [lists] change or an operation ends, which is a local read in MDK.
 */
@Composable
internal fun rememberRelayRepair(
    appState: WhiteNoiseAppState,
    account: String?,
    health: AccountRelayHealthFfi?,
    lists: AccountRelayListsFfi?,
): RelayRepairState? {
    val repair =
        remember(appState, account, appState.runtimeGeneration) {
            account?.let { ref ->
                RelayRepairState(
                    propose = { scope -> appState.marmotIo { proposeRelayRepair(ref, scope) } },
                    apply = { proposal -> appState.marmotIo { applyRelayRepair(ref, proposal) } },
                    published = { kind ->
                        appState.marmotIo {
                            when (kind) {
                                RelayListKind.Inbox -> accountRelayLists(ref).inbox.relays
                                RelayListKind.Nip65 -> accountNip65Relays(ref)
                            }
                        }
                    },
                    recordEdit = appState.relayOperationState(ref)::recordListEdit,
                )
            }
        }
    val busy = appState.relayOperationState(account).busy
    LaunchedEffect(repair, health, lists, busy) {
        if (!busy) repair?.plan(warned = health?.activeWarnings.orEmpty().isNotEmpty())
    }
    return repair
}

/**
 * Publishes the [confirmed] proposal of [repair] for [account]. A finished repair calls [finish] to leave the sheet and
 * says the lists were updated. A problem shows in the open sheet, or as the usual failure message once it is gone.
 * Nothing is shown after the person moved to another account; the publication itself stays with [account]. Returns
 * whether the repair finished.
 */
internal suspend fun WhiteNoiseAppState.publishRelayRepair(
    account: String,
    repair: RelayRepairState,
    confirmed: RelayRepairProposalFfi,
    finish: () -> Unit,
): Boolean {
    val guard = RelayPublicationGuard(this, account)
    val problem = repair.confirm(confirmed)
    val open = repair.preview != null
    guard.runIfCurrent {
        when {
            problem == null -> {
                if (open) finish()
                presentTransient(R.string.toast_relay_list_updated)
            }
            open -> Unit
            problem.error == null -> present(R.string.toast_relay_update_failed, problem.notice.detailRes)
            else ->
                presentFailure(
                    R.string.toast_relay_update_failed,
                    RELAY_REPAIR_OPERATION,
                    problem.error,
                    AppText.Resource(problem.notice.detailRes),
                )
        }
    }
    return problem == null
}

/** Names a failed repair in the report a person can copy. */
internal const val RELAY_REPAIR_OPERATION = "RELAY_REPAIR"
