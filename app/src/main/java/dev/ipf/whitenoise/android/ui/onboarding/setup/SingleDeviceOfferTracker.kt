package dev.ipf.whitenoise.android.ui.onboarding.setup

import dev.ipf.marmotkit.OnboardingSingleDeviceNoticeFfi
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.DeviceLinkOffers
import dev.ipf.whitenoise.android.state.foundOtherInstallation
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Coordinates durable Stage 5 link-offer persistence with post-activation finish. */
internal class SingleDeviceOfferTracker {
    private var persistedOfferToken: Long? = null

    /** Drops any tracked offer token when setup resets or switches accounts. */
    fun reset() {
        persistedOfferToken = null
    }

    /** Persists a discovered link offer synchronously before automatic Stage 5 acknowledgement. */
    suspend fun beforeAutoAck(
        token: Long,
        offers: DeviceLinkOffers,
        account: String,
        notice: OnboardingSingleDeviceNoticeFfi,
    ): Boolean {
        if (!linkedDevicesAvailable()) return true
        val otherInstallation = foundOtherInstallation(notice)
        if (!otherInstallation) {
            persistedOfferToken = null
            if (offers.stage(account) != null) {
                withContext(Dispatchers.IO) { offers.recordSignInSync(account, false) }
            }
            return true
        }
        val saved = withContext(Dispatchers.IO) { offers.recordSignInSync(account, true) }
        if (saved) persistedOfferToken = token
        return saved
    }

    /** Ensures a discovered link offer is still persisted when onboarding finishes and activates Chats. */
    suspend fun onFinish(
        token: Long,
        offers: DeviceLinkOffers,
        client: AccountSetupClient,
        account: String,
    ) {
        if (!linkedDevicesAvailable()) return
        if (offers.stage(account) != null) return
        if (persistedOfferToken == token) {
            withContext(Dispatchers.IO) { offers.recordSignInSync(account, true) }
            return
        }
        val notice = runCatchingCancellable { client.snapshot() }.getOrNull()?.singleDeviceNotice ?: return
        if (!foundOtherInstallation(notice)) return
        withContext(Dispatchers.IO) { offers.recordSignInSync(account, true) }
    }
}
