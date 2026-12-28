package dev.ipf.whitenoise.android.state

import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import java.util.Locale

/** Picker display name and npub captured at submit time so cold profile caches keep names and suffixes. */
data class SubmittedMemberLabel(
    val displayName: String,
    val npub: String,
)

/** One invitee MDK did not add, with the per-person reason resource that formats their label as `%1$s`. */
internal data class FailedInvitee(
    val accountIdHex: String,
    @StringRes val reasonRes: Int,
)

/** Name and short-key lookups for invitees, resolved once so formatting never reads a profile on the main thread. */
internal class InviteeLabelLookup(
    val shortKey: (String) -> String,
    val displayName: (String) -> String,
)

/** Captures submitted picker labels keyed by lowercase hex so cold caches keep names and duplicate-name suffixes. */
internal fun submittedMemberLabels(candidates: List<RecipientSearch.Candidate>): Map<String, SubmittedMemberLabel> =
    candidates
        .mapNotNull { candidate ->
            val hex = candidate.accountIdHex.trim().lowercase(Locale.ROOT)
            if (hex.isEmpty()) return@mapNotNull null
            val npub = candidate.npub.trim()
            val rawName =
                ProfileSanitizer.displayName(candidate.searchProfile?.displayName)
                    ?: ProfileSanitizer.displayName(candidate.searchProfile?.name)
                    ?: candidate.displayName.trim()
            val name =
                when {
                    !IdentityFormatter.isNostrIdentityFallback(rawName) -> rawName
                    npub.isNotEmpty() ->
                        IdentityFormatter.short(
                            npub,
                            prefix = PICKER_SHORT_NPUB_PREFIX,
                            suffix = PICKER_SHORT_NPUB_SUFFIX,
                        )
                    rawName.startsWith("npub1", ignoreCase = true) ->
                        IdentityFormatter.short(
                            rawName,
                            prefix = PICKER_SHORT_NPUB_PREFIX,
                            suffix = PICKER_SHORT_NPUB_SUFFIX,
                        )
                    else -> ""
                }
            hex to SubmittedMemberLabel(displayName = name, npub = npub)
        }.toMap()

/**
 * Resolves names for [failed] invitees from [appState] and the submitted picker labels, reading npubs off the main
 * thread for blank names and for names shared by more than one person in [cohort].
 */
internal suspend fun inviteeLabelLookup(
    appState: WhiteNoiseAppState,
    failed: List<String>,
    cohort: List<String>,
    submittedLabels: Map<String, SubmittedMemberLabel> = emptyMap(),
    accountRef: String? = appState.activeAccountRef,
): InviteeLabelLookup {
    val initialName: (String) -> String = { hex ->
        appState.displayNameForAccount(accountRef, hex).trim().ifBlank {
            val hint = submittedLabels[hex.trim().lowercase(Locale.ROOT)]
            hint?.displayName?.trim().orEmpty().ifBlank {
                val npub = hint?.npub?.takeIf(String::isNotBlank) ?: appState.npubForDisplay(hex)
                if (npub.isBlank()) {
                    ""
                } else {
                    IdentityFormatter.short(npub, prefix = PICKER_SHORT_NPUB_PREFIX, suffix = PICKER_SHORT_NPUB_SUFFIX)
                }
            }
        }
    }
    val duplicateNames = duplicateInviteeNames(cohort, initialName)
    val resolvedNpubs =
        buildMap {
            for (hex in failed) {
                val key = hex.trim().lowercase(Locale.ROOT)
                val name = initialName(hex)
                if (key !in this && (name.isBlank() || name.lowercase(Locale.ROOT) in duplicateNames)) {
                    val npub =
                        submittedLabels[key]?.npub?.takeIf(String::isNotBlank)
                            ?: appState.resolveNpubForDisplay(hex).takeIf(String::isNotBlank)
                    if (npub != null) put(key, npub)
                }
            }
        }
    return InviteeLabelLookup(
        shortKey = { hex ->
            val key = hex.trim().lowercase(Locale.ROOT)
            val npub =
                submittedLabels[key]?.npub?.takeIf(String::isNotBlank)
                    ?: resolvedNpubs[key]
                    ?: appState.npubForDisplay(hex)
            if (npub.isBlank()) {
                ""
            } else {
                IdentityFormatter.short(npub, prefix = PICKER_SHORT_NPUB_PREFIX, suffix = PICKER_SHORT_NPUB_SUFFIX)
            }
        },
        displayName = { hex ->
            initialName(hex).ifBlank {
                val npub = resolvedNpubs[hex.trim().lowercase(Locale.ROOT)].orEmpty()
                if (npub.isBlank()) {
                    ""
                } else {
                    IdentityFormatter.short(npub, prefix = PICKER_SHORT_NPUB_PREFIX, suffix = PICKER_SHORT_NPUB_SUFFIX)
                }
            }
        },
    )
}

/** Formats [this] failed invitees with [appState] labels for [accountRef]; see [failedInviteesDetail]. */
internal suspend fun List<FailedInvitee>.failedInviteesDetailFor(
    appState: WhiteNoiseAppState,
    cohort: List<String>,
    submittedLabels: Map<String, SubmittedMemberLabel> = emptyMap(),
    accountRef: String? = appState.activeAccountRef,
): AppText? {
    if (isEmpty()) return null
    val lookup = inviteeLabelLookup(appState, map { it.accountIdHex }, cohort, submittedLabels, accountRef)
    return failedInviteesDetail(cohort, lookup.shortKey, lookup.displayName)
}

/**
 * One line per failed invitee with their reason, or a count when any of them has no name, so a partial list never
 * hides someone. A name shared within [cohort] gets [shortKey] appended.
 */
internal fun List<FailedInvitee>.failedInviteesDetail(
    cohort: List<String>,
    shortKey: (String) -> String,
    displayName: (String) -> String,
): AppText? {
    if (isEmpty()) return null
    val labels = inviteeLabels(map { it.accountIdHex }, cohort, shortKey, displayName)
    if (labels.any(String::isBlank)) {
        return AppText.Resource(R.string.group_members_not_added_count, listOf(size))
    }
    return zip(labels) { failed, label -> AppText.Resource(failed.reasonRes, listOf(label)) }
        .reduce<AppText, AppText> { acc, next ->
            AppText.Resource(R.string.invite_result_detail_lines, listOf(acc, next))
        }
}

/**
 * The visible label of each of [failed]: its name, with [shortKey] appended when another person in [cohort] shares that
 * name, or blank when it has no name.
 */
internal fun inviteeLabels(
    failed: List<String>,
    cohort: List<String>,
    shortKey: (String) -> String,
    displayName: (String) -> String,
): List<String> {
    val duplicateNames = duplicateInviteeNames(cohort) { displayName(it).trim() }
    return failed.map { hex ->
        val name = displayName(hex).trim()
        val key = if (name.lowercase(Locale.ROOT) in duplicateNames) shortKey(hex).trim() else ""
        if (key.isNotEmpty() && !key.equals(name, ignoreCase = true)) "$name ($key)" else name
    }
}

/** Lowercased nonblank names held by more than one distinct person in [cohort]. */
private fun duplicateInviteeNames(
    cohort: List<String>,
    name: (String) -> String,
): Set<String> =
    cohort
        .distinctBy(::planMemberKey)
        .map { name(it).lowercase(Locale.ROOT) }
        .filter(String::isNotEmpty)
        .groupingBy { it }
        .eachCount()
        .filterValues { it > 1 }
        .keys

private const val PICKER_SHORT_NPUB_PREFIX = 10
private const val PICKER_SHORT_NPUB_SUFFIX = 8
