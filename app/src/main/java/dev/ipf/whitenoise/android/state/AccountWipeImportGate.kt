package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.UndeclaredThrowableException
import java.nio.file.Files
import java.nio.file.LinkOption

/** A missing runtime or failed storage check keeps the private files and the pending journal. */
internal suspend fun WhiteNoiseAppState.confirmsAccountAbsence(account: String): Boolean =
    runCatchingException {
        marmotIo { confirmsRemovalForMediaCleanup(account, attachmentHandoffAccountsRoot(appContext)) }
    }.getOrDefault(false)

/**
 * The pinned binding can return UnknownAccount when it cannot stat an account's record. Android only releases
 * originals when the local lookup returns that exact error and the account's app-private directory is verifiably
 * gone. An unreadable parent, a dangling link, or an inaccessible entry must keep the retry pending. The host
 * never opens a native account record or infers membership from the directory alone.
 */
internal fun MarmotInterface.confirmsRemovalForMediaCleanup(
    account: String,
    accountsRoot: File,
): Boolean {
    val failure = runCatchingException { accountNip65Relays(account) }.exceptionOrNull()
    val cause = (failure as? UndeclaredThrowableException)?.undeclaredThrowable ?: failure
    if ((cause as? MarmotKitException.UnknownAccount)?.accountRef != account) return false
    val root = accountsRoot.toPath()
    val directory = root.resolve(account)
    return directory.parent == root &&
        Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) &&
        accountsRoot.list()?.none { it == account } == true &&
        Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)
}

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
