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
    val records = scan?.entries.orEmpty()
    val pending = records.filter { !it.voiceOnly && (it.contactPending || it.deviceResiduePending) }
    if (marmotOrNull() == null && pending.isEmpty() && !unreadable) return
    val token = accountListLifetime.capture()
    val listed = marmotIo { listAccounts() }
    val present = listed.mapTo(mutableSetOf()) { it.label }
    val absent = pending.filterNot { it.account in present }
    if (!finishInterruptedWipesBeforeImport(absent, listed.isEmpty(), token)) {
        presentAccountWipeCleanupFailure()
        throw AccountWipeCleanupPending()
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
    if (!removed || !accountListLifetime.isCurrent(token)) {
        presentAccountWipeCleanupFailure()
        throw AccountWipeCleanupPending()
    }
}

/**
 * An import can immediately restore the wiped label. Complete last-account diagnostics while the inventory
 * still proves the device empty, including a removal saved by an earlier, interrupted cleanup attempt.
 */
private suspend fun WhiteNoiseAppState.finishInterruptedWipesBeforeImport(
    absent: List<AccountWipeCleanup>,
    empty: Boolean,
    token: Long,
): Boolean {
    val current = { accountListLifetime.isCurrent(token) }
    val unfinished = absent.filter { !it.departureConfirmed || (empty && it.deviceResiduePending) }
    if (unfinished.any { !it.departureConfirmed && !confirmsAccountAbsence(it.account) } || !current()) return false
    val shareFiles by lazy { PrivateShareFiles(appContext) }
    val settled =
        unfinished.all { cleanup ->
            val finished =
                runCatchingCancellable {
                    finishAccountWipeCleanup(
                        cleanup.copy(removed = true, reconstructed = false),
                        shareFiles,
                        deviceEmpty = empty,
                        accountListToken = token,
                        stillCurrent = current,
                    )
                }.getOrDefault(false)
            // A recorded private cleanup can block activation later. An empty-device obligation cannot wait
            // until after login, when the restored account changes the meaning of the inventory.
            finished || (!empty && readAccountWipeCleanup { pendingFor(cleanup.account) }?.removed == true)
        }
    val verified = settled && current()
    return verified && (!empty || reconcilePendingLastAccountDeviceResidue(emptyList(), token))
}
