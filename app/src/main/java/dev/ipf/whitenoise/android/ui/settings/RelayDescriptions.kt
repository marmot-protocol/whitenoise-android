package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.whitenoise.android.R

/** Visible guidance under the URL field: why an onion address cannot be added, else the wss:// hint. */
@StringRes
internal fun addRelayHelpRes(onion: Boolean): Int =
    when {
        onion -> R.string.relay_onion_add_error
        else -> R.string.relay_url_help
    }

/**
 * The short error announcement; an onion address announces "Needs Tor" while its full explanation stays in the
 * visible supporting text, so TalkBack does not read the same sentence twice. Null when the field has no error.
 */
@StringRes
internal fun addRelayErrorRes(
    onion: Boolean,
    duplicateOrRejected: Boolean,
): Int? =
    when {
        onion -> R.string.relay_onion_needs_tor
        duplicateOrRejected -> R.string.relay_unique_url_error
        else -> null
    }

/**
 * A relay row's summary under its name: the note naming its kind of address concern when it is not a usable secure
 * wss:// URL, then MDK's status for the relay from [health] when it has one, then a flag when MDK warns that its
 * checks keep failing. The full address leads only with [showAddress], for entries whose names alone cannot be told
 * apart. Null when there is nothing to add to the name.
 */
@Composable
internal fun relaySummary(
    relay: AccountRelay,
    health: AccountRelayHealthFfi? = null,
    showAddress: Boolean = false,
): String? {
    val note = relay.attention.summaryNoteRes()
    val status = health?.rowFor(relay.url)?.statusLines(addressNoted = note != null).orEmpty()
    val flag = health?.persistentFailureFlagRes(relay.url)
    val notes = (listOfNotNull(note) + status + listOfNotNull(flag)).map { stringResource(it) }
    val parts = listOfNotNull(relay.url.takeIf { showAddress }) + notes
    return parts.joinToString(" · ").ifEmpty { null }
}

internal val RelayProgressSize = 20.dp

@StringRes
internal fun AccountRelayRole.explanationRes(): Int =
    when (this) {
        AccountRelayRole.Profile -> R.string.explanation_relays_role_profile
        AccountRelayRole.Inbox -> R.string.explanation_relays_role_inbox
    }

/**
 * The row titles, lowercased, that more than one entry shares. A row is titled by its address without the scheme,
 * so its summary repeats the full address only to tell such entries apart.
 */
internal fun List<AccountRelay>.sharedNames(): Set<String> =
    groupingBy { it.name.lowercase() }
        .eachCount()
        .filterValues { it > 1 }
        .keys

/**
 * [urls] as the rows name them, for removal copy. A name that another relay in [health] or [urls] shares, such as
 * ws:// and wss:// for the same host, gives way to the full address so the removal says exactly which entry goes.
 */
internal fun relayNames(
    urls: List<String>,
    health: AccountRelayHealthFfi?,
): String {
    val names =
        (urls + health?.rows?.map { it.url }.orEmpty())
            .distinct()
            .map { AccountRelay(it, emptySet()) }
            .sharedNames()
    return urls.joinToString { url -> relayName(url).takeUnless { it.lowercase() in names } ?: url }
}
