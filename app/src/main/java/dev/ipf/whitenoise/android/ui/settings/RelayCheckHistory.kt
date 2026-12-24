package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AccountRelayHealthFfi
import dev.ipf.marmotkit.RelayHealthRowFfi
import dev.ipf.marmotkit.RelayHealthStateFfi
import dev.ipf.marmotkit.RelayRoleFfi
import dev.ipf.marmotkit.RelayWarningKindFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.canonicalRelayForHealth

internal const val RELAY_CHECKS_TAG = "relay.details.checks"

/**
 * The flag a relay row carries while MDK warns, and the person has not dismissed, that the relay has not answered
 * its checks for a long time. An inbox warning reads as failed inbox checks, a Where I post one as failed
 * reachability checks. Null when no such warning names [url].
 */
@StringRes
internal fun AccountRelayHealthFfi.persistentFailureFlagRes(url: String): Int? {
    val canonical = canonicalRelayForHealth(url) ?: url
    val warning =
        activeWarnings.firstOrNull { warning ->
            warning.kind in UNREACHABLE_WARNING_KINDS &&
                warning.relays.any { (canonicalRelayForHealth(it) ?: it) == canonical }
        } ?: return null
    return if (warning.kind == RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE) {
        R.string.relay_check_flag_reachability
    } else {
        R.string.relay_check_flag_inbox
    }
}

/** Warning kinds MDK raises once a relay has failed its checks for a long time. */
private val UNREACHABLE_WARNING_KINDS =
    setOf(
        RelayWarningKindFfi.INBOX_RELAY_UNREACHABLE,
        RelayWarningKindFfi.ALL_INBOX_RELAYS_UNREACHABLE,
        RelayWarningKindFfi.NIP65_RELAY_UNREACHABLE,
    )

/** Whether the relay is outside the inbox list, so MDK checks only that it answers, never the inbox. */
internal val RelayHealthRowFfi.profileOnly: Boolean
    get() = RelayRoleFfi.INBOX !in roles

/** One line of a relay's check results: a string with an optional time, or a run of failed checks. */
internal sealed interface RelayCheckLine {
    /** Whether the line is what an earlier check found, shown while a new one runs. */
    val previous: Boolean

    /** A string, filled with a local date and time when [at] is set. */
    data class Text(
        @param:StringRes val res: Int,
        val at: ULong? = null,
        override val previous: Boolean = false,
    ) : RelayCheckLine

    /** [failures] failed checks in a row, the first at [since]. */
    data class Streak(
        val failures: Int,
        val since: ULong,
        override val previous: Boolean = false,
    ) : RelayCheckLine
}

/**
 * What a relay's page adds to its connection and invitation delivery: when the relay last passed a check, if not in
 * the latest one, and the run of failed checks MDK counts since. A relay outside the inbox list also gets the
 * latest reachability result and when it was checked, or Not checked yet. Each line follows the check scope MDK used
 * for the relay. Empty for a relay this device refuses, which is never checked, and for an inbox relay with no
 * history beyond what invitation delivery already shows.
 */
internal fun RelayHealthRowFfi.checkHistoryLines(): List<RelayCheckLine> {
    if (state == RelayHealthStateFfi.NOT_ALLOWED) return emptyList()
    val lastPassed = if (profileOnly) R.string.relay_check_last_reachable else R.string.relay_check_last_verified
    val history =
        listOfNotNull(
            lastHealthyUnix
                ?.takeIf { state != RelayHealthStateFfi.HEALTHY }
                ?.let { RelayCheckLine.Text(lastPassed, it, checking) },
            unhealthySinceUnix
                ?.takeIf { consecutiveFailures > 0u }
                ?.let { RelayCheckLine.Streak(consecutiveFailures.toInt(), it, checking) },
        )
    if (!profileOnly) return history
    val result =
        listOfNotNull(
            reachabilityRes(state)?.let { RelayCheckLine.Text(it, previous = checking) },
            fault?.reasonRes()?.let { RelayCheckLine.Text(it, previous = checking) },
            checkedAtUnix?.let { RelayCheckLine.Text(R.string.relay_health_checked_at, it, checking) },
        ) + history
    return when {
        checking -> listOf(RelayCheckLine.Text(R.string.relay_health_checking)) + result
        result.isEmpty() -> listOf(RelayCheckLine.Text(R.string.relay_health_not_checked))
        else -> result
    }
}

/** The reachability check's verdict for a relay outside the inbox list, or null when no check decided one. */
@StringRes
private fun reachabilityRes(state: RelayHealthStateFfi): Int? =
    when (state) {
        RelayHealthStateFfi.HEALTHY -> R.string.relay_check_reachable
        RelayHealthStateFfi.SUSPECTED -> R.string.relay_check_reachability_unverified
        RelayHealthStateFfi.FAILING -> R.string.relay_check_refused
        RelayHealthStateFfi.UNCHECKED, RelayHealthStateFfi.NOT_ALLOWED -> null
    }

/**
 * A relay page's status: connection and invitation delivery, then its check results when there are any. The
 * results row is Reachability for a relay outside the inbox list and Recent checks for an inbox relay.
 */
internal fun SettingsGroupScope.relayCheckStatusRows(health: RelayHealthRowFfi) {
    relayHealthStatusRows(health)
    val lines = health.checkHistoryLines()
    if (lines.isEmpty()) return
    row("checks") { context ->
        val profileOnly = health.profileOnly
        val title = if (profileOnly) R.string.relay_check_reachability else R.string.relay_check_history
        SettingsValue(
            context = context,
            title = stringResource(title),
            value = checkLinesText(lines),
            modifier = Modifier.testTag(RELAY_CHECKS_TAG),
            explanation =
                stringResource(
                    if (profileOnly) {
                        R.string.explanation_relays_health_reachability
                    } else {
                        R.string.explanation_relays_health_history
                    },
                ),
            leading = { SettingsLeadingIcon(R.drawable.ic_history) },
        )
    }
}

/** The check lines as text, one per line, each earlier result marked as such. */
@Composable
private fun checkLinesText(lines: List<RelayCheckLine>): String =
    lines
        .map { line ->
            val text =
                when (line) {
                    is RelayCheckLine.Text ->
                        line.at?.let { stringResource(line.res, checkedAt(it)) } ?: stringResource(line.res)
                    is RelayCheckLine.Streak ->
                        pluralStringResource(
                            R.plurals.relay_check_failed_in_a_row,
                            line.failures,
                            line.failures,
                            checkedAt(line.since),
                        )
                }
            if (line.previous) previousResult(text) else text
        }.joinToString("\n")
