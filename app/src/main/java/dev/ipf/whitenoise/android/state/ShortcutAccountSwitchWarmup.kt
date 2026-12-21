package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

private const val SHORTCUT_WARM_IDLE_DELAY_MS = 1_500L

/** Captured fences verified before storing a background-warmed shortcut account snapshot. */
private data class ShortcutWarmFence(
    val runtimeGeneration: Int,
    val profileResetEpoch: Int,
    val publicProfileLifetime: Long,
    val unreadRevision: Long,
    val invalidationVersion: Long,
    val topBarIds: List<String>,
    val pickerRevisions: Map<String, ProfileAccountRevision>,
)

/**
 * Returns a valid warm presentation snapshot for an interactive quick switch without native or disk reads,
 * preserving its capture-time `pickerRevisions` so a concurrent profile edit still wins at publication.
 */
internal fun WhiteNoiseAppState.takeWarmShortcutAccountSwitchSnapshot(
    accountRef: String,
    plan: AccountSwitchPreloadPlan,
): AccountSwitchLocalSnapshot? {
    val interactiveOnly = plan.loadLocalRows && !plan.includePresentationSeeds && !plan.startupRestoration
    if (!interactiveOnly) return null
    return if (isShortcutWarmCacheBlocked()) {
        shortcutSwitchWarmCache.clear()
        null
    } else {
        eligibleShortcutAccount(accountRef)?.let {
            val topBarIds = accountSwitchProfileSeedIds(emptyList(), accounts, accountRef, includeTargetSelf = true)
            shortcutSwitchWarmCache.takeIfValid(
                accountRef = accountRef,
                runtimeGeneration = runtimeGeneration,
                profileResetEpoch = retainedTopBarAvatarResetEpoch(),
                publicProfileLifetime = AvatarImageLoader.currentPublicProfileLifetime(),
                expectedTopBarIds = topBarIds,
            )
        }
    }
}

/**
 * Captures the departing account's live projected chat list and in-memory avatars right before
 * [clearPreviousAccountState] evicts them so switching back (B -> A) is single-frame instant.
 */
internal fun WhiteNoiseAppState.captureDepartingShortcutAccountSnapshot(previousAccountRef: String?) {
    // An admitted local chat removal hides its row before MDK commits and holds this lock until it settles.
    if (!appInForeground || isShortcutWarmCacheBlocked() || localGroupDeleteCleanupMutex.isLocked) return
    val summary = eligibleShortcutAccount(previousAccountRef) ?: return
    val label = summary.label
    val startVersion = shortcutSwitchWarmCache.invalidationVersion(label)
    val controller = chatsController?.takeIf { it.accountRef == label && it.hasLoadedLocalSnapshot }
    val presentedRows = controller?.let(::buildPresentedRowsFromController)
    if (presentedRows != null) {
        val topBarIds = accountSwitchProfileSeedIds(emptyList(), accounts, label, includeTargetSelf = true)
        val pickerRevisions = topBarIds.associateBy({ it.lowercase(Locale.ROOT) }, ::profileAccountRevisionForCompose)
        val profileSeeds =
            topBarIds.mapNotNull { id ->
                userProfileCached(id)?.let { profile -> accountSwitchProfileSeed(id, profile, null) }
            }
        val rows = presentedRows.map { it.row }
        val mentions = cachedSwitchPreviewMentions(rows)
        val snapshot =
            AccountSwitchLocalSnapshot(
                accountRef = label,
                activeAccountIdHex = summary.accountIdHex,
                rows = rows,
                groups = emptyList(),
                memberIds = emptyList(),
                profiles = mergePreviewMentionSeeds(profileSeeds, mentions),
                presentedRows = presentedRows,
                firstFrameAvatars = cachedFirstFrameDurableAvatars(label, presentedRows),
                pickerRevisions = pickerRevisions,
                prewarmAvatarsAfterPublish = true,
                previewMentionAccountIds = mentions.accountIds,
            )
        shortcutSwitchWarmCache.putIfUnchanged(
            ShortcutAccountSwitchWarmCache.Entry(
                accountRef = label,
                runtimeGeneration = runtimeGeneration,
                profileResetEpoch = retainedTopBarAvatarResetEpoch(),
                publicProfileLifetime = AvatarImageLoader.currentPublicProfileLifetime(),
                topBarIds = topBarIds,
                snapshot = snapshot,
            ),
            expectedVersion = startVersion,
        )
    }
}

/**
 * Schedules a low-priority idle warmup for up to [MAX_TOP_BAR_OTHER_ACCOUNTS] quick-switch accounts so their
 * first interactive tap hits the warm transient cache without stalling startup or active switch frames.
 */
internal fun WhiteNoiseAppState.scheduleShortcutAccountSwitchWarmup(delayMs: Long = SHORTCUT_WARM_IDLE_DELAY_MS) {
    val candidates =
        if (canRunBackgroundWarmup()) quickSwitchAvatarAccounts().take(MAX_TOP_BAR_OTHER_ACCOUNTS) else emptyList()
    if (candidates.isEmpty()) {
        shortcutSwitchWarmCache.replaceWarmupJob(null)
        return
    }
    val capturedRuntime = runtimeGeneration
    val job =
        mutationsScope.launch {
            if (delayMs > 0L) delay(delayMs)
            for (candidate in candidates) {
                if (!isActive || !canRunBackgroundWarmup() || runtimeGeneration != capturedRuntime) return@launch
                if (activeAccountRef != candidate.label) warmShortcutAccountSnapshot(candidate.label)
            }
        }
    shortcutSwitchWarmCache.replaceWarmupJob(job)
}

/**
 * Reads one secondary shortcut account's local chat-list projection and top-bar profile seeds off Main and
 * caches the transient snapshot only if runtime, unread, lock, and account eligibility remain unchanged.
 */
internal suspend fun WhiteNoiseAppState.warmShortcutAccountSnapshot(accountRef: String): Boolean {
    val summary =
        if (!canRunBackgroundWarmup() || activeAccountRef == accountRef) {
            null
        } else {
            eligibleShortcutAccount(accountRef)
        }
    if (summary == null) return false
    val fence = captureShortcutWarmFence(accountRef)
    val alreadyWarm =
        shortcutSwitchWarmCache.hasValid(
            accountRef,
            fence.runtimeGeneration,
            fence.profileResetEpoch,
            fence.publicProfileLifetime,
            fence.topBarIds,
        )
    return alreadyWarm || readAndStoreWarmShortcutSnapshot(summary, fence)
}

/** Whether App Lock or an active teardown currently forbids reading or populating warm switch snapshots. */
private fun WhiteNoiseAppState.isShortcutWarmCacheBlocked(): Boolean =
    appLock.screenVisible ||
        appLock.evaluationPending ||
        signOutInProgress ||
        wipeInProgress

/** Whether background idle warming is permitted in the current foreground and runtime state. */
private fun WhiteNoiseAppState.canRunBackgroundWarmup(): Boolean =
    appInForeground &&
        !isShortcutWarmCacheBlocked() &&
        marmotOrNull() != null

/** Returns [label]'s account summary only when it is a signed-in, setup-eligible signing account. */
private fun WhiteNoiseAppState.eligibleShortcutAccount(label: String?): AccountSummaryFfi? =
    label
        ?.takeIf(String::isNotBlank)
        ?.let { target -> accounts.firstOrNull { it.label == target } }
        ?.takeIf { it.isSignedInSigningAccount() && accountSetup.eligible(it) }

/** Captures the live runtime, profile, unread, and top-bar fences for one background warmup read. */
private fun WhiteNoiseAppState.captureShortcutWarmFence(accountRef: String): ShortcutWarmFence {
    val topBarIds = accountSwitchProfileSeedIds(emptyList(), accounts, accountRef, includeTargetSelf = true)
    return ShortcutWarmFence(
        runtimeGeneration = runtimeGeneration,
        profileResetEpoch = retainedTopBarAvatarResetEpoch(),
        publicProfileLifetime = AvatarImageLoader.currentPublicProfileLifetime(),
        unreadRevision = accountUnreadStore.revisionFor(accountRef),
        invalidationVersion = shortcutSwitchWarmCache.invalidationVersion(accountRef),
        topBarIds = topBarIds,
        pickerRevisions = topBarIds.associateBy({ it.lowercase(Locale.ROOT) }, ::profileAccountRevisionForCompose),
    )
}

/** Performs the off-main local read and stores the resulting transient snapshot if [fence] still holds. */
private suspend fun WhiteNoiseAppState.readAndStoreWarmShortcutSnapshot(
    summary: AccountSummaryFfi,
    fence: ShortcutWarmFence,
): Boolean {
    val accountRef = summary.label
    val presentedRows =
        runCatchingCancellable {
            marmotIo(MarmotTraceSection.CHAT_LIST_READ) {
                presentedChatList(accountRef, includeArchived = true)
            }.rows
        }.getOrNull()
    val profileSeeds =
        if (presentedRows != null) {
            runCatchingCancellable { loadSwitchProfileSeeds(fence.topBarIds) }.getOrNull()
        } else {
            null
        }
    val mentions =
        if (profileSeeds != null) {
            loadSwitchPreviewMentions(checkNotNull(presentedRows).map { it.row })
        } else {
            SwitchPreviewMentions.Empty
        }
    val valid = presentedRows != null && profileSeeds != null && isWarmFenceStillCurrent(accountRef, fence)
    return if (valid) {
        val rows = checkNotNull(presentedRows)
        val snapshot =
            AccountSwitchLocalSnapshot(
                accountRef = accountRef,
                activeAccountIdHex = summary.accountIdHex,
                rows = rows.map { it.row },
                groups = emptyList(),
                memberIds = emptyList(),
                profiles = mergePreviewMentionSeeds(checkNotNull(profileSeeds), mentions),
                presentedRows = rows,
                firstFrameAvatars = cachedFirstFrameDurableAvatars(accountRef, rows),
                pickerRevisions = fence.pickerRevisions,
                prewarmAvatarsAfterPublish = true,
                previewMentionAccountIds = mentions.accountIds,
            )
        shortcutSwitchWarmCache.putIfUnchanged(
            ShortcutAccountSwitchWarmCache.Entry(
                accountRef = accountRef,
                runtimeGeneration = fence.runtimeGeneration,
                profileResetEpoch = fence.profileResetEpoch,
                publicProfileLifetime = fence.publicProfileLifetime,
                topBarIds = fence.topBarIds,
                snapshot = snapshot,
            ),
            expectedVersion = fence.invalidationVersion,
        )
    } else {
        false
    }
}

/** Verifies runtime, unread, lock, foreground, and account fences before admitting a warm snapshot. */
private fun WhiteNoiseAppState.isWarmFenceStillCurrent(
    accountRef: String,
    fence: ShortcutWarmFence,
): Boolean {
    val epochsCurrent =
        runtimeGeneration == fence.runtimeGeneration &&
            retainedTopBarAvatarResetEpoch() == fence.profileResetEpoch &&
            AvatarImageLoader.currentPublicProfileLifetime() == fence.publicProfileLifetime
    val accountCurrent =
        appInForeground &&
            !isShortcutWarmCacheBlocked() &&
            activeAccountRef != accountRef &&
            eligibleShortcutAccount(accountRef) != null
    return epochsCurrent &&
        accountCurrent &&
        accountUnreadStore.revisionFor(accountRef) == fence.unreadRevision &&
        accountSwitchProfileSeedIds(emptyList(), accounts, accountRef, includeTargetSelf = true) == fence.topBarIds
}

/**
 * Reconstructs authoritative [PresentedChatRowFfi] entries from [controller]'s live in-memory projection maps.
 * Returns null unless the maps hold the complete window's current frame: a newer page can be installed
 * while its rows are still preparing avatars, and those maps would then omit it.
 */
@Suppress("ReturnCount")
private fun buildPresentedRowsFromController(controller: ChatsController): List<PresentedChatRowFfi>? {
    val windows = controller.chatListWindows ?: return null
    val staged = controller.stagedChatListFrame ?: return null
    if (staged.windows !== windows || staged.revision != windows.currentRevision || !windows.isComplete()) return null
    val result = ArrayList<PresentedChatRowFfi>(controller.chatRowsByGroup.size)
    var complete = true
    for ((key, row) in controller.chatRowsByGroup) {
        val authoritativeRow = controller.optimisticChatListPreviewByGroup[key]?.baselineRow ?: row
        val presentation = controller.selectedPresentationsByGroup[key]
        val preview = controller.selectedPreviewsByGroup[key]
        val actions = controller.selectedActionsByGroup[key]
        if (presentation == null || preview == null || actions == null) {
            complete = false
            break
        }
        result +=
            PresentedChatRowFfi(
                row = authoritativeRow,
                presentation = presentation,
                preview = preview,
                actions = actions,
                draftVersion = null,
                avatarAsset = controller.selectedAvatarAssetsByGroup[key],
            )
    }
    return result.takeIf { complete }
}
