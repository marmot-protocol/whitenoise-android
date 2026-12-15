package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import dev.ipf.marmotkit.AppQuarantinedGroupFfi
import dev.ipf.marmotkit.GroupEventKindFfi
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageTagFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A chat MDK quarantined because returning it to its latest state failed, which only a full restart can retry. */
internal data class RewindRestoreFailure(
    val accountRef: String,
    val groupIdHex: String,
)

/** The rewind-restore failure [event] reports, or null for any other event or quarantine reason. */
internal fun rewindRestoreFailure(event: MarmotEventFfi): RewindRestoreFailure? {
    val groupEvent = event as? MarmotEventFfi.GroupEvent
    val quarantined = groupEvent?.event as? GroupEventKindFfi.GroupHydrationQuarantined
    val restoreFailed = quarantined?.reason == AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED
    return if (groupEvent != null && restoreFailed) {
        RewindRestoreFailure(groupEvent.accountLabel, groupEvent.groupIdHex)
    } else {
        null
    }
}

/** The rewind-restore failures in [quarantined], MDK's quarantine list for [accountRef]. */
internal fun rewindRestoreFailures(
    accountRef: String,
    quarantined: List<AppQuarantinedGroupFfi>,
): List<RewindRestoreFailure> =
    quarantined
        .filter { it.reason == AppGroupHydrationQuarantineReasonFfi.REWIND_RESTORE_FAILED }
        .map { RewindRestoreFailure(accountRef, it.groupIdHex) }

/**
 * Reads every signed-in account's quarantined chats when the event stream opens, so a failure from account open or
 * from before a reconnect still reaches the user. A failed read for one account skips only that account.
 */
internal suspend fun WhiteNoiseAppState.rewindRestoreFailuresOnOpen(marmot: MarmotInterface) =
    accounts.filter { it.isSignedInSigningAccount() }.flatMap { account ->
        runCatchingCancellable { marmot.quarantinedGroups(account.label) }
            .getOrNull()
            ?.let { rewindRestoreFailures(account.label, it) }
            .orEmpty()
    }

/**
 * Tells the user that a chat could not return to its latest state and that restarting White Noise retries it, once
 * per account and chat in this process. The detail says how to restart on Android: a swipe away can leave the
 * background connection running, so it asks for a force stop or a phone restart. Any signed-in account's failure
 * shows, because one restart retries every account's chats. The record lives only in memory, so a failure that
 * returns after the restart shows again. Must run on the main thread.
 */
internal fun WhiteNoiseAppState.presentRewindRestoreFailure(failure: RewindRestoreFailure) {
    if (accounts.none { it.label == failure.accountRef && it.isSignedInSigningAccount() }) return
    // Keyed by account and chat, with the same bounded record the queued-refusal notices use.
    if (!runtimeMirrors.shownRewindRestoreFailures.firstShowing(failure.accountRef, failure.groupIdHex)) return
    presentText(
        AppText.Resource(R.string.notice_rewind_restore_title),
        AppText.Resource(R.string.quarantine_rewind_restore),
    )
}

/** On reconnect, show retained restore failures even if the event arrived between subscriptions. */
internal suspend fun WhiteNoiseAppState.presentRestoreFailuresAfterReconnect(marmot: MarmotInterface) =
    coroutineScope {
        rewindRestoreFailuresOnOpen(marmot).forEach { failure ->
            launch(Dispatchers.Main) { presentRewindRestoreFailure(failure) }
        }
    }

private val MessageIdPattern = Regex("[0-9a-fA-F]{64}")

/**
 * One group row's full inner-event tags. Conversation-window rows omit chat tags, and MarmotKit
 * exposes no read by id, so this steps to the row through its neighbours: group cursors are
 * indexed and exclude the cursor row itself. Null when the row is gone or not yet stored.
 */
internal fun MarmotInterface.timelineRowTags(
    account: String,
    groupIdHex: String,
    messageIdHex: String,
): List<MessageTagFfi>? {
    if (!MessageIdPattern.matches(messageIdHex)) {
        return null
    }

    /** The single row next to [cursor] in this group, or the newest row when [cursor] is null. */
    fun adjacent(cursor: TimelineCursor?): TimelineMessageRecordFfi? {
        val query =
            TimelineMessageQueryFfi.page(
                groupIdHex = groupIdHex,
                search = null,
                // Group cursors are ordered by message id; the timestamp only has to be present.
                before = 0uL.takeIf { cursor is TimelineCursor.Before },
                beforeMessageId = (cursor as? TimelineCursor.Before)?.messageIdHex,
                after = 0uL.takeIf { cursor is TimelineCursor.After },
                afterMessageId = (cursor as? TimelineCursor.After)?.messageIdHex,
                limit = 1u,
            )
        val rows = timelineMessages(account, query).messages
        return if (cursor is TimelineCursor.After) rows.firstOrNull() else rows.lastOrNull()
    }

    val row =
        try {
            val previous = adjacent(TimelineCursor.Before(messageIdHex))
            if (previous != null) {
                adjacent(TimelineCursor.After(previous.messageIdHex))
            } else {
                val next = adjacent(TimelineCursor.After(messageIdHex))
                adjacent(next?.let { TimelineCursor.Before(it.messageIdHex) })
            }
        } catch (_: MarmotKitException) {
            null
        }
    return row?.takeIf { it.messageIdHex.equals(messageIdHex, ignoreCase = true) }?.tags
}

private sealed interface TimelineCursor {
    val messageIdHex: String

    data class Before(
        override val messageIdHex: String,
    ) : TimelineCursor

    data class After(
        override val messageIdHex: String,
    ) : TimelineCursor
}

/**
 * Host-owned Low-data mode policy.
 *
 * Disabled by default so standard behavior is unchanged. When enabled from Settings -> Data Usage,
 * Low-data mode overlays a non-destructive bandwidth-saving ceiling without erasing the user's
 * saved auto-download matrix or media quality choice:
 * - Pauses automatic attachment, GIPHY, and public JPEG preview downloads (manual taps still work).
 * - Caps effective outgoing photo, voice-note, and camera-video quality to [MediaQuality.Low].
 * - Disables speculative background avatar pre-warming (visible avatars still load on demand).
 * - Defers automatic background Zapstore update checks (manual Check now still works).
 */
internal object BandwidthSaverPolicy {
    internal const val HOST_PREFERENCES_NAME = "whitenoise"
    internal const val LOW_DATA_MODE_KEY = "low_data_mode"

    /**
     * Reads whether Low-data mode is currently active, preferring the live initialized
     * [WhiteNoiseAppState] and falling back to persisted host preferences without cold-starting
     * the runtime (for background workers and camera capture).
     */
    fun isLowDataModeEnabled(context: Context): Boolean {
        val appContext = context.applicationContext
        val live = (appContext as? WhiteNoiseApplication)?.initializedAppState()?.lowDataMode
        if (live != null) return live
        return runCatching {
            appContext
                .getSharedPreferences(HOST_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .getBoolean(LOW_DATA_MODE_KEY, false)
        }.getOrDefault(false)
    }
}

/** Whether Low-data mode is currently enabled in host settings. */
internal val WhiteNoiseAppState.lowDataMode: Boolean
    get() = settings.lowDataMode

/** Returns the user's saved [MediaQuality] preference, unaffected by any Low-data mode ceiling. */
internal fun WhiteNoiseAppState.savedMediaQuality(): MediaQuality = settings.mediaQuality

/** Returns whether automatic attachment downloads are paused for [accountRef], including Low-data mode. */
internal fun WhiteNoiseAppState.isAutomaticDownloadPausedForAccount(accountRef: String): Boolean =
    settings.lowDataMode || attachmentDownloadIntents.isAutomaticPaused(accountRef)

/**
 * Toggles Low-data mode, refreshes native automatic-download permissions, and cancels queued
 * automatic attachment downloads across signed-in accounts when enabling.
 */
internal fun WhiteNoiseAppState.updateLowDataMode(enabled: Boolean) {
    if (settings.lowDataMode == enabled) return
    settings.updateLowDataMode(enabled)
    refreshNativeAttachmentPermissions()
    if (enabled) {
        val targets =
            buildSet {
                activeAccountRef?.let(::add)
                accounts.filterNot { it.signedOut }.mapTo(this) { it.label }
            }
        targets.forEach { accountRef ->
            downloads.attachmentDownloadGate.cancelQueuedAutomatic(accountRef)
        }
        if (targets.isNotEmpty()) {
            mutationsScope.launch {
                targets.forEach { accountRef ->
                    AttachmentDownloadWorker.cancelQueuedAutomatic(appContext, accountRef)
                }
            }
        }
    }
}

/** Deferred profile-avatar prewarm eligibility captured at queue time and rechecked when the URL lands. */
internal class PendingAvatarPreWarm(
    val accountRef: String?,
    val isEligible: () -> Boolean,
)

/** App-state inputs the profile presentation cache reads at call time. */
internal interface AppProfilePresentationHost {
    val accounts: List<AccountSummaryFfi>
    val activeAccountRef: String?
    val profileScope: CoroutineScope
    val profileCacheLifetime: StalenessGuard

    fun marmot(): MarmotInterface

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T

    suspend fun <T> marmotIo(
        traceSection: String,
        block: suspend MarmotInterface.() -> T,
    ): T

    fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt

    /** Whether speculative remote avatar prewarming for [accountIdHex] under [accountRef] is disallowed. */
    fun isProfileAvatarPreWarmBlocked(
        accountRef: String?,
        accountIdHex: String,
    ): Boolean = false

    /** A changed presentation refreshes notification identities and private contact overrides. */
    fun onProfilePresentationChanged(
        accountIdHex: String,
        presentation: ProfilePresentation,
    )
}

/** Wires [AppProfilePresentations] against [WhiteNoiseAppState]'s live caches, mirrors, and refresh hooks. */
internal fun WhiteNoiseAppState.newAppProfilePresentationHost(): AppProfilePresentationHost {
    val state = this
    return object : AppProfilePresentationHost {
        override val accounts: List<AccountSummaryFfi> get() = state.accounts
        override val activeAccountRef: String? get() = state.activeAccountRef
        override val profileScope: CoroutineScope get() = state.profileScope
        override val profileCacheLifetime: StalenessGuard get() = state.profileCacheLifetime

        override fun marmot(): MarmotInterface = state.marmot()

        override suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T = state.marmotIo(block)

        override suspend fun <T> marmotIo(
            traceSection: String,
            block: suspend MarmotInterface.() -> T,
        ): T = state.marmotIo(traceSection, block)

        override fun beginHostPerformance(op: HostPerformanceOperationFfi) = state.beginHostPerformance(op)

        override fun isProfileAvatarPreWarmBlocked(
            accountRef: String?,
            accountIdHex: String,
        ): Boolean = runtimeMirrors.blocks.isBlockedOrUnresolved(accountRef, accountIdHex)

        override fun onProfilePresentationChanged(
            accountIdHex: String,
            presentation: ProfilePresentation,
        ) {
            scheduleInviteNotificationIdentityRefresh(accountIdHex, presentation)
            refreshProfileNotificationChannelLabels(accountIdHex, presentation.displayName)
            val viewers =
                accounts.filter { !it.signedOut && contactPictureStore.hasChoice(it.label, accountIdHex) }
            viewers.forEach { account ->
                mutationsScope.launch {
                    contactDetails.refreshPrivateContactPresentation(account.label, accountIdHex)
                }
            }
        }
    }
}

/**
 * Starts profile-avatar pre-warming for [accountIdHex] in [domain], rechecking [isEligible] before any
 * immediate or deferred remote fetch so blocked senders and unaccepted invites never fetch remotely.
 */
internal fun WhiteNoiseAppState.preWarmProfileAvatar(
    accountIdHex: String,
    domain: MediaTrustDomain = AvatarImageLoader.publicProfiles(),
    isEligible: () -> Boolean = { true },
) = profiles.preWarmProfileAvatar(accountIdHex, domain, isEligible)

private const val LOG_ID_PREFIX_LENGTH = 8

/** Reconciles active notification sender lines after an account-scoped nickname change. */
internal class NotificationNicknameRefreshCoordinator
    @VisibleForTesting
    internal constructor(
        private val scope: CoroutineScope,
        private val resolveSenderName: suspend (String, String) -> String,
        private val refreshSenderName: suspend (String, String, String, () -> Boolean) -> Unit,
    ) {
        private val generationLock = Any()
        private val generations = mutableMapOf<NicknameRefreshKey, NicknameRefreshState>()

        /** Connects production identity resolution and serialized notification publication. */
        internal constructor(
            scope: CoroutineScope,
            identity: NotificationIdentityResolver,
            presenter: LocalNotificationPresenter,
        ) : this(
            scope = scope,
            resolveSenderName = { accountRef, accountIdHex ->
                identity.displayNameForAccount(
                    accountRef = accountRef,
                    accountIdHex = accountIdHex,
                    requestMissingProfile = false,
                )
            },
            refreshSenderName = { accountRef, accountIdHex, senderName, isCurrent ->
                presenter.refreshContactSenderName(accountRef, accountIdHex, senderName, isCurrent)
            },
        )

        /** Refreshes matching notification lines only while this remains the newest edit for the contact. */
        fun refresh(
            accountRef: String,
            accountIdHex: String,
        ) {
            val token = beginRefresh(accountRef, accountIdHex)
            scope.launch {
                try {
                    runCatchingCancellable {
                        val senderName = resolveSenderName(accountRef, accountIdHex)
                        refreshSenderName(accountRef, accountIdHex, senderName) { isCurrent(token) }
                    }.onFailure {
                        appStateDebug {
                            "notification nickname refresh failed account=${accountRef.take(LOG_ID_PREFIX_LENGTH)}"
                        }
                    }
                } finally {
                    finishRefresh(token)
                }
            }
        }

        /** Claims the next edit generation while retaining state until every overlapping refresh finishes. */
        private fun beginRefresh(
            accountRef: String,
            accountIdHex: String,
        ): NicknameRefreshToken =
            synchronized(generationLock) {
                val key = NicknameRefreshKey(accountRef, accountIdHex)
                val state = generations.getOrPut(key) { NicknameRefreshState() }
                state.generation += 1
                state.activeRefreshes += 1
                NicknameRefreshToken(key, state, state.generation)
            }

        /** Checks newest-edit ownership at the presenter's serialized card-write boundary. */
        private fun isCurrent(token: NicknameRefreshToken): Boolean =
            synchronized(generationLock) {
                generations[token.key] === token.state && token.state.generation == token.generation
            }

        /** Releases one refresh and removes its per-contact state after the final overlap completes. */
        private fun finishRefresh(token: NicknameRefreshToken) {
            synchronized(generationLock) {
                token.state.activeRefreshes -= 1
                if (token.state.activeRefreshes == 0) generations.remove(token.key, token.state)
            }
        }

        private data class NicknameRefreshKey(
            val accountRef: String,
            val accountIdHex: String,
        )

        private data class NicknameRefreshToken(
            val key: NicknameRefreshKey,
            val state: NicknameRefreshState,
            val generation: Long,
        )

        private data class NicknameRefreshState(
            var generation: Long = 0,
            var activeRefreshes: Int = 0,
        )
    }

/**
 * Real-time delays of the runtime event receipt loop and the card reconciliation it requests. Production never
 * changes them. A test that proves a reopen, retry or follow-up shortens them instead of waiting whole seconds.
 */
internal object NotificationReceiptLoopTiming {
    /** The first wait before a closed or failed event stream is opened again; it doubles up to a minute. */
    @Volatile
    @set:VisibleForTesting
    var streamRetryInitialBackoffMillis: Long = 1_000L

    /** The first wait before an unreadable reconciliation state is read again; it doubles per attempt. */
    @Volatile
    @set:VisibleForTesting
    var reconciliationRetryMillis: Long = 1_000L

    /** How long a read-state worker stays quiet before its final follow-up pass. */
    @Volatile
    @set:VisibleForTesting
    var readReconcileFollowUpMillis: Long = 1_000L
}
