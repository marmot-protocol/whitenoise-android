package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.snapshotFlow
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationFailure
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.state.ChatCreateOpenTiming
import dev.ipf.whitenoise.android.state.MarmotTraceSection
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.marmotIo
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll

/** Identifies one short-lived recipient preparation within its screen owner. */
internal data class NewMessageRecipientPreparationKey(
    val accountRef: String,
    val runtimeGeneration: Int,
    val query: String,
    val targetReference: String,
    val chatRevision: Long = 0L,
    val recipientId: String = targetReference,
) {
    /** A display-reference update or chat revision keeps the same speculative recipient. */
    fun sameRecipient(other: NewMessageRecipientPreparationKey): Boolean =
        accountRef == other.accountRef &&
            runtimeGeneration == other.runtimeGeneration &&
            query == other.query &&
            recipientId == other.recipientId
}

/** Records an ended preparation once, even when both operations share its attempt. */
internal class RecipientPreparationOwner(
    val attempt: DmCreationAttempt?,
) {
    private var replacementRecorded = false

    /** Attributes the replacement to the attempt that started the unfinished operation. */
    fun recordReplacement() {
        if (replacementRecorded) return
        replacementRecorded = true
        attempt?.record(DmCreationPhase.OWNER, DmCreationOutcome.REPLACED, DmCreationFailure.OWNER_REPLACED)
    }
}

/** Carries the speculative operation and its original diagnostic owner across lookup refreshes. */
internal class RecipientPrewarm(
    val result: Deferred<Result<Unit>>,
    val owner: RecipientPreparationOwner,
)

/**
 * In-flight native work for one resolved New Message recipient. Results live only as long as the
 * screen and are never an Android-owned protocol cache.
 */
internal class NewMessageRecipientPreparation internal constructor(
    val key: NewMessageRecipientPreparationKey,
    private val prewarm: RecipientPrewarm,
    private val lookup: Deferred<Result<NewMessageDirectChatResolution>>,
    private val lookupOwner: RecipientPreparationOwner,
) {
    /** An uncertain lookup fails closed so tapping cannot create a duplicate DM. */
    suspend fun directChatResolution(): NewMessageDirectChatResolution =
        lookup.await().getOrElse { NewMessageDirectChatResolution(item = null, createRequired = false) }

    /** Waits for both independent native boundaries without altering their typed results. */
    suspend fun awaitCompletion() {
        joinAll(prewarm.result, lookup)
    }

    /** Reuses speculative work for this recipient when only the lookup key changes. */
    fun prewarmFor(key: NewMessageRecipientPreparationKey) = if (this.key.sameRecipient(key)) prewarm else null

    /**
     * Replaced work includes children cancelled by the old Compose effect before the next effect starts.
     * Normally completed children stay non-cancelled when disposed, so navigation does not invent replacement.
     */
    fun cancel(retainPrewarm: Boolean = false) {
        if (!retainPrewarm) {
            if (prewarm.result.isActive || prewarm.result.isCancelled) prewarm.owner.recordReplacement()
            prewarm.result.cancel()
            if (lookup.isActive || lookup.isCancelled) lookupOwner.recordReplacement()
        }
        lookup.cancel()
    }
}

/** Only a definitive preparation can replace an authoritative tap-time lookup. */
internal suspend fun preparedLookupOrFresh(
    preparation: NewMessageRecipientPreparation?,
    revisionMatches: () -> Boolean = { true },
    fresh: suspend () -> NewMessageDirectChatResolution,
): NewMessageDirectChatResolution {
    val resolved =
        try {
            preparation?.directChatResolution()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    return resolved?.takeIf { revisionMatches() && (it.item != null || it.createRequired) } ?: fresh()
}

/** Keeps one preparation with speculative work owned by its resolved query. */
internal class NewMessageRecipientPreparationCoordinator(
    private val prewarmScope: CoroutineScope,
) {
    private var current: NewMessageRecipientPreparation? = null

    /** [prewarmScope] covers the resolved query while [scope] may end on each chat-list revision. */
    fun prepare(
        scope: CoroutineScope,
        key: NewMessageRecipientPreparationKey,
        prewarm: suspend () -> Unit,
        lookup: suspend () -> NewMessageDirectChatResolution,
        markStage: (String) -> Unit = {},
        diagnosticAttempt: DmCreationAttempt? = null,
    ): NewMessageRecipientPreparation {
        current?.takeIf { it.key == key }?.let { return it }
        val retainedPrewarm = current?.prewarmFor(key)
        current?.cancel(retainPrewarm = retainedPrewarm != null)
        val owner = RecipientPreparationOwner(diagnosticAttempt)
        val prewarmResult = retainedPrewarm ?: startPrewarm(prewarm, markStage, owner)
        val lookupResult =
            scope.async {
                diagnosticAttempt?.record(DmCreationPhase.EXISTING_LOOKUP, DmCreationOutcome.START)
                markStage(ChatCreateOpenTiming.STAGE_EXISTING_DM_LOOKUP_START)
                diagnosticBoundary(diagnosticAttempt, DmCreationPhase.EXISTING_LOOKUP) { lookup() }.also {
                    if (it.isSuccess) {
                        val resolution = it.getOrThrow()
                        diagnosticAttempt?.lookupFinished(resolution.item != null || resolution.createRequired)
                    } else {
                        diagnosticAttempt?.failed(DmCreationPhase.EXISTING_LOOKUP, requireNotNull(it.exceptionOrNull()))
                    }
                    markStage(
                        if (it.isSuccess) {
                            ChatCreateOpenTiming.STAGE_EXISTING_DM_LOOKUP_RETURN
                        } else {
                            ChatCreateOpenTiming.STAGE_EXISTING_DM_LOOKUP_FAILED
                        },
                    )
                }
            }
        return NewMessageRecipientPreparation(key, prewarmResult, lookupResult, owner).also { current = it }
    }

    /** Returns only the preparation owned by this exact account, query, retry and chat revision. */
    fun current(key: NewMessageRecipientPreparationKey): NewMessageRecipientPreparation? {
        val matching = current?.takeIf { it.key == key }
        return matching
    }

    /** Cancels unfinished screen work; disposing a completed preparation produces no replacement record. */
    fun clear() {
        current?.cancel()
        current = null
    }

    /** Starts speculative work once and attaches its original owner to the result. */
    private fun startPrewarm(
        prewarm: suspend () -> Unit,
        markStage: (String) -> Unit,
        owner: RecipientPreparationOwner,
    ): RecipientPrewarm {
        val attempt = owner.attempt
        val result =
            prewarmScope.async {
                attempt?.record(DmCreationPhase.PREWARM, DmCreationOutcome.START)
                markStage(ChatCreateOpenTiming.STAGE_KEY_PACKAGE_PREWARM_START)
                diagnosticBoundary(attempt, DmCreationPhase.PREWARM) { prewarm() }.also {
                    if (it.isSuccess) {
                        attempt?.record(DmCreationPhase.PREWARM, DmCreationOutcome.SUCCESS)
                    } else {
                        attempt?.failed(DmCreationPhase.PREWARM, requireNotNull(it.exceptionOrNull()))
                    }
                    markStage(
                        if (it.isSuccess) {
                            ChatCreateOpenTiming.STAGE_KEY_PACKAGE_PREWARM_RETURN
                        } else {
                            ChatCreateOpenTiming.STAGE_KEY_PACKAGE_PREWARM_FAILED
                        },
                    )
                }
            }
        return RecipientPrewarm(result, owner)
    }
}

/** Waits for the owned query when an edit reaches the field before Compose replaces the picker effect. */
internal suspend fun WhiteNoiseAppState.prewarmNewMessageRecipient(
    accountRef: String,
    targetReference: String,
    session: NewMessageSession,
    queryMatches: () -> Boolean,
) {
    while (true) {
        try {
            session.currentValue {
                marmotIo(
                    MarmotTraceSection.PREWARM_KEY_PACKAGES,
                    beforeTrace = {
                        session.ensureCurrent()
                        if (!queryMatches()) throw RecipientQueryChangedBeforeDispatch()
                    },
                ) {
                    prewarmGroupMemberKeyPackages(accountRef, listOf(targetReference))
                }
            }
            return
        } catch (_: RecipientQueryChangedBeforeDispatch) {
            snapshotFlow(queryMatches).first { it }
        }
    }
}

private class RecipientQueryChangedBeforeDispatch : CancellationException()

/** Captures cancellation before the cancellable-result helper rethrows it unchanged. */
private suspend fun <T> diagnosticBoundary(
    attempt: DmCreationAttempt?,
    phase: DmCreationPhase,
    block: suspend () -> T,
): Result<T> =
    try {
        runCatchingCancellable { block() }
    } catch (cancelled: CancellationException) {
        attempt?.failed(phase, cancelled)
        throw cancelled
    }
