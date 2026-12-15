package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.notifications.NotificationPreviewMode
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.redactActiveNotificationPreviews
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** Immutable identity of the invitation generation rendered by a Join action. */
internal data class InviteAcceptanceGeneration(
    val groupIdHex: String,
    val welcomeMessageIdHex: String?,
)

/** How one native decline attempt ended. */
internal enum class InviteDeclineOutcome {
    /** MDK declined the invitation. */
    DECLINED,

    /** The invitation changed or was settled before the decline could run. */
    STALE,

    /** MDK refused because the invitee is an admin, and the user has not agreed to step down. */
    NEEDS_STEP_DOWN_CONSENT,
}

/** Captured account and invitation revision required to settle one native Join attempt. */
internal data class InviteAcceptanceAttempt(
    val account: String,
    val generation: InviteAcceptanceGeneration,
    val inviteRevision: Long,
)

/** Captures the exact group and Welcome generation represented by [group]. */
internal fun inviteGeneration(group: AppGroupRecordFfi): InviteAcceptanceGeneration =
    InviteAcceptanceGeneration(
        groupIdHex = group.groupIdHex,
        welcomeMessageIdHex = group.viaWelcomeMessageIdHex,
    )

/**
 * Accept only the still-pending generation that produced the clicked Join
 * action. A queued click from an older composition must not act on a later
 * re-invite for the same group.
 */
internal fun canAcceptRenderedInvite(
    group: AppGroupRecordFfi,
    rendered: InviteAcceptanceGeneration,
): Boolean =
    group.pendingConfirmation &&
        group.selfMembership == SelfMembershipFfi.MEMBER &&
        inviteGeneration(group) == rendered

/**
 * A successful native result belongs to [generation] only when it confirms
 * that exact Welcome. This prevents a late result from replacing a newer
 * authoritative generation with an accepted projection for the old one.
 */
internal fun acceptedInviteMatchesGeneration(
    accepted: AppGroupRecordFfi,
    generation: InviteAcceptanceGeneration,
): Boolean =
    !accepted.pendingConfirmation &&
        accepted.selfMembership == SelfMembershipFfi.MEMBER &&
        inviteGeneration(accepted) == generation

/** Immediate invite-bar projection while the local MDK confirmation is pending. */
internal fun optimisticAcceptedInvite(group: AppGroupRecordFfi): AppGroupRecordFfi =
    group.copy(
        archived = false,
        pendingConfirmation = false,
    )

/** Roll back only if no newer authoritative group projection replaced our optimistic value. */
internal fun rollbackOptimisticAcceptedInvite(
    current: AppGroupRecordFfi,
    optimistic: AppGroupRecordFfi,
    previous: AppGroupRecordFfi,
): AppGroupRecordFfi = if (current == optimistic) previous else current

/** Whether a canonical pending Welcome is a distinct generation that can re-add a terminal member. */
internal fun isDistinctWelcomeReinvite(
    previous: AppGroupRecordFfi,
    update: AppGroupRecordFfi,
): Boolean {
    val previousWelcome = previous.viaWelcomeMessageIdHex
    val updatedWelcome = update.viaWelcomeMessageIdHex
    return previous.selfMembership.isNonMember() &&
        update.selfMembership == SelfMembershipFfi.MEMBER &&
        update.pendingConfirmation &&
        !previousWelcome.isNullOrBlank() &&
        !updatedWelcome.isNullOrBlank() &&
        updatedWelcome != previousWelcome
}

/**
 * Reconcile independently delivered group snapshots without allowing a known
 * terminal membership to regress to MEMBER. The sole exception is a distinct,
 * nonblank canonical Welcome generation: pinned MDK treats that as a genuine
 * re-invite, whereas replaying the same or an absent Welcome is stale (#1248).
 */
internal fun reconcileTerminalSelfMembership(
    update: AppGroupRecordFfi,
    previous: AppGroupRecordFfi,
): AppGroupRecordFfi {
    val allowsReinvite = isDistinctWelcomeReinvite(previous, update)
    val selfMembership =
        update.selfMembership.takeIf { it.isNonMember() }
            ?: previous.selfMembership.takeIf { it.isNonMember() && !allowsReinvite }
            ?: update.selfMembership
    return update.retainUpgrade(previous).copy(
        selfMembership = selfMembership,
        pendingConfirmation = update.pendingConfirmation && !selfMembership.isNonMember(),
    )
}

/**
 * Whether the engine refusal belongs to the unresolved generation. Same-
 * generation subscription replays stay retired while a distinct Welcome is
 * immediately allowed to surface as a new action.
 */
internal fun InviteAcceptanceGeneration.matches(group: AppGroupRecordFfi): Boolean = this == inviteGeneration(group)

/** Re-read roles after a committed legacy demotion without replaying its obsolete Welcome. */
internal suspend fun ConversationController.refreshReplacedInviteRoster(
    account: String,
    groupId: String,
) {
    val replacement = group
    if (!replacement.pendingConfirmation || !matchesConversation(account, groupId)) return
    val details = runCatchingCancellable { appState.marmotIo { groupDetails(account, groupId) } }.getOrNull() ?: return
    if (group === replacement &&
        mutationPresentation.ownsCurrentPresentation() &&
        canAcceptRenderedInvite(details.group, inviteGeneration(replacement))
    ) {
        applyMutationDetails(account, details)
    }
}

/** Retains one successful native creation until its policy is qualified and Android activation accepts it. */
internal class IdentityPolicyQualification {
    private val lock = Mutex()
    private var receipt: AccountSummaryFfi? = null

    /** Retries qualification for the same receipt; a policy failure can never trigger a second creation. */
    suspend fun createQualifyAndAccept(
        create: suspend () -> AccountSummaryFfi,
        qualify: suspend (AccountSummaryFfi) -> Unit,
        accept: suspend (AccountSummaryFfi) -> Unit,
    ): AccountSummaryFfi =
        lock.withLock {
            val account = receipt ?: create().also { receipt = it }
            qualify(account)
            accept(account)
            receipt = null
            account
        }
}

/**
 * Transfers the newest recovery generation from subscription publication to
 * the next chat-list projection without relying on dispatcher confinement.
 */
internal class RecoveryProjectionGenerationHandoff {
    private val pendingGeneration = AtomicLong(NO_RECOVERY_GENERATION)

    /** Retains the newest valid generation published by any subscription callback. */
    fun publish(generation: Long) {
        if (generation <= NO_RECOVERY_GENERATION) return
        pendingGeneration.accumulateAndGet(generation, ::maxOf)
    }

    /** Atomically consumes the pending generation, returning zero when none remains. */
    fun consume(): Long = pendingGeneration.getAndSet(NO_RECOVERY_GENERATION)

    /** Drops any pending generation when the owning chat-list controller is cleared. */
    fun clear() {
        pendingGeneration.set(NO_RECOVERY_GENERATION)
    }
}

private const val NO_RECOVERY_GENERATION = 0L

/**
 * When the default notification permission may be asked for (#4278): once a reply is expected, because the person
 * opened a conversation or shared an invite or their profile in this process, or on any process start after the one in
 * which this install first reached a ready account. Asking earlier would interrupt a new account before notifications
 * mean anything to it.
 */
internal class NotificationAskMoment(
    private val preferences: SharedPreferences,
) {
    private val readySeenBeforeThisProcess = preferences.getBoolean(FIRST_READY_SEEN_KEY, false)
    private var replyExpected by mutableStateOf(false)

    /** Whether this is a moment to ask; observable, so a waiting effect re-runs when a reply becomes expected. */
    val reached: Boolean
        get() = replyExpected || readySeenBeforeThisProcess

    fun noteReplyExpected() {
        replyExpected = true
    }

    /** Records that this install reached a ready account, so the next process start is a moment to ask. */
    fun noteReady() {
        if (preferences.getBoolean(FIRST_READY_SEEN_KEY, false)) return
        preferences.edit().putBoolean(FIRST_READY_SEEN_KEY, true).commit()
    }

    companion object {
        /** Device fixtures set this to start as a returning install, where the explanation opens at readiness. */
        const val FIRST_READY_SEEN_KEY = "notification_ask_first_ready_seen"
    }
}

/** Shared device settings state; account changes cannot replace a pending privacy transaction. */
internal class NotificationPreviewSettings private constructor(
    private val context: Context,
    private val scrub: suspend () -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var mode by mutableStateOf(NotificationPreviewPreferences.mode(context))
        private set
    var busy by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var requested = mode

    /** A failed change stays fail-closed in this process and keeps the same choice available for Retry. */
    suspend fun setMode(value: NotificationPreviewMode) {
        if (!busy) {
            requested = value
            update { NotificationPreviewPreferences.setMode(context, value, scrub) }
        }
    }

    suspend fun retry() = setMode(requested)

    /** Resume a saved restrictive choice after process death, before any account is configured. */
    suspend fun recover() {
        val saved = NotificationPreviewPreferences.mode(context)
        if (!busy && !saved.showsMessageText) {
            requested = saved
            update { NotificationPreviewPreferences.recover(context, scrub) }
        }
    }

    private suspend fun update(operation: suspend () -> Boolean) {
        busy = true
        try {
            withContext(NonCancellable) {
                val result = withContext(ioDispatcher) { operation() }
                mode = NotificationPreviewPreferences.mode(context)
                failed = !result
            }
        } finally {
            busy = false
        }
    }

    companion object {
        private val lock = Any()
        private var application: Context? = null
        private var shared: NotificationPreviewSettings? = null

        fun forContext(
            context: Context,
            scrub: (suspend () -> Boolean)? = null,
        ): NotificationPreviewSettings =
            synchronized(lock) {
                val app = context.applicationContext
                if (application !== app) {
                    application = app
                    shared = NotificationPreviewSettings(app, scrub ?: { redactActiveNotificationPreviews(app) })
                }
                checkNotNull(shared)
            }
    }
}
