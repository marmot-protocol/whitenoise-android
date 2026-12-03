package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager

/**
 * Forgets the attachment pauses, owned cancels and pending installer handoff
 * of every account [match] marks departed.
 */
internal fun forgetAttachmentAccounts(
    context: Context,
    match: AccountResidueMatch,
) {
    val store = attachmentIntentStore(context.applicationContext)
    // The plain records go first so an unreadable sealed handoff never keeps them.
    store.forgetAccounts(emptySet(), match::labelToken)
    store.pendingInstallerHandoff()?.takeIf { match.label(it.transfer.accountRef) }?.let(store::consumeInstallerHandoff)
}

/**
 * Sign Out & Wipe: cancels every attachment transfer [accountRef] queued, as WorkManager work or a user-initiated
 * job, and forgets the intent records of those transfers. Work queued before transfers carried an account tag is
 * found by the automatic backlog tag; older explicit work ends when it next runs. Each step runs even if one before
 * it failed.
 */
internal fun cancelAccountAttachmentWork(
    context: Context,
    accountRef: String,
) {
    val appContext = context.applicationContext
    val tags = listOf(attachmentAccountTag(accountRef), attachmentAutomaticAccountTag(accountRef))
    val identities = mutableSetOf<String>()
    attemptResidueCleanup("attachment work manager") {
        retireAndCancelAttachmentWork(WorkManager.getInstance(appContext), tags, identities)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        attemptResidueCleanup("attachment job") {
            identities += cancelUserInitiatedAttachmentJobs(appContext, accountRef)
        }
    }
    val token = attachmentIdentityDigest(accountRef)
    attemptResidueCleanup("attachment intent") {
        attachmentIntentStore(appContext).forgetAccounts(identities) { it == token }
    }
}

/** Retires the account's unfinished attachment work in place, then cancels it; collects transfer identity tags. */
private fun retireAndCancelAttachmentWork(
    manager: WorkManager,
    tags: List<String>,
    identities: MutableSet<String>,
) {
    attemptResidueCleanup("attachment work lookup") {
        val infos = tags.flatMap { tag -> manager.getWorkInfosByTag(tag).get() }.distinctBy(WorkInfo::id)
        infos.flatMapTo(identities) { info -> info.tags.filter { it.startsWith(ATTACHMENT_IDENTITY_TAG_PREFIX) } }
        infos.filterNot { it.state.isFinished }.forEach { info ->
            attemptResidueCleanup("attachment work retirement") { manager.updateWork(inertAttachmentWork(info)).get() }
        }
    }
    tags.forEach { tag -> attemptResidueCleanup("attachment work") { manager.cancelAllWorkByTag(tag).result.get() } }
}

/**
 * The spec that replaces [info]'s unfinished work in place before it is cancelled: the same id and tags, no transfer
 * and no backoff opt-in. WorkManager 2.12 can return a cancelled running worker that opted into interruption backoff
 * to ENQUEUED (see [AttachmentDownloadWorker.retireWork], which needs the request a WorkInfo does not carry). The
 * row it requeues then holds this spec, which decodes no transfer and fails without network work.
 */
internal fun inertAttachmentWork(info: WorkInfo): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<AttachmentDownloadWorker>()
        .setId(info.id)
        .apply { info.tags.forEach(::addTag) }
        .build()

/** Cancels [accountRef]'s pending user-initiated transfers and returns their identity tags. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private fun cancelUserInitiatedAttachmentJobs(
    context: Context,
    accountRef: String,
): List<String> {
    val requests = AttachmentUserInitiatedDownloads.pendingRequests(context).filter { it.accountRef == accountRef }
    requests.forEach { AttachmentUserInitiatedDownloads.cancel(context, it) }
    return requests.map(::attachmentIdentityTag)
}
