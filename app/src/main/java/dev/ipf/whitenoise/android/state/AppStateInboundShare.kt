package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.share.CappedShareStreamStaging
import dev.ipf.whitenoise.android.share.SHARE_STREAM_MAX_ITEMS
import dev.ipf.whitenoise.android.share.SharePayload
import dev.ipf.whitenoise.android.share.retainShareAtDestination
import dev.ipf.whitenoise.android.ui.conversation.presentAttachmentAdmission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stage an inbound Android share for the explicitly chosen local account.
 *
 * The system-share picker can enumerate a non-active account, so resolving
 * through [activeAccountRef] here would silently move the draft and stream
 * ownership to whichever account happened to be active at commit time.
 * Return false when the chosen account is no longer a signed-in signing
 * account; callers keep the picker/recovery path visible in that case.
 */
fun WhiteNoiseAppState.stageInboundShare(
    accountRef: String,
    targetGroupIds: List<String>,
    payload: SharePayload,
    isDestinationEligible: (List<String>) -> Boolean = { true },
): Boolean {
    val target = validatedInboundShareTarget(accountRef, targetGroupIds)
    if (target == null || !isDestinationEligible(target.groupIds)) return false
    shareInboundStager.stageToChats(
        context = appContext,
        accountIdHex = target.accountIdHex,
        groupIds = target.groupIds,
        payload = payload,
        draftAccountRef = accountRef,
    )
    return true
}

/**
 * Prepares provider MIME metadata on I/O for the automatic Direct Share
 * route, then applies draft/staging state on the calling Main coroutine.
 */
suspend fun WhiteNoiseAppState.stageInboundShareForFirstFrame(
    accountRef: String,
    targetGroupIds: List<String>,
    payload: SharePayload,
    isDestinationEligible: (List<String>) -> Boolean = { true },
    shouldCommit: () -> Boolean = { true },
): Boolean {
    val initialTarget = validatedInboundShareTarget(accountRef, targetGroupIds)
    if (initialTarget == null || !shouldCommit() || !isDestinationEligible(initialTarget.groupIds)) return false
    val prepared = withContext(Dispatchers.IO) { shareInboundStager.prepare(appContext, payload) }
    return retainShareAtDestination(
        appContext,
        initialTarget.accountIdHex,
        initialTarget.groupIds,
        payload,
    ) { droppedCount ->
        val stillValid =
            shouldCommit() &&
                validatedInboundShareTarget(accountRef, targetGroupIds) == initialTarget &&
                isDestinationEligible(initialTarget.groupIds)
        if (!stillValid) {
            false
        } else {
            shareInboundStager.stagePreparedToChats(
                initialTarget.accountIdHex,
                initialTarget.groupIds,
                if (payload.importReady) prepared.copy(streamStaging = null) else prepared,
                accountRef,
            )
            if (payload.importReady && payload.streamUris.isNotEmpty()) shareStaging.notifyTextStaged()
            val offered = payload.streamUris.size
            presentAttachmentAdmission(appContext, (offered - droppedCount).coerceAtLeast(0), offered)
            true
        }
    }
}

/** Revalidates account ownership and de-duplicates recipient ids at the commit boundary. */
private fun WhiteNoiseAppState.validatedInboundShareTarget(
    accountRef: String,
    targetGroupIds: List<String>,
): ValidatedInboundShareTarget? {
    val account =
        accounts.firstOrNull { summary ->
            summary.label == accountRef && summary.isSignedInSigningAccount()
        } ?: return null
    val validGroupIds = targetGroupIds.filter(String::isNotBlank).distinct()
    return validGroupIds
        .takeIf { it.isNotEmpty() }
        ?.let { ValidatedInboundShareTarget(account.accountIdHex, it) }
}

/** Account-bound destination resolved immediately before local staging. */
private data class ValidatedInboundShareTarget(
    val accountIdHex: String,
    val groupIds: List<String>,
)

fun WhiteNoiseAppState.consumeInboundShareStreamsCapped(
    groupIdHex: String,
    existingMediaCount: Int,
    existingDocumentCount: Int,
    maxItems: Int = SHARE_STREAM_MAX_ITEMS,
): CappedShareStreamStaging? {
    val accountIdHex = activeAccount?.accountIdHex ?: return null
    return shareStaging.consumeCapped(
        accountIdHex = accountIdHex,
        groupIdHex = groupIdHex,
        existingMediaCount = existingMediaCount,
        existingDocumentCount = existingDocumentCount,
        maxItems = maxItems,
    )
}

/**
 * Incorporates a newly created identity without duplicating either its local
 * account label or its case-insensitive public identity. The caller publishes
 * this result under the account-list staleness guard.
 */
internal fun accountSummariesWithCreatedIdentity(
    current: List<AccountSummaryFfi>,
    created: AccountSummaryFfi,
): List<AccountSummaryFfi> {
    val existingIndex =
        current.indexOfFirst {
            it.label == created.label || it.accountIdHex.equals(created.accountIdHex, ignoreCase = true)
        }
    if (existingIndex < 0) return current + created
    return current.toMutableList().also { it[existingIndex] = created }
}

/** Accepts an upload result only for the account session that launched it. */
internal fun shouldAcceptMediaUploadForAccount(
    conversationAccountRef: String?,
    capturedMediaUploadSessionEpoch: Long,
    activeAccountRef: String?,
    currentMediaUploadSessionEpoch: Long,
): Boolean =
    conversationAccountRef != null &&
        conversationAccountRef == activeAccountRef &&
        capturedMediaUploadSessionEpoch == currentMediaUploadSessionEpoch
