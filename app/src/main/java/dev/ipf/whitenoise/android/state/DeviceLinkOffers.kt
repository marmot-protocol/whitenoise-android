package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.OnboardingDeviceDiscoveryFfi
import dev.ipf.marmotkit.OnboardingSingleDeviceNoticeFfi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale

/** How far the offer to link a newly signed-in device has got for one account. */
internal enum class DeviceLinkOfferStage {
    /** Sign-in found the account on another installation and the offer has not been answered. */
    Offer,

    /** The user chose Not now, so the chat list keeps a reminder until it is dismissed or the device links. */
    Reminder,
}

/** Whether MDK's sign-in device check found another installation of the account, which is what linking joins. */
internal fun foundOtherInstallation(notice: OnboardingSingleDeviceNoticeFfi?): Boolean =
    notice?.discovery == OnboardingDeviceDiscoveryFfi.OTHER_INSTALLATION_POSSIBLE

/**
 * Remembers, per account, whether this device still offers to link itself after sign-in. It is presentation state
 * only: it never starts, answers or cancels a link, and MDK's roster overrides it once the device is linked.
 */
@Suppress("TooManyFunctions")
internal class DeviceLinkOffers(
    private val preferences: SharedPreferences,
) {
    private val mutationLock = Any()

    // A composition can be discarded after caching this process-wide store. Keep snapshot state in
    // the collecting host so another composition can always read the same offer during startup.
    private val revision = MutableStateFlow(0L)
    private val activeAccount = MutableStateFlow<String?>(null)
    val stageRevision = revision.asStateFlow()
    val linkingAccount = activeAccount.asStateFlow()

    /** The account whose linking steps are open over the app, or null. Not kept across process death. */
    val linkingFor: String? get() = activeAccount.value

    // Set by the tap that opens the steps and taken once, so only that tap can start a request.
    private var startRequested = false

    /** The durable repair receipt for this account. Use under account lifetime on the native IO dispatcher. */
    fun repair(accountIdHex: String) = DeviceLinkRepair(preferences, accountIdHex)

    /** Opens the steps for [accountIdHex]. Resuming a comparison must never start a replacement request. */
    fun openLinking(
        accountIdHex: String,
        startIfNeeded: Boolean = true,
    ) {
        if (stage(accountIdHex) == DeviceLinkOfferStage.Offer) postpone(accountIdHex)
        startRequested = startIfNeeded
        activeAccount.value = accountIdHex
    }

    /**
     * Whether the tap that opened the steps still has to start a request. True once per tap: steps redrawn after a
     * lock, a rotation or a restart never start another request by themselves.
     */
    fun takeStartRequest(): Boolean {
        val requested = startRequested
        startRequested = false
        return requested
    }

    /** Closes the linking steps. The link itself carries on in MDK. */
    fun closeLinking() {
        startRequested = false
        activeAccount.value = null
    }

    /** The stage recorded for [accountIdHex], or null when nothing is offered. */
    fun stage(accountIdHex: String?): DeviceLinkOfferStage? {
        val stored = accountIdHex?.let { preferences.getString(key(it), null) }
        return DeviceLinkOfferStage.entries.firstOrNull { it.name == stored }
    }

    /** Records what sign-in found: an offer when another installation exists, and nothing otherwise. */
    fun recordSignIn(
        accountIdHex: String,
        otherInstallationFound: Boolean,
    ) = write(accountIdHex, DeviceLinkOfferStage.Offer.takeIf { otherInstallationFound })

    /**
     * Durably persists what sign-in found with a synchronous commit. Call off the main thread before acknowledging
     * onboarding so process death cannot lose the link offer; returns false if the commit failed.
     */
    fun recordSignInSync(
        accountIdHex: String,
        otherInstallationFound: Boolean,
    ): Boolean {
        val stage = DeviceLinkOfferStage.Offer.takeIf { otherInstallationFound }
        return synchronized(mutationLock) {
            val editor = preferences.edit()
            if (stage == null) editor.remove(key(accountIdHex)) else editor.putString(key(accountIdHex), stage.name)
            val saved = editor.commit()
            if (saved) revision.update { it + 1 }
            saved
        }
    }

    /** Not now: the offer becomes the chat list's reminder. */
    fun postpone(accountIdHex: String) = write(accountIdHex, DeviceLinkOfferStage.Reminder)

    /** Forgets every stage and repair receipt of an account not in [accountIdsHex], committed synchronously. */
    fun retainAccounts(accountIdsHex: Collection<String>) {
        val kept = accountIdsHex.mapTo(mutableSetOf()) { it.trim().lowercase(Locale.ROOT) }
        removeMatchingAccounts(throwOnCommitFailure = false) { it !in kept }
    }

    /** Forgets stage and repair state for one departing [accountIdHex] with a synchronous commit. */
    fun forgetAccount(accountIdHex: String) {
        val target = accountIdHex.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty) ?: return
        removeMatchingAccounts(throwOnCommitFailure = false) { it == target }
    }

    /**
     * Account residue reconciliation hook: durably removes offer stages and repair receipts for every account id
     * [removeAccountId] accepts, throwing on commit failure so reconciliation retries on the next account list.
     */
    fun removeAccounts(removeAccountId: (String) -> Boolean) {
        removeMatchingAccounts(throwOnCommitFailure = true, removeAccountId = removeAccountId)
    }

    private fun removeMatchingAccounts(
        throwOnCommitFailure: Boolean,
        removeAccountId: (String) -> Boolean,
    ) {
        synchronized(mutationLock) {
            val activeLink = linkingFor
            if (activeLink != null && removeAccountId(activeLink.trim().lowercase(Locale.ROOT))) {
                closeLinking()
            }
            val stale =
                preferences.all.keys.filter { entry ->
                    when {
                        entry.startsWith(STAGE_PREFIX) ->
                            removeAccountId(entry.removePrefix(STAGE_PREFIX).trim().lowercase(Locale.ROOT))
                        entry.startsWith(REPAIR_PREFIX) ->
                            removeAccountId(entry.removePrefix(REPAIR_PREFIX).trim().lowercase(Locale.ROOT))
                        else -> false
                    }
                }
            if (stale.isEmpty()) return
            val editor = preferences.edit()
            stale.forEach(editor::remove)
            val saved = editor.commit()
            if (!saved) {
                check(!throwOnCommitFailure) { "device link offer cleanup not saved" }
                return
            }
            revision.update { it + 1 }
        }
    }

    /** Ends the offer, because the user dismissed the reminder or the device is linked. */
    fun clear(accountIdHex: String) = write(accountIdHex, null)

    private fun write(
        accountIdHex: String,
        stage: DeviceLinkOfferStage?,
    ) {
        val editor = preferences.edit()
        if (stage == null) editor.remove(key(accountIdHex)) else editor.putString(key(accountIdHex), stage.name)
        editor.apply()
        revision.update { it + 1 }
    }

    private fun key(accountIdHex: String) = STAGE_PREFIX + accountIdHex.trim().lowercase(Locale.ROOT)

    internal companion object {
        const val PREFERENCES_NAME = "whitenoise.device_link_offers"
        private const val STAGE_PREFIX = "stage."
        internal const val REPAIR_PREFIX = "repair.rotation."

        @Volatile
        private var shared: Pair<Context, DeviceLinkOffers>? = null

        /** The one store for the process, so the sign-in flow, the offer and the reminder see the same stage. */
        fun shared(context: Context): DeviceLinkOffers {
            val app = context.applicationContext
            shared?.takeIf { it.first === app }?.second?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.first === app }?.second
                    ?: DeviceLinkOffers(
                        app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
                    ).also { shared = app to it }
            }
        }
    }
}
