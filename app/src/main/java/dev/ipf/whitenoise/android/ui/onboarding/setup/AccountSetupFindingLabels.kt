package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.annotation.StringRes
import dev.ipf.marmotkit.OnboardingCheckOutcomeFfi
import dev.ipf.marmotkit.OnboardingCheckPurposeFfi
import dev.ipf.marmotkit.OnboardingFindingContextFfi
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.whitenoise.android.R

/** Concise plain-English description of what native setup check ran, without raw state-machine triples. */
@StringRes
internal fun setupFindingCheckLabel(
    context: OnboardingFindingContextFfi,
    purpose: OnboardingCheckPurposeFfi,
): Int =
    when (context to purpose) {
        OnboardingFindingContextFfi.RECORD_DISCOVERY to OnboardingCheckPurposeFfi.RECORD_LOOKUP ->
            R.string.setup_check_relay_lookup
        OnboardingFindingContextFfi.PUBLISHED_DECLARATION to OnboardingCheckPurposeFfi.DECLARATION_VALIDATION ->
            R.string.setup_check_published_list
        OnboardingFindingContextFfi.DECLARED_ROUTE to OnboardingCheckPurposeFfi.DIRECTORY_QUERY ->
            R.string.setup_check_relay
        OnboardingFindingContextFfi.REPAIR_APPROVAL to OnboardingCheckPurposeFfi.SOURCE_FRESHNESS ->
            R.string.setup_check_newer_changes
        OnboardingFindingContextFfi.REPAIR_APPROVAL to OnboardingCheckPurposeFfi.DECLARATION_VALIDATION ->
            R.string.setup_check_validate_changes
        OnboardingFindingContextFfi.REPAIR_PUBLICATION to OnboardingCheckPurposeFfi.EVENT_PUBLICATION ->
            R.string.setup_check_publish_changes
        else -> setupFindingFallbackCheckLabel(context, purpose)
    }

/** Plain-English fallback when a native finding pairs a less common context and purpose. */
@StringRes
private fun setupFindingFallbackCheckLabel(
    context: OnboardingFindingContextFfi,
    purpose: OnboardingCheckPurposeFfi,
): Int =
    when (purpose) {
        OnboardingCheckPurposeFfi.RECORD_LOOKUP -> R.string.setup_check_account_lookup
        OnboardingCheckPurposeFfi.DECLARATION_VALIDATION -> R.string.setup_check_published_list
        OnboardingCheckPurposeFfi.DIRECTORY_QUERY -> R.string.setup_check_relay
        OnboardingCheckPurposeFfi.SOURCE_FRESHNESS -> R.string.setup_check_newer_changes
        OnboardingCheckPurposeFfi.EVENT_PUBLICATION -> R.string.setup_check_publish_changes
        OnboardingCheckPurposeFfi.UNKNOWN ->
            when (context) {
                OnboardingFindingContextFfi.RECORD_DISCOVERY -> R.string.setup_check_relay_lookup
                OnboardingFindingContextFfi.PUBLISHED_DECLARATION -> R.string.setup_check_published_list
                OnboardingFindingContextFfi.DECLARED_ROUTE -> R.string.setup_check_relay
                OnboardingFindingContextFfi.REPAIR_APPROVAL -> R.string.setup_check_save_changes
                OnboardingFindingContextFfi.REPAIR_PUBLICATION -> R.string.setup_check_publish_changes
                OnboardingFindingContextFfi.UNKNOWN -> R.string.setup_check_generic
            }
    }

/** Plain-English format string pairing a check description with its native outcome. */
@StringRes
internal fun setupFindingSummaryFormat(outcome: OnboardingCheckOutcomeFfi): Int =
    when (outcome) {
        OnboardingCheckOutcomeFfi.SUCCESS -> R.string.setup_finding_summary_succeeded
        OnboardingCheckOutcomeFfi.FAILURE -> R.string.setup_finding_summary_failed
        OnboardingCheckOutcomeFfi.UNKNOWN -> R.string.setup_finding_summary_incomplete
    }

/** Native reuses RecordChanged when it rejects the declaration before publishing. */
internal val OnboardingFindingFfi.isRepairDeclarationRefusal: Boolean
    get() =
        context == OnboardingFindingContextFfi.REPAIR_APPROVAL &&
            purpose == OnboardingCheckPurposeFfi.DECLARATION_VALIDATION &&
            issue == OnboardingIssueFfi.RECORD_CHANGED

/** Strips only the default `wss://` scheme so `ws://` and trailing-slash variants stay distinct in setup. */
internal fun setupRelayDisplayName(endpoint: String): String = endpoint.removePrefix("wss://")
