package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.SignOutOutcomeFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.core.DiagnosticFormatter

/**
 * The stages of the destructive Sign Out & Wipe, in the order the engine
 * executes them inside [dev.ipf.marmotkit.Marmot.signOutAndWipe] (#350). The
 * FFI is a single suspend call that reports all stages only in its final
 * [WipeOutcomeFfi], so the UI shows these as an indeterminate staged display
 * while in flight and marks them from the outcome afterwards.
 */
enum class WipeStage {
    LeavingGroups,
    DeletingKeyPackages,
    WipingLocalData,
}

/**
 * One best-effort failure inside a wipe stage. [subject] is a shortened
 * identifier of the affected group / relay event (null for the local-cleanup
 * stage, which has no per-item subject); [reason] is the engine's diagnostic.
 */
data class WipeFailureItem(
    val subject: String?,
    val reason: String,
)

/** Per-stage result mapped from the engine outcome for the wipe outcome sheet. */
data class WipeStageReport(
    val stage: WipeStage,
    /**
     * How many items the stage completed (groups left, key packages deleted).
     * Null for [WipeStage.WipingLocalData], which is all-or-nothing.
     */
    val completedCount: Int?,
    val failures: List<WipeFailureItem>,
) {
    val hasIssues: Boolean get() = failures.isNotEmpty()
}

/**
 * UI model of a finished Sign Out & Wipe. A [clean] wipe just toasts; a
 * report with issues drives the "Wipe finished with N issues" sheet. The
 * account ref is invalid by the time this exists, so the sheet renders only
 * this snapshot and never reaches back into the FFI.
 */
data class WipeReport(
    val stages: List<WipeStageReport>,
    /**
     * Chats this device did not leave itself because another of the account's devices takes it out of them. This
     * is a handoff to those devices, not a receipt that it has left.
     */
    val chatsLeftToOtherDevices: Int = 0,
    /**
     * The account's other devices could not be asked to finish the sign-out, so they may still list this device
     * until the user removes it from one of them. The user has to be told, so the wipe is not [clean].
     */
    val otherDevicesNotReached: Boolean = false,
) {
    val issueCount: Int get() = stages.sumOf { it.failures.size } + if (otherDevicesNotReached) 1 else 0
    val clean: Boolean get() = issueCount == 0
}

/** Carries the native wipe verdict and the user-facing report including Android cleanup. */
internal data class AccountWipeCompletion(
    val native: WipeOutcomeFfi,
    val report: WipeReport,
)

/**
 * Map the engine's [WipeOutcomeFfi] to the [WipeReport] UI model. Stages map
 * 1:1 to the outcome struct fields, in engine execution order.
 */
internal fun wipeReport(
    outcome: WipeOutcomeFfi,
    mediaFailure: WipeFailureItem? = null,
    editorFailure: WipeFailureItem? = null,
    deviceResidueFailure: WipeFailureItem? = null,
): WipeReport =
    WipeReport(
        stages =
            listOf(
                WipeStageReport(
                    stage = WipeStage.LeavingGroups,
                    completedCount = outcome.groupsLeft.toInt(),
                    failures =
                        outcome.groupLeaveFailures.map {
                            WipeFailureItem(shortWipeSubject(it.groupIdHex), DiagnosticFormatter.redactError(it.reason))
                        },
                ),
                WipeStageReport(
                    stage = WipeStage.DeletingKeyPackages,
                    completedCount = outcome.keyPackagesDeleted.toInt(),
                    failures =
                        outcome.keyPackageFailures.map {
                            WipeFailureItem(shortWipeSubject(it.eventIdHex), DiagnosticFormatter.redactError(it.reason))
                        },
                ),
                WipeStageReport(
                    stage = WipeStage.WipingLocalData,
                    completedCount = null,
                    failures =
                        listOfNotNull(mediaFailure, editorFailure, deviceResidueFailure).distinct() +
                            if (outcome.localCleanup.completed) {
                                emptyList()
                            } else {
                                listOf(
                                    WipeFailureItem(
                                        subject = null,
                                        reason = DiagnosticFormatter.redactError(outcome.localCleanup.reason.orEmpty()),
                                    ),
                                )
                            },
                ),
            ),
        chatsLeftToOtherDevices = outcome.groupsLeftToSiblings.toInt(),
        otherDevicesNotReached = outcome.siblingsNotReached,
    )

/**
 * Shorten a hex identifier (group id, relay event id) for display in the
 * outcome sheet's failure rows. Full ids are 64 chars of noise; the first 12
 * are plenty to correlate against logs.
 */
internal fun shortWipeSubject(hex: String): String = if (hex.length <= 12) hex else "${hex.take(12)}…"

/**
 * How a non-destructive sign-out ended (#349, #2132). Android follows the
 * engine's structured local-cleanup verdict or an authoritative signed-out observation:
 * an unfinished or unknown teardown keeps the current session active.
 */
enum class SignOutCompletion {
    /** Engine sign-out succeeded with no relay cleanup failures. */
    Complete,

    /**
     * Native local sign-out is confirmed, but its reply was lost or per-relay KeyPackage
     * cleanup failed. The session is signed out locally, but MDK does
     * not retain a remote-deletion retry queue after this call.
     */
    RelayCleanupIncomplete,

    /** Account cleanup failed or its native completion is unknown; this does not certify native liveness. */
    AccountCleanupIncomplete,

    /**
     * Native status confirms the account is signed out, so Android deactivated it, but the
     * engine reported unfinished local cleanup for its data on this device (#3626).
     */
    SignedOutLocalCleanupIncomplete,
}

/**
 * Map the engine sign-out outcome to the completion the UI toasts about.
 * Callers reach this mapper only after native signed-out status is confirmed, so a null
 * reply or an unfinished local cleanup still describes a signed-out account.
 */
internal fun signOutCompletion(
    engineOutcome: SignOutOutcomeFfi?,
    localCleanupComplete: Boolean = true,
): SignOutCompletion =
    when {
        !localCleanupComplete || engineOutcome?.localCleanup?.completed == false ->
            SignOutCompletion.SignedOutLocalCleanupIncomplete
        engineOutcome == null || engineOutcome.keyPackageFailures.isNotEmpty() ->
            SignOutCompletion.RelayCleanupIncomplete
        else -> SignOutCompletion.Complete
    }
