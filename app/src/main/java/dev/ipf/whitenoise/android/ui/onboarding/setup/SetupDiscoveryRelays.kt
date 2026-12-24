package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import java.util.concurrent.ConcurrentHashMap

/**
 * The discovery relays every new setup names: White Noise relays only. MDK saves them with the setup and keeps asking
 * them after the account is restricted, so they never include the public indexers. MDK adds those itself, and only
 * while the account allows them.
 */
internal val setupDiscoveryRelays: List<String> get() = MarmotClient.bootstrapRelays

/** Accounts whose saved setup this process has already moved to [setupDiscoveryRelays]. */
private val narrowedSetupAccounts = ConcurrentHashMap.newKeySet<String>()

/**
 * Runs [account]'s setup checks. A setup saved by an earlier build names the public indexers as its discovery relays,
 * and MDK resumes it with them even once the account is restricted. So the first run in this process for a restricted
 * account, or one whose choice is unreadable, replaces the saved list first. MDK then runs the checks itself. A
 * pending decision is kept, and when MDK refuses the replacement, for example once publication has started, the
 * saved setup runs as before. Call off the main thread.
 */
internal suspend fun MarmotInterface.runSetupChecks(account: String): OnboardingSnapshotFfi {
    if (mayReplaceSavedDiscovery(account) && narrowedSetupAccounts.add(account)) {
        try {
            return setOnboardingDiscoveryRelays(account, setupDiscoveryRelays)
        } catch (_: MarmotKitException.OnboardingActionUnavailable) {
            // MDK keeps the saved setup, which runs below.
        }
    }
    return runOnboarding(account)
}

/** Whether [account] is restricted, or unreadably so, has not been moved yet, and has no decision pending. */
private fun MarmotInterface.mayReplaceSavedDiscovery(account: String): Boolean {
    if (account in narrowedSetupAccounts) return false
    if (!runCatchingCancellable { accountSelectedRelaysOnly(account) }.getOrDefault(true)) return false
    return runCatchingCancellable { onboardingSnapshot(account)?.proposal }.getOrNull() == null
}
