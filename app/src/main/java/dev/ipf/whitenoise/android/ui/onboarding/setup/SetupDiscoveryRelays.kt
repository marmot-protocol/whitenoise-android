package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.core.MarmotClient

/**
 * The discovery relays every new setup names: White Noise relays only. MDK saves them with the setup and keeps asking
 * them after the account is restricted, so they never include the public indexers. MDK adds those itself, and only
 * while the account allows them.
 */
internal val setupDiscoveryRelays: List<String> get() = MarmotClient.bootstrapRelays

/**
 * Runs [account]'s setup checks. A setup saved by an earlier build names the public indexers as its discovery relays,
 * and MDK resumes it with them even once the account is restricted. So when [replaceSavedDiscovery], which only the
 * sign-in that turns the choice on sets, the saved list is replaced first and MDK runs the checks itself. That also
 * discards an unapproved proposal, as MDK does when a finished setup signs in again. A resumed setup runs as saved, so
 * a discovery relay the person entered is still asked. When MDK refuses the replacement, for example once a repair is
 * approved, the saved setup runs as before. Call off the main thread.
 */
internal suspend fun MarmotInterface.runSetupChecks(
    account: String,
    replaceSavedDiscovery: Boolean,
): OnboardingSnapshotFfi {
    if (replaceSavedDiscovery) {
        try {
            return setOnboardingDiscoveryRelays(account, setupDiscoveryRelays)
        } catch (_: MarmotKitException.OnboardingActionUnavailable) {
            // MDK keeps the saved setup, which runs below.
        }
    }
    return runOnboarding(account)
}
