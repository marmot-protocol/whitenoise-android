package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.state.GroupInviteNotificationIdentityRefreshStore.RefreshCandidate
import kotlinx.coroutines.launch

/** What [InviteNameRefresh] needs from the app: the lock, a scope, the post fences and the invite card itself. */
internal interface InviteNameRefreshHost {
    /** Whether the app lock currently covers the screen. */
    val screenLocked: Boolean

    /** Runs [block] in the profile scope, where profile resolution delivers names. */
    fun launch(block: suspend () -> Unit)

    /** Whether a post captured under these generations may still write, whatever the lock. */
    fun isPostCurrent(
        update: NotificationUpdateFfi,
        postEpoch: Long,
        accountCacheEpoch: Long,
        engineMuted: Boolean,
    ): Boolean

    /** Whether a post captured under these generations may still be enriched. */
    fun isEnrichmentAllowed(
        update: NotificationUpdateFfi,
        postEpoch: Long,
        accountCacheEpoch: Long,
        engineMuted: Boolean,
    ): Boolean

    /** Whether the invite card for [update] is still in the tray. */
    fun isInviteCardActive(update: NotificationUpdateFfi): Boolean

    /** Rewrites the active invite card with its sender's resolved name, silently, under the same fences. */
    suspend fun rewriteInviteCard(
        update: NotificationUpdateFfi,
        resolvedProfileName: String?,
        postEpoch: Long,
        accountCacheEpoch: Long,
        engineMuted: Boolean,
        isCandidateCurrent: () -> Boolean,
    ): InviteNotificationIdentityRefreshResult
}

/**
 * Corrects a posted invite card's sender name once that name resolves (#2412). It owns the record of posted
 * invites whose name may still change, and decides for each one whether to rewrite it now, wait for the app lock
 * to lift, or forget it because the card or its generation is gone. Each card gets at most one correction, which
 * shares the first post's late-correction permit.
 */
internal class InviteNameRefresh(
    private val host: InviteNameRefreshHost,
) {
    private val store = GroupInviteNotificationIdentityRefreshStore()

    /** Remembers a posted invite card, its displayed name and the generations and permit its post captured. */
    fun rememberPosted(
        identity: GroupInviteNotificationIdentity,
        displayedName: String?,
        postEpoch: Long,
        accountCacheEpoch: Long,
        engineMuted: Boolean,
        lateCorrectionPermit: NotificationLateCorrectionPermit,
    ) = store.rememberPosted(identity, displayedName, postEpoch, accountCacheEpoch, engineMuted, lateCorrectionPermit)

    /** Starts a correction for every posted invite from [senderAccountIdHex] whose shown name differs. */
    fun schedule(
        senderAccountIdHex: String,
        presentation: ProfilePresentation,
    ) {
        val candidates =
            store.refreshCandidates(
                senderAccountIdHex = senderAccountIdHex,
                resolvedName = presentation.displayName,
            )
        candidates.forEach(::launchRefresh)
    }

    /** Starts every correction the app lock deferred. */
    fun resumePending() {
        store
            .claimPendingRefreshes()
            .forEach(::launchRefresh)
    }

    /** Forgets every posted invite at an account-cache lifetime boundary. */
    fun clear() {
        store.clear()
    }

    /** Runs one invite-name correction under the original post generations and shared write permit. */
    private fun launchRefresh(initialCandidate: RefreshCandidate) {
        val update = initialCandidate.identity.asNotificationUpdate()
        host.launch {
            store.runClaimedRefresh(initialCandidate) {
                refresh(initialCandidate, update)
            }
        }
    }

    /** Applies stale, lock-deferred, single-writer, and active-card rules to one invite candidate. */
    private suspend fun refresh(
        candidate: RefreshCandidate,
        update: NotificationUpdateFfi,
    ) {
        when {
            !isCurrent(candidate, update) -> store.forget(candidate)

            host.screenLocked -> defer(candidate)

            !host.isEnrichmentAllowed(
                update,
                candidate.postEpoch,
                candidate.accountCacheEpoch,
                candidate.engineMuted,
            ) -> store.forget(candidate)

            !candidate.lateCorrectionPermit.acquire() -> store.forget(candidate)

            else -> postCorrection(candidate, update)
        }
    }

    /** Requires both captured generations and the exact active invite card. */
    private fun isCurrent(
        candidate: RefreshCandidate,
        update: NotificationUpdateFfi,
    ): Boolean =
        store.isCurrent(candidate) &&
            host.isPostCurrent(update, candidate.postEpoch, candidate.accountCacheEpoch, candidate.engineMuted) &&
            host.isInviteCardActive(update)

    /** Releases a locked candidate and closes the unlock/reclaim race. */
    private fun defer(candidate: RefreshCandidate) {
        store.release(candidate)
        if (!host.screenLocked) resumePending()
    }

    /** Consumes or restores the shared write permit according to the platform result. */
    private suspend fun postCorrection(
        candidate: RefreshCandidate,
        update: NotificationUpdateFfi,
    ) {
        var correctionPosted = false
        try {
            if (!isCurrent(candidate, update)) {
                store.forget(candidate)
                return
            }
            val result =
                host
                    .rewriteInviteCard(
                        update = update,
                        resolvedProfileName = candidate.resolvedName,
                        postEpoch = candidate.postEpoch,
                        accountCacheEpoch = candidate.accountCacheEpoch,
                        engineMuted = candidate.engineMuted,
                        isCandidateCurrent = { store.isCurrent(candidate) },
                    ).also { correctionPosted = it.posted }
            when {
                result.posted -> store.forget(candidate)
                !host.isInviteCardActive(update) -> store.forget(candidate)
                else -> store.release(candidate)
            }
        } finally {
            candidate.lateCorrectionPermit.complete(correctionPosted)
        }
    }
}

/** Starts invite-name corrections for [senderAccountIdHex]'s newly resolved [presentation]. */
internal fun WhiteNoiseAppState.scheduleInviteNotificationIdentityRefresh(
    senderAccountIdHex: String,
    presentation: ProfilePresentation,
) {
    inviteNameRefresh.schedule(senderAccountIdHex, presentation)
}

/** Starts the invite-name corrections the app lock deferred. */
internal fun WhiteNoiseAppState.resumePendingInviteNotificationIdentityRefreshes() {
    inviteNameRefresh.resumePending()
}

/** The invite-name refresh, writing through this app state's presenter and post fences. */
internal fun WhiteNoiseAppState.newInviteNameRefresh(): InviteNameRefresh =
    InviteNameRefresh(
        object : InviteNameRefreshHost {
            override val screenLocked get() = appLock.screenVisible

            override fun launch(block: suspend () -> Unit) {
                profileScope.launch { block() }
            }

            override fun isPostCurrent(
                update: NotificationUpdateFfi,
                postEpoch: Long,
                accountCacheEpoch: Long,
                engineMuted: Boolean,
            ) = isNotificationGenerationPostAllowed(
                update = update,
                postEpoch = postEpoch,
                accountCacheEpoch = accountCacheEpoch,
                engineMuted = engineMuted,
                requireUnlocked = false,
            )

            override fun isEnrichmentAllowed(
                update: NotificationUpdateFfi,
                postEpoch: Long,
                accountCacheEpoch: Long,
                engineMuted: Boolean,
            ) = isNotificationEnrichmentAllowed(update, postEpoch, accountCacheEpoch, engineMuted)

            @Suppress("MaxLineLength")
            override fun isInviteCardActive(update: NotificationUpdateFfi) = localNotificationPresenter.isGroupInviteNotificationActive(update)

            override suspend fun rewriteInviteCard(
                update: NotificationUpdateFfi,
                resolvedProfileName: String?,
                postEpoch: Long,
                accountCacheEpoch: Long,
                engineMuted: Boolean,
                isCandidateCurrent: () -> Boolean,
            ) = refreshActiveInviteNotificationIdentity(
                update,
                resolvedProfileName,
                postEpoch,
                accountCacheEpoch,
                engineMuted,
                isCandidateCurrent,
            )
        },
    )

/** Re-renders an active invite only if its captured account and notification generation remain current. */
private suspend fun WhiteNoiseAppState.refreshActiveInviteNotificationIdentity(
    update: NotificationUpdateFfi,
    resolvedProfileName: String?,
    postEpoch: Long,
    accountCacheEpoch: Long,
    engineMuted: Boolean,
    isCandidateCurrent: () -> Boolean,
): InviteNotificationIdentityRefreshResult {
    val skipEnrichmentForLock = appLock.screenVisible
    val resolvedName =
        if (skipEnrichmentForLock) {
            null
        } else {
            notificationContentResolution.identity.senderName(update)
                ?: resolvedProfileName
                ?: notificationDisplayNameHint(update.sender.displayName)
        }
    // A lock can arrive during the suspending lookup above. Re-check after
    // enrichment so the silent update cannot reveal identity behind the lock.
    val redactContent = skipEnrichmentForLock || appLock.screenVisible
    val displayedName = resolvedName.takeUnless { redactContent }
    val posted =
        localNotificationPresenter.show(
            update = update,
            senderNameOverride = displayedName,
            recipientAccountSubtext =
                if (redactContent) {
                    null
                } else {
                    notificationContentResolution.firstPost.recipientAccountSubtext(
                        update,
                        localOnly = false,
                    )
                },
            redactContent = redactContent,
            directShareEligible = !redactContent && update.accountRef == activeAccountRef,
            silentUpdate = true,
            shortNpub = ::shortNpub,
            isPostStillAllowed = {
                isCandidateCurrent() &&
                    isNotificationEnrichmentAllowed(
                        update,
                        postEpoch,
                        accountCacheEpoch,
                        engineMuted,
                    )
            },
        )
    return InviteNotificationIdentityRefreshResult(
        posted = posted,
        displayedName = displayedName,
        contentRedacted = redactContent,
    )
}
