package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.state.runCatchingCancellable

/**
 * Reads whether MDK already keeps [account] off public indexers. Returns false when the account is not yet stored or
 * the choice cannot be read, so a brand-new or default import keeps the public indexers. Call off the main thread.
 */
internal fun MarmotInterface.savedSelectedRelaysOnly(account: String): Boolean =
    runCatchingCancellable { accountSelectedRelaysOnly(account) }.getOrDefault(false)
