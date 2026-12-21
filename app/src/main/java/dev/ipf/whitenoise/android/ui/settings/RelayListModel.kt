package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.MissingRelayListKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.RelayAddressAttention
import dev.ipf.whitenoise.android.state.RelayListChange
import dev.ipf.whitenoise.android.state.RelayListKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isAcceptableRelayUrl
import dev.ipf.whitenoise.android.state.normalizeRelayUrls
import dev.ipf.whitenoise.android.state.relayAddressAttention
import dev.ipf.whitenoise.android.state.whiteNoiseDefaultRelays
import java.net.URI
import java.util.WeakHashMap

/** Every relay in either list, in first-seen order, with the lists it serves. */
internal fun accountRelays(lists: AccountRelayListsFfi): List<AccountRelay> {
    val roles = linkedMapOf<String, MutableSet<AccountRelayRole>>()
    AccountRelayRole.entries.forEach { role ->
        lists.relaysFor(role.kind).forEach { url -> roles.getOrPut(url.trim()) { linkedSetOf() } += role }
    }
    return roles.map { (url, set) -> AccountRelay(url, set) }
}

/** Relays of one list kind. */
internal fun AccountRelayListsFfi.relaysFor(kind: RelayListKind): List<String> =
    when (kind) {
        RelayListKind.Nip65 -> nip65.relays
        RelayListKind.Inbox -> inbox.relays
    }

/**
 * True when each list already holds White Noise's defaults for it, so Restore default relays has nothing to do. An
 * entry that does not normalize, such as an insecure imported relay, is one Restore would remove, so it counts.
 */
internal fun AccountRelayListsFfi.usesDefaultRelays(): Boolean =
    RelayListKind.entries.all { kind ->
        val stored = relaysFor(kind)
        stored.all(::isAcceptableRelayUrl) &&
            normalizeRelayUrls(stored).toSet() == normalizeRelayUrls(whiteNoiseDefaultRelays(kind)).toSet()
    }

/** Published, Missing, or Status unavailable while there is no projection to read. */
@StringRes
internal fun relayListStatusRes(
    lists: AccountRelayListsFfi?,
    kind: MissingRelayListKindFfi,
): Int =
    when {
        lists == null -> R.string.relay_list_status_unavailable
        kind in lists.missing -> R.string.relay_list_missing
        else -> R.string.relay_list_published
    }

/** The explainer beneath the relay lists, matching whichever status they are in. */
@StringRes
internal fun relayListsHelpRes(lists: AccountRelayListsFfi?): Int =
    when {
        lists == null -> R.string.relay_lists_unavailable_help
        lists.missing.isNotEmpty() -> R.string.relay_lists_missing_help
        else -> R.string.relay_lists_published_help
    }

/** One relay the account uses and the lists it appears in. */
internal data class AccountRelay(
    val url: String,
    val roles: Set<AccountRelayRole>,
) {
    /** The address without its scheme, the closest thing to a name a relay list carries. */
    val name: String get() = url.removePrefix("wss://").removePrefix("ws://").trimEnd('/')

    /** Why this imported address needs attention, judged by its parsed host, or None for a secure wss:// URL. */
    val attention: RelayAddressAttention get() = relayAddressAttention(url)

    /** An imported address that is not a usable secure wss:// URL; kept visible, flagged, never silently dropped. */
    val needsAttention: Boolean get() = attention != RelayAddressAttention.None
}

/** The callout shown above the relay lists for one kind of imported-address concern. */
internal data class RelayAttentionCallout(
    @param:StringRes val titleRes: Int,
    @param:StringRes val detailRes: Int,
    val testTag: String,
)

/** Callout for one kind of imported-address concern; null when the address is fine. */
internal fun RelayAddressAttention.callout(): RelayAttentionCallout? =
    when (this) {
        RelayAddressAttention.None -> null
        RelayAddressAttention.InsecureTransport ->
            RelayAttentionCallout(
                R.string.relay_imported_issue_title,
                R.string.relay_imported_issue_detail,
                "relays.imported.issue",
            )
        RelayAddressAttention.OnionRequiresTor ->
            RelayAttentionCallout(
                R.string.relay_onion_issue_title,
                R.string.relay_onion_issue_detail,
                "relays.imported.onion",
            )
        RelayAddressAttention.Unusable ->
            RelayAttentionCallout(
                R.string.relay_unusable_issue_title,
                R.string.relay_unusable_issue_detail,
                "relays.imported.unusable",
            )
    }

/** The short note appended to a flagged relay's summary; null when the address is fine. */
@StringRes
internal fun RelayAddressAttention.summaryNoteRes(): Int? =
    when (this) {
        RelayAddressAttention.None -> null
        RelayAddressAttention.InsecureTransport -> R.string.relay_needs_attention
        RelayAddressAttention.OnionRequiresTor -> R.string.relay_onion_needs_tor
        RelayAddressAttention.Unusable -> R.string.relay_unusable_address
    }

/** The two lists MarmotKit publishes for an account, as the prototype's roles. */
internal enum class AccountRelayRole(
    val kind: RelayListKind,
    @param:StringRes val labelRes: Int,
    @param:StringRes val helpRes: Int,
    @param:DrawableRes val iconRes: Int,
) {
    Profile(RelayListKind.Nip65, R.string.profile, R.string.relay_role_profile_help, R.drawable.ic_person),
    Inbox(RelayListKind.Inbox, R.string.relay_role_inbox, R.string.relay_role_inbox_help, R.drawable.ic_inbox),
}

/** Refresh reloads the projection; PublishMissing asks MarmotKit to publish the lists it reports missing. */
internal enum class RelayPublicationOperation(
    @param:StringRes val progressRes: Int,
    @param:StringRes val failureRes: Int,
) {
    Refresh(R.string.relay_list_refreshing, R.string.relay_list_refresh_failed),
    PublishMissing(R.string.relay_list_publishing, R.string.relay_list_publish_failed),
}

/** Which publication operation is running or last failed; both null when idle. */
internal data class RelayPublicationState(
    val running: RelayPublicationOperation? = null,
    val failed: RelayPublicationOperation? = null,
)

/** Everything the list screen renders from. */
internal data class RelaysUiState(
    val lists: AccountRelayListsFfi?,
    val publication: RelayPublicationState = RelayPublicationState(),
    val busy: Boolean = false,
)

/** The user-facing name of a relay list kind the projection reports as missing. */
internal val MissingRelayListKindFfi.labelRes: Int
    @StringRes
    get() =
        when (this) {
            MissingRelayListKindFfi.NIP65 -> R.string.nip_65
            MissingRelayListKindFfi.INBOX -> R.string.inbox
        }

/**
 * One account's operation gate, shared by every visit to Relays. Claims synchronously before launching so
 * publication, edits and refreshes cannot overlap; the mutation itself survives leaving the screen.
 * All callers run on the main thread, as does WhiteNoiseAppState.launchMutation.
 */
internal class RelayOperationState {
    var busy by mutableStateOf(false)
        private set

    var localEdits = emptyMap<RelayListKind, RelayListChange>()
        private set

    /** Keeps only the net changes from successful Settings writes since Chats last read relay health. */
    fun recordListEdit(change: RelayListChange) {
        val edits = localEdits.toMutableMap()
        val net = change.withPending(edits[change.kind])
        if (net == null) edits.remove(change.kind) else edits[change.kind] = net
        localEdits = edits
    }

    /** Drops edits after an account health read has taken its matching snapshot. */
    fun clearListEdits() {
        localEdits = emptyMap()
    }

    /** Shares the gate with Settings for a read owned by a cancellable screen effect. */
    suspend fun readIfIdle(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        try {
            block()
        } finally {
            busy = false
        }
    }

    /** Starts an operation only when idle, releasing the gate even when the operation or launcher fails. */
    fun launch(
        launcher: (suspend () -> Unit) -> Unit,
        onStarted: () -> Unit = {},
        block: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        var launched = false
        try {
            onStarted()
            launcher {
                try {
                    block()
                } finally {
                    busy = false
                }
            }
            launched = true
        } finally {
            if (!launched) busy = false
        }
    }
}

// Values contain no AppState reference, allowing a disposed application state to leave the weak registry.
private val relayOperations = WeakHashMap<WhiteNoiseAppState, MutableMap<String?, RelayOperationState>>()

/** Keeps the same gate across navigation/recomposition while keeping different accounts independent. */
internal fun WhiteNoiseAppState.relayOperationState(account: String?): RelayOperationState =
    synchronized(relayOperations) {
        relayOperations.getOrPut(this) { mutableMapOf() }.getOrPut(account) { RelayOperationState() }
    }

/** A retry may add an existing URL to a missing selected role after a partial multi-list publication. */
internal fun missingRelayRoles(
    existing: List<AccountRelay>,
    url: String,
    selected: Set<AccountRelayRole>,
): Set<AccountRelayRole> {
    val normalized = normalizeRelayUrls(listOf(url)).singleOrNull() ?: return selected
    val present =
        existing
            .filter { relay ->
                val inbox = AccountRelayRole.Inbox in relay.roles
                normalized in normalizeRelayUrls(listOf(relay.url), allowImportedPorts = inbox)
            }.flatMap { it.roles }
            .toSet()
    return selected - present
}

/** Default inbox relays that the account has not already added to its inbox list. */
internal fun suggestedInboxRelays(existing: List<AccountRelay>): List<String> {
    val inbox =
        existing
            .filter { AccountRelayRole.Inbox in it.roles }
            .mapNotNull { inboxSuggestionAddress(it.url) }
            .toSet()
    return whiteNoiseDefaultRelays(RelayListKind.Inbox).filterNot { inboxSuggestionAddress(it) in inbox }
}

/** Treats the implicit port and root slash as equivalent when matching recommendations. */
private fun inboxSuggestionAddress(url: String): String? =
    normalizeRelayUrls(listOf(url), allowImportedPorts = true).singleOrNull()?.let { relay ->
        val uri = URI(relay)
        val authority = uri.rawAuthority.removeSuffix(":443")
        val path = uri.rawPath.takeUnless { it == "/" }.orEmpty()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        "wss://$authority$path$query"
    }
