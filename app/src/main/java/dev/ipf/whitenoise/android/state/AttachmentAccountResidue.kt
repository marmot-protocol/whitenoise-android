package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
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
 * job, and forgets the network waits and intent records of those transfers. Work queued before transfers carried
 * an account tag is found by the automatic backlog tag; older explicit work ends when it next runs.
 */
internal fun cancelAccountAttachmentWork(
    context: Context,
    accountRef: String,
) {
    val appContext = context.applicationContext
    val manager = WorkManager.getInstance(appContext)
    val tags = listOf(attachmentAccountTag(accountRef), attachmentAutomaticAccountTag(accountRef))
    val identities =
        tags
            .flatMap { tag -> manager.getWorkInfosByTag(tag).get() }
            .flatMapTo(mutableSetOf()) { info -> info.tags.filter { it.startsWith(ATTACHMENT_IDENTITY_TAG_PREFIX) } }
    tags.forEach { tag -> manager.cancelAllWorkByTag(tag).result.get() }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        identities += cancelUserInitiatedAttachmentJobs(appContext, accountRef)
    }
    AutomaticAttachmentNetworkWaits.get(appContext).run { waiting(accountRef).forEach { forget(it.request) } }
    val token = attachmentIdentityDigest(accountRef)
    attachmentIntentStore(appContext).forgetAccounts(identities) { it == token }
}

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
