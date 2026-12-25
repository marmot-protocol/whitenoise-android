package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.OnboardingStatusFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The discovery relays a restricted setup names: White Noise relays only, with no public indexers. Unrestricted setups
 * pass [MarmotClient.discoveryRelays] so MDK also publishes approved relay lists to the public indexers.
 */
internal val restrictedSetupDiscoveryRelays: List<String> get() = MarmotClient.bootstrapRelays

/**
 * Reads whether MDK already keeps [account] off public indexers. Returns false when the account is not yet stored or
 * the choice cannot be read, so a brand-new or default import keeps the public indexers. Call off the main thread.
 */
internal fun MarmotInterface.savedSelectedRelaysOnly(account: String): Boolean =
    runCatchingCancellable { accountSelectedRelaysOnly(account) }.getOrDefault(false)

/**
 * True when mounting [snapshot] on resume must narrow its saved discovery list before checks run: only for a fresh
 * attempt whose account MDK already keeps restricted, never for an in-progress setup that may hold a relay the person
 * entered.
 */
internal suspend fun MarmotInterface.shouldReplaceDiscoveryOnResume(snapshot: OnboardingSnapshotFfi): Boolean =
    snapshot.isFreshSetupAttempt() &&
        withContext(Dispatchers.IO) { savedSelectedRelaysOnly(snapshot.accountIdHex) }

/**
 * True when MDK just created or reset a setup attempt whose checks have not run yet and whose proposal is empty.
 * Used only when a default sign-in or resume mounts an account MDK already keeps restricted, so a fresh attempt drops
 * the default indexers before its first run while an in-progress attempt keeps any discovery relay the person entered.
 */
internal fun OnboardingSnapshotFfi.isFreshSetupAttempt(): Boolean =
    !ready &&
        !cancellationPending &&
        proposal == null &&
        singleDeviceNotice == null &&
        steps.isNotEmpty() &&
        steps.all { it.status == OnboardingStatusFfi.PENDING }

/**
 * Runs [account]'s setup checks. When [replaceSavedDiscovery] is set — on a restricted sign-in or on a fresh attempt
 * opened for an account MDK already keeps restricted — the saved list is replaced with
 * [restrictedSetupDiscoveryRelays] first and MDK runs the checks itself. That also discards an unapproved proposal, as
 * MDK does when a finished setup signs in again. A resumed setup runs as saved, so a discovery relay the person
 * entered is still asked. When MDK refuses the replacement, for example once a repair is approved, the saved setup
 * runs as before. Call off the main thread.
 */
internal suspend fun MarmotInterface.runSetupChecks(
    account: String,
    replaceSavedDiscovery: Boolean,
): OnboardingSnapshotFfi {
    if (replaceSavedDiscovery) {
        try {
            return setOnboardingDiscoveryRelays(account, restrictedSetupDiscoveryRelays)
        } catch (_: MarmotKitException.OnboardingActionUnavailable) {
            // MDK keeps the saved setup, which runs below.
        }
    }
    return runOnboarding(account)
}
