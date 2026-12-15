package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import dev.ipf.whitenoise.android.ui.onboarding.SignUpOwner
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * How loudly an account's sign-ins are announced outside the Devices screen. Only MDK's evidence raises
 * [Compromise]; an unknown sign-in alone is [Review]; everything else stays on the Devices screen. Time never moves
 * an account from one tier to another.
 */
internal enum class SignInAlertTier {
    /** Nothing to announce: sign-ins from before this device, ones marked as the user's, or ones that went away. */
    Passive,

    /** At least one new sign-in waits for the user's answer. */
    Review,

    /** MDK has an open compromise warning for the account on this device. */
    Compromise,
}

/** Sign-in alerts apply to local-key and external-signer accounts that are signed in here. */
internal fun signInAlertsApply(account: AccountSummaryFfi): Boolean {
    if (account.unlinked) return false
    return account.isSignedInSigningAccount()
}

/**
 * The sign-ins that still ask for an answer: new ones (not from before this device), still signed in, still waiting
 * in MDK's prompt state, and not marked "Mine, don't link" on this device. Set aside (Not now) and answered ones
 * stay in the Devices list only.
 */
internal fun signInsToReview(
    signIns: List<UnrecognizedSignInFfi>,
    mine: Set<String>,
): List<UnrecognizedSignInFfi> =
    signIns.filter {
        !it.beforeThisDevice &&
            it.signedIn &&
            it.state == UnrecognizedSignInStateFfi.PROMPT &&
            it.slotIdHex !in mine
    }

/** The tier for an account's [toReview] sign-ins and open [warning]. */
internal fun signInAlertTier(
    toReview: List<UnrecognizedSignInFfi>,
    warning: List<CompromiseWarningItemFfi>,
): SignInAlertTier =
    when {
        warning.isNotEmpty() -> SignInAlertTier.Compromise
        toReview.isNotEmpty() -> SignInAlertTier.Review
        else -> SignInAlertTier.Passive
    }

/** One warning item's identity, so an item is announced once however often MDK reports it. */
internal fun compromiseWarningKey(item: CompromiseWarningItemFfi): String =
    listOf(item.reason.name, item.slotIdHex, item.occurredAt, item.keyPackageRefHex).joinToString(":")

/** What one account's sign-in notifications should do after a read. */
internal data class SignInNotificationPlan(
    /** The number of sign-ins to show in the review notification, or null to leave it as it is. */
    val reviewCount: Int? = null,
    /** Whether posting [reviewCount] should alert, which only a sign-in not announced before does. */
    val reviewAlerts: Boolean = false,
    /** Whether the review notification should be withdrawn because nothing waits for an answer. */
    val withdrawReview: Boolean = false,
    /** Whether the compromise notification should be posted because the warning gathered something new. */
    val postCompromise: Boolean = false,
    /** Whether the compromise notification should be withdrawn because no warning is open. */
    val withdrawCompromise: Boolean = false,
    /** The sign-ins announced so far, to keep. */
    val announcedSignIns: Set<String> = emptySet(),
    /** The warning items announced so far, to keep. */
    val announcedWarning: Set<String> = emptySet(),
)

/**
 * Decides the notifications for one account. Every sign-in to review is announced once, and several new at once share
 * one alert; a smaller count than the one shown is updated quietly. A warning item is announced once. Nothing waits:
 * the matching notification is withdrawn. [shownReviewCount] is the count on the active notification, 0 when none.
 */
internal fun planSignInNotifications(
    toReview: List<UnrecognizedSignInFfi>,
    warning: List<CompromiseWarningItemFfi>,
    announcedSignIns: Set<String>,
    announcedWarning: Set<String>,
    shownReviewCount: Int,
): SignInNotificationPlan {
    val reviewSlots = toReview.map { it.slotIdHex }.toSet()
    val newSignIns = reviewSlots - announcedSignIns
    val warningKeys = warning.map(::compromiseWarningKey).toSet()
    val newWarning = warningKeys - announcedWarning
    val reviewCount =
        when {
            newSignIns.isNotEmpty() -> reviewSlots.size
            reviewSlots.isNotEmpty() && shownReviewCount > reviewSlots.size -> reviewSlots.size
            else -> null
        }
    return SignInNotificationPlan(
        reviewCount = reviewCount,
        reviewAlerts = newSignIns.isNotEmpty(),
        withdrawReview = reviewSlots.isEmpty(),
        postCompromise = newWarning.isNotEmpty(),
        withdrawCompromise = warningKeys.isEmpty(),
        announcedSignIns = announcedSignIns + reviewSlots,
        announcedWarning = announcedWarning + warningKeys,
    )
}

/** Result of reconciling a policy-qualified identity with current app ownership. */
internal data class SignUpIdentityReconciliation(
    val receiptHandled: Boolean,
    val activated: Boolean,
)

/**
 * Retains a native identity receipt outside replaceable sign-up UI controllers.
 * The receipt is released only after activation or account-list reconciliation
 * has made the created account durable in Android presentation state.
 */
internal class SignUpIdentityCoordinator {
    private val lock = Mutex()

    @Volatile
    private var pending: PendingSignUpIdentity? = null

    /** Creates at most once, preserving the original owner across controller replacement. */
    suspend fun createOrReuse(
        owner: SignUpOwner,
        create: suspend () -> AccountSummaryFfi,
    ): AccountSummaryFfi =
        lock.withLock {
            pending?.account ?: create().also { pending = PendingSignUpIdentity(it, owner) }
        }

    /** True once native creation succeeded and until reconciliation completes. */
    fun hasPendingReceipt(): Boolean = pending != null

    /** Reconciles the retained receipt and clears it only after the caller confirms durable handling. */
    suspend fun reconcile(
        account: AccountSummaryFfi,
        block: suspend (SignUpOwner) -> SignUpIdentityReconciliation,
    ): Boolean =
        lock.withLock {
            val retained = checkNotNull(pending) { "sign-up identity receipt is missing" }
            check(retained.account.label == account.label) { "sign-up identity receipt changed" }
            val result = block(retained.owner)
            if (result.receiptHandled) pending = null
            result.activated
        }

    private data class PendingSignUpIdentity(
        val account: AccountSummaryFfi,
        val owner: SignUpOwner,
    )
}

/**
 * What this device remembers about one account's sign-in alerts. All of it is presentation state for this device:
 * MDK keeps the sign-ins, the answers and the warning.
 */
internal data class SignInAlertRecord(
    /** Sign-ins the user answered "Mine, don't link" here, by slot. MDK has no answer for this yet (marmot#519). */
    val mine: Set<String> = emptySet(),
    /** Sign-ins already announced by a notification, by slot. */
    val announcedSignIns: Set<String> = emptySet(),
    /** Warning items already announced by a notification. */
    val announcedWarning: Set<String> = emptySet(),
    /** Warning items the full-screen alert has already shown. */
    val alertedWarning: Set<String> = emptySet(),
)

/** Keeps [SignInAlertRecord]s per account, keyed by the account's public key. */
internal interface SignInAlertStore {
    /** The record for [accountIdHex]; empty when none was kept. */
    fun read(accountIdHex: String): SignInAlertRecord

    /** Replaces the record for [accountIdHex]. */
    fun write(
        accountIdHex: String,
        record: SignInAlertRecord,
    )

    fun clear(accountIdHex: String) = write(accountIdHex, SignInAlertRecord())

    /** Durably removes records for every account id [removeAccountId] selects. */
    fun removeAccounts(removeAccountId: (String) -> Boolean) = Unit
}

/** [SignInAlertStore] on this device's shared preferences. */
internal class PreferencesSignInAlertStore(
    private val preferences: SharedPreferences,
) : SignInAlertStore {
    override fun read(accountIdHex: String) =
        SignInAlertRecord(
            mine = set(accountIdHex, MINE),
            announcedSignIns = set(accountIdHex, ANNOUNCED_SIGN_INS),
            announcedWarning = set(accountIdHex, ANNOUNCED_WARNING),
            alertedWarning = set(accountIdHex, ALERTED_WARNING),
        )

    override fun write(
        accountIdHex: String,
        record: SignInAlertRecord,
    ) {
        preferences
            .edit()
            .putStringSet(key(accountIdHex, MINE), record.mine)
            .putStringSet(key(accountIdHex, ANNOUNCED_SIGN_INS), record.announcedSignIns)
            .putStringSet(key(accountIdHex, ANNOUNCED_WARNING), record.announcedWarning)
            .putStringSet(key(accountIdHex, ALERTED_WARNING), record.alertedWarning)
            .apply()
    }

    override fun clear(accountIdHex: String) {
        preferences
            .edit()
            .remove(key(accountIdHex, MINE))
            .remove(key(accountIdHex, ANNOUNCED_SIGN_INS))
            .remove(key(accountIdHex, ANNOUNCED_WARNING))
            .remove(key(accountIdHex, ALERTED_WARNING))
            .commit()
    }

    override fun removeAccounts(removeAccountId: (String) -> Boolean) {
        val stale =
            preferences.all.keys.filter { storedKey ->
                val accountId = storedKey.substringBeforeLast('.', "")
                accountId.isNotEmpty() && removeAccountId(accountId)
            }
        if (stale.isEmpty()) return
        val editor = preferences.edit()
        stale.forEach(editor::remove)
        check(editor.commit()) { "sign-in alert cleanup not saved" }
    }

    // The returned set must not be modified, so it is copied.
    private fun set(
        accountIdHex: String,
        field: String,
    ): Set<String> = preferences.getStringSet(key(accountIdHex, field), null)?.toSet().orEmpty()

    private fun key(
        accountIdHex: String,
        field: String,
    ) = "$accountIdHex.$field"

    companion object {
        const val PREFERENCES_NAME = "sign_in_alerts"
        private const val MINE = "mine"
        private const val ANNOUNCED_SIGN_INS = "announced_sign_ins"
        private const val ANNOUNCED_WARNING = "announced_warning"
        private const val ALERTED_WARNING = "alerted_warning"
    }
}
