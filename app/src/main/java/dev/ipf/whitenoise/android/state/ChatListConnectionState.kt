package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Immutable

internal enum class ChatListConnectionPhase(
    val canAcceptReadiness: Boolean,
) {
    Idle(false),
    Validating(true),
    Attempting(true),
    Ready(false),
}

/**
 * Active-account application connectivity owned by [ChatsController].
 *
 * This deliberately does not contain device-wide relay health. A local
 * subscription snapshot and a relay used by another account cannot prove that
 * this account's application path is ready.
 */
@Immutable
internal data class ChatListConnectionState(
    val accountRef: String? = null,
    val runtimeGeneration: Int = -1,
    val bindEpoch: Long = 0L,
    val sessionAttemptId: Long = 0L,
    val evidenceEpoch: Long = 0L,
    val phase: ChatListConnectionPhase = ChatListConnectionPhase.Idle,
    val catchUpBackoffPending: Boolean = false,
)

internal data class ChatListConnectionEvidenceToken(
    val accountRef: String,
    val runtimeGeneration: Int,
    val bindEpoch: Long,
    val sessionAttemptId: Long,
    val evidenceEpoch: Long,
)

internal data class ChatListConnectionSessionIdentity(
    val accountRef: String,
    val runtimeGeneration: Int,
    val bindEpoch: Long,
    val sessionAttemptId: Long,
)

internal fun ChatListConnectionState.beginSessionAttempt(
    accountRef: String,
    runtimeGeneration: Int,
    bindEpoch: Long,
): ChatListConnectionState =
    ChatListConnectionState(
        accountRef = accountRef,
        runtimeGeneration = runtimeGeneration,
        bindEpoch = bindEpoch,
        sessionAttemptId = sessionAttemptId + 1L,
        evidenceEpoch = evidenceEpoch + 1L,
        phase = ChatListConnectionPhase.Attempting,
    )

internal fun ChatListConnectionState.beginSubscriptionValidation(
    accountRef: String,
    runtimeGeneration: Int,
    bindEpoch: Long,
): ChatListConnectionState =
    ChatListConnectionState(
        accountRef = accountRef,
        runtimeGeneration = runtimeGeneration,
        bindEpoch = bindEpoch,
        sessionAttemptId = sessionAttemptId + 1L,
        evidenceEpoch = evidenceEpoch + 1L,
        phase = ChatListConnectionPhase.Validating,
    )

internal fun ChatListConnectionState.beginReadinessRefresh(presentAttempt: Boolean): ChatListConnectionState =
    copy(
        evidenceEpoch = evidenceEpoch + 1L,
        phase =
            if (presentAttempt) {
                ChatListConnectionPhase.Attempting
            } else {
                ChatListConnectionPhase.Validating
            },
        catchUpBackoffPending = false,
    )

internal fun ChatListConnectionState.invalidateReadiness(): ChatListConnectionState =
    copy(
        evidenceEpoch = evidenceEpoch + 1L,
        phase = ChatListConnectionPhase.Idle,
        catchUpBackoffPending = false,
    )

internal fun ChatListConnectionState.evidenceTokenOrNull(): ChatListConnectionEvidenceToken? {
    val currentAccountRef = accountRef ?: return null
    return ChatListConnectionEvidenceToken(
        accountRef = currentAccountRef,
        runtimeGeneration = runtimeGeneration,
        bindEpoch = bindEpoch,
        sessionAttemptId = sessionAttemptId,
        evidenceEpoch = evidenceEpoch,
    )
}

internal fun ChatListConnectionState.readyFromCatchUp(token: ChatListConnectionEvidenceToken): ChatListConnectionState =
    if (matches(token) && phase.canAcceptReadiness) {
        copy(phase = ChatListConnectionPhase.Ready, catchUpBackoffPending = false)
    } else {
        this
    }

/** Applies only executed catch-up outcomes; coalesced requests leave readiness unchanged. */
internal fun ChatListConnectionState.applyCatchUpResult(
    token: ChatListConnectionEvidenceToken,
    result: AccountCatchUpResult,
): ChatListConnectionState =
    when (result.outcome) {
        AccountCatchUpOutcome.Succeeded -> readyFromCatchUp(token)
        AccountCatchUpOutcome.Failed -> {
            if (matches(token) && phase.canAcceptReadiness) invalidateReadiness() else this
        }
        AccountCatchUpOutcome.Superseded -> this
    }

internal fun ChatListConnectionState.finishSessionAttempt(
    accountRef: String,
    runtimeGeneration: Int,
    bindEpoch: Long,
    sessionAttemptId: Long,
): ChatListConnectionState {
    val expected = ChatListConnectionSessionIdentity(accountRef, runtimeGeneration, bindEpoch, sessionAttemptId)
    return if (sessionIdentityOrNull() == expected) {
        copy(
            sessionAttemptId = this.sessionAttemptId + 1L,
            evidenceEpoch = evidenceEpoch + 1L,
            phase = ChatListConnectionPhase.Idle,
            catchUpBackoffPending = false,
        )
    } else {
        this
    }
}

internal fun ChatListConnectionState.matches(token: ChatListConnectionEvidenceToken): Boolean =
    accountRef == token.accountRef &&
        runtimeGeneration == token.runtimeGeneration &&
        bindEpoch == token.bindEpoch &&
        sessionAttemptId == token.sessionAttemptId &&
        evidenceEpoch == token.evidenceEpoch

internal fun ChatListConnectionState.sessionIdentityOrNull(): ChatListConnectionSessionIdentity? =
    accountRef?.let { ChatListConnectionSessionIdentity(it, runtimeGeneration, bindEpoch, sessionAttemptId) }

/**
 * How long one reconnect attempt may show "Catching up…" before the list shows Connected anyway. MDK can keep a route
 * catching up for a long time, and a healthy list must never look stuck (#4753).
 */
internal const val CHAT_LIST_CATCHING_UP_CAP_MS = 30_000L

/** Bounded retry delays when a catch-up fails while relays are connected and recovery is open. */
internal val CONNECTED_CATCH_UP_RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 10_000L, 30_000L)

/** The account and runtime whose reconnect has not yet seen message recovery settle. */
internal data class ChatListPendingRecovery(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val sawDisconnectedBanner: Boolean = true,
) {
    /** True when this pending recovery belongs to [accountRef] and [runtimeGeneration]. */
    fun matches(
        accountRef: String?,
        runtimeGeneration: Int,
    ): Boolean = this.accountRef == accountRef && this.runtimeGeneration == runtimeGeneration
}

/**
 * Limits automatic full account catch-up to the initial local projection of one chat-list bind.
 *
 * Local subscription streams can end and reopen without indicating that the network session has
 * changed. Those stream retries must not amplify into repeated full account synchronization.
 */
internal class ChatListCatchUpGate {
    private var claimed = false

    /** Claims the bind's single automatic full account catch-up. */
    fun claimInitial(): Boolean = (!claimed).also { if (it) claimed = true }
}
