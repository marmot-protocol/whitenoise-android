package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.annotation.StringRes
import dev.ipf.marmotkit.OnboardingCheckOutcomeFfi
import dev.ipf.marmotkit.OnboardingCheckPurposeFfi
import dev.ipf.marmotkit.OnboardingFindingContextFfi
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingIssueFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R

/** Concise plain-English description of what native setup check ran, without raw state-machine triples. */
@StringRes
internal fun setupFindingCheckLabel(
    context: OnboardingFindingContextFfi,
    purpose: OnboardingCheckPurposeFfi,
    step: OnboardingStepFfi? = null,
): Int {
    val discoveryLabel =
        if (step == null || step in relaySetupSteps) {
            R.string.setup_check_relay_lookup
        } else {
            R.string.setup_check_account_lookup
        }
    return when (context to purpose) {
        OnboardingFindingContextFfi.RECORD_DISCOVERY to OnboardingCheckPurposeFfi.RECORD_LOOKUP -> discoveryLabel
        OnboardingFindingContextFfi.PUBLISHED_DECLARATION to OnboardingCheckPurposeFfi.DECLARATION_VALIDATION ->
            publishedDeclarationLabel(step)
        OnboardingFindingContextFfi.DECLARED_ROUTE to OnboardingCheckPurposeFfi.DIRECTORY_QUERY ->
            R.string.setup_check_relay
        OnboardingFindingContextFfi.REPAIR_APPROVAL to OnboardingCheckPurposeFfi.SOURCE_FRESHNESS ->
            R.string.setup_check_newer_changes
        OnboardingFindingContextFfi.REPAIR_APPROVAL to OnboardingCheckPurposeFfi.DECLARATION_VALIDATION ->
            R.string.setup_check_validate_changes
        OnboardingFindingContextFfi.REPAIR_PUBLICATION to OnboardingCheckPurposeFfi.EVENT_PUBLICATION ->
            publicationLabel(step)
        else -> setupFindingFallbackCheckLabel(context, purpose, discoveryLabel, step)
    }
}

/** Plain-English fallback when a native finding pairs a less common context and purpose. */
@StringRes
private fun setupFindingFallbackCheckLabel(
    context: OnboardingFindingContextFfi,
    purpose: OnboardingCheckPurposeFfi,
    @StringRes discoveryLabel: Int,
    step: OnboardingStepFfi?,
): Int =
    when (purpose) {
        OnboardingCheckPurposeFfi.RECORD_LOOKUP -> R.string.setup_check_account_lookup
        OnboardingCheckPurposeFfi.DECLARATION_VALIDATION -> publishedDeclarationLabel(step)
        OnboardingCheckPurposeFfi.DIRECTORY_QUERY -> R.string.setup_check_relay
        OnboardingCheckPurposeFfi.SOURCE_FRESHNESS -> R.string.setup_check_newer_changes
        OnboardingCheckPurposeFfi.EVENT_PUBLICATION -> publicationLabel(step)
        OnboardingCheckPurposeFfi.UNKNOWN ->
            when (context) {
                OnboardingFindingContextFfi.RECORD_DISCOVERY -> discoveryLabel
                OnboardingFindingContextFfi.PUBLISHED_DECLARATION -> publishedDeclarationLabel(step)
                OnboardingFindingContextFfi.DECLARED_ROUTE -> R.string.setup_check_relay
                OnboardingFindingContextFfi.REPAIR_APPROVAL -> R.string.setup_check_save_changes
                OnboardingFindingContextFfi.REPAIR_PUBLICATION -> publicationLabel(step)
                OnboardingFindingContextFfi.UNKNOWN -> R.string.setup_check_generic
            }
    }

/** Stage-specific label when validating a published record during setup. */
@StringRes
private fun publishedDeclarationLabel(step: OnboardingStepFfi?): Int =
    when (step) {
        OnboardingStepFfi.PROFILE -> R.string.setup_check_published_profile
        OnboardingStepFfi.KEY_PACKAGE -> R.string.setup_check_published_keys
        else -> R.string.setup_check_published_list
    }

/** Stage-specific label when publishing a record during setup. */
@StringRes
private fun publicationLabel(step: OnboardingStepFfi?): Int =
    when (step) {
        OnboardingStepFfi.PROFILE -> R.string.setup_check_publish_profile
        OnboardingStepFfi.KEY_PACKAGE -> R.string.setup_check_publish_keys
        else -> R.string.setup_check_publish_changes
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

/** Names the native observation's source for expanded Technical details without inferring current relay health. */
@StringRes
internal fun setupFindingContextTitle(value: OnboardingFindingContextFfi): Int =
    when (value) {
        OnboardingFindingContextFfi.UNKNOWN -> R.string.setup_finding_context_unknown
        OnboardingFindingContextFfi.RECORD_DISCOVERY -> R.string.setup_finding_context_discovery
        OnboardingFindingContextFfi.PUBLISHED_DECLARATION -> R.string.setup_finding_context_declaration
        OnboardingFindingContextFfi.DECLARED_ROUTE -> R.string.setup_finding_context_route
        OnboardingFindingContextFfi.REPAIR_APPROVAL -> R.string.setup_finding_context_approval
        OnboardingFindingContextFfi.REPAIR_PUBLICATION -> R.string.setup_finding_context_publication
    }

/** Names the native check purpose for expanded Technical details. */
@StringRes
internal fun setupFindingPurposeTitle(value: OnboardingCheckPurposeFfi): Int =
    when (value) {
        OnboardingCheckPurposeFfi.UNKNOWN -> R.string.setup_finding_purpose_unknown
        OnboardingCheckPurposeFfi.RECORD_LOOKUP -> R.string.setup_finding_purpose_lookup
        OnboardingCheckPurposeFfi.DECLARATION_VALIDATION -> R.string.setup_finding_purpose_validation
        OnboardingCheckPurposeFfi.DIRECTORY_QUERY -> R.string.setup_finding_purpose_directory
        OnboardingCheckPurposeFfi.SOURCE_FRESHNESS -> R.string.setup_finding_purpose_freshness
        OnboardingCheckPurposeFfi.EVENT_PUBLICATION -> R.string.setup_finding_purpose_publication
    }

/** Names the native check outcome for expanded Technical details. */
@StringRes
internal fun setupFindingOutcomeTitle(value: OnboardingCheckOutcomeFfi): Int =
    when (value) {
        OnboardingCheckOutcomeFfi.UNKNOWN -> R.string.setup_finding_outcome_unknown
        OnboardingCheckOutcomeFfi.SUCCESS -> R.string.setup_finding_outcome_success
        OnboardingCheckOutcomeFfi.FAILURE -> R.string.setup_finding_outcome_failure
    }

/** Strips only the default `wss://` scheme so `ws://`, trailing slashes, and bare `wss://` stay distinct. */
internal fun setupRelayDisplayName(endpoint: String): String = endpoint.removePrefix("wss://").ifEmpty { endpoint }
