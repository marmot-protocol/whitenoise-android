package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.lang.reflect.UndeclaredThrowableException

/**
 * MDK can omit unreadable records from listAccounts. Its local NIP-65 read resolves the individual account
 * first. Only an explicit UnknownAccount for that label is evidence of absence, never an empty relay list,
 * a missing runtime, or a storage error. JVM proxies can wrap the checked binding exception.
 */
internal suspend fun WhiteNoiseAppState.confirmsAccountAbsence(account: String): Boolean =
    runCatchingException {
        marmotIo {
            // Check the typed error at the native call, before coroutine stack recovery can wrap it.
            val failure = runCatchingException { accountNip65Relays(account) }.exceptionOrNull()
            val cause = (failure as? UndeclaredThrowableException)?.undeclaredThrowable ?: failure
            (cause as? MarmotKitException.UnknownAccount)?.accountRef == account
        }
    }.getOrDefault(false)

/**
 * Settles wipes that a process stop cut short before an import or signer login can restore their label. A record
 * still awaiting its removal confirmation needs an individual absence check. That confirmation keeps the session
 * closed until cleanup succeeds.
 * Absent accounts whose journal predates contact tracking, already finished, or cannot be read also have their
 * contact details removed here before import runs. Accounts still listed are never touched. Throws
 * [AccountWipeCleanupPending] when known cleanup cannot finish safely. If every journal can be read, an
 * unreadable contact store alone is allowed and confirmed pending wipes are still checked at activation.
 */
internal suspend fun WhiteNoiseAppState.settleInterruptedWipes() {
    val scan = readAccountWipeCleanup { scan() }
    // A journal that cannot be listed is treated like an unreadable record.
    val unreadable = scan?.hasUnreadable ?: true
    val unconfirmed = scan?.entries.orEmpty().filter { it.contactPending && !it.removed && !it.voiceOnly }
    if (marmotOrNull() == null && unconfirmed.isEmpty() && !unreadable) return
    val listed = marmotIo { listAccounts() }
    val present = listed.mapTo(mutableSetOf()) { it.label }
    val absent = unconfirmed.filterNot { it.account in present }
    if (absent.any { !confirmsAccountAbsence(it.account) }) {
        presentAccountWipeCleanupFailure()
        throw AccountWipeCleanupPending()
    }
    var settled = true
    if (absent.isNotEmpty()) {
        val shareFiles = PrivateShareFiles(appContext)
        absent.forEach { cleanup ->
            val finished =
                runCatchingCancellable {
                    finishAccountWipeCleanup(cleanup.copy(removed = true), shareFiles, deviceEmpty = listed.isEmpty())
                }.getOrDefault(false)
            val recorded = readAccountWipeCleanup { pendingFor(cleanup.account) }
            if (!finished && recorded?.removed != true) settled = false
        }
    }
    // Remove contact details for every account absent from the native inventory, covering pre-upgrade journals,
    // already-finished journals, and unreadable records without touching any still-listed account.
    val departed = AccountResidueMatch.absentFrom(listed)
    val removed =
        withContext(Dispatchers.IO) {
            attemptResidueCleanup("interrupted wipe contacts") {
                contactPictureStore.removeAccounts(departed, allowUnreadableDetails = !unreadable)
            }
        }
    if (!removed) settled = false
    if (!settled) {
        presentAccountWipeCleanupFailure()
        throw AccountWipeCleanupPending()
    }
}
