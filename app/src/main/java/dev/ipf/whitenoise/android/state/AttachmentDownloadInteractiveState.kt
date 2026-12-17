package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences

/**
 * In-process monotonic generation per attachment token, guarded by [AttachmentDownloadIntentStore.LOCK].
 *
 * Distinguishes a run that started before a cancel/re-arm cycle from a newer interactive request so a
 * finishing stale run can never clear a newer tap's intent or consume its retry budget.
 */
private val interactiveGenerations = mutableMapOf<String, Long>()
private var nextInteractiveGeneration = 0L

/** Advances and stores the in-process interactive generation for [token]. Caller holds the store lock. */
private fun bumpGenerationLocked(token: String): Long {
    nextInteractiveGeneration += 1L
    interactiveGenerations[token] = nextInteractiveGeneration
    return nextInteractiveGeneration
}

/** Returns the current generation for [token], initializing one after process restart. Caller holds the lock. */
private fun generationLocked(token: String): Long = interactiveGenerations[token] ?: bumpGenerationLocked(token)

/**
 * Sets or clears interactive intent for [request] under the store lock and advances its interactive
 * generation on state transitions so in-flight runs detect revocation or replacement atomically.
 */
internal fun AttachmentDownloadIntentStore.setInteractiveState(
    request: AttachmentTransferRequest,
    interactive: Boolean,
) {
    synchronized(AttachmentDownloadIntentStore.LOCK) {
        val token = requestToken(request)
        val wasInteractive = token in readSet(AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES)
        val editor = preferences.edit()
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES, request, interactive)
        editor.apply()
        if (interactive != wasInteractive || !interactive) {
            bumpGenerationLocked(token)
        }
    }
}

/**
 * Atomically arms explicit interactive intent for [request] and clears automatic cancellation suppression.
 *
 * Transitioning from non-interactive to interactive restores the transient retry budget and opens a fresh
 * interactive generation. Duplicate taps while interactive intent is already active preserve any spent
 * retry mark and keep the current generation so repeated taps cannot create unbounded retries.
 */
internal fun AttachmentDownloadIntentStore.armInteractive(request: AttachmentTransferRequest): Long =
    synchronized(AttachmentDownloadIntentStore.LOCK) {
        val token = requestToken(request)
        val wasInteractive = token in readSet(AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES)
        val editor = preferences.edit()
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.CANCELLED, request, add = false)
        if (!wasInteractive) {
            stageOwnedLocked(editor, AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES, request, add = true)
            stageOwnedLocked(editor, AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT, request, add = false)
            editor.apply()
            bumpGenerationLocked(token)
        } else {
            editor.apply()
            generationLocked(token)
        }
    }

/**
 * Atomically revokes a user-cancelled transfer: suppresses automatic restart, clears interactive intent,
 * resets the transient retry mark, and invalidates any in-flight interactive generation.
 */
internal fun AttachmentDownloadIntentStore.revokeTransfer(request: AttachmentTransferRequest) {
    synchronized(AttachmentDownloadIntentStore.LOCK) {
        val token = requestToken(request)
        val editor = preferences.edit()
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.CANCELLED, request, add = true)
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES, request, add = false)
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT, request, add = false)
        editor.apply()
        bumpGenerationLocked(token)
    }
}

/**
 * Captures the live interactive generation for [request] when a user-initiated job starts, or returns null
 * if interactive intent was already cleared before the download began.
 */
internal fun AttachmentDownloadIntentStore.captureInteractiveGeneration(request: AttachmentTransferRequest): Long? =
    synchronized(AttachmentDownloadIntentStore.LOCK) {
        val token = requestToken(request)
        if (token !in readSet(AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES)) {
            null
        } else {
            generationLocked(token)
        }
    }

/**
 * Atomically decides whether a finished user-initiated run reschedules and commits durable intent and retry
 * state under [AttachmentDownloadIntentStore.LOCK], preventing races with concurrent cancellation or re-arming.
 */
internal fun AttachmentDownloadIntentStore.settleUserInitiatedRun(
    request: AttachmentTransferRequest,
    startedGeneration: Long?,
    outcome: UserInitiatedDownloadOutcome,
): UserInitiatedSettlement =
    synchronized(AttachmentDownloadIntentStore.LOCK) {
        val token = requestToken(request)
        val interactiveNow = token in readSet(AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES)
        val currentGeneration = interactiveGenerations[token]
        val matchesStarted = interactiveNow && startedGeneration != null && currentGeneration == startedGeneration
        when {
            !matchesStarted && interactiveNow ->
                UserInitiatedSettlement(wantsReschedule = true, ledgerOutcome = AttachmentTransferOutcome.Retrying)
            !matchesStarted -> settleRevokedRunLocked(request, outcome)
            outcome is UserInitiatedDownloadOutcome.Failure -> settleFailureRunLocked(request, token, outcome.failure)
            else -> settleTerminalRunLocked(request, token, outcome)
        }
    }

/** Settles a run whose interactive intent was already revoked before completion without spending retry state. */
private fun AttachmentDownloadIntentStore.settleRevokedRunLocked(
    request: AttachmentTransferRequest,
    outcome: UserInitiatedDownloadOutcome,
): UserInitiatedSettlement {
    if (outcome == UserInitiatedDownloadOutcome.Skipped &&
        requestToken(request) in readSet(AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT)
    ) {
        val editor = preferences.edit()
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT, request, add = false)
        editor.apply()
    }
    val ledgerOutcome =
        if (outcome == UserInitiatedDownloadOutcome.Completed || outcome == UserInitiatedDownloadOutcome.Skipped) {
            AttachmentTransferOutcome.Completed
        } else {
            AttachmentTransferOutcome.Failed
        }
    return UserInitiatedSettlement(wantsReschedule = false, ledgerOutcome = ledgerOutcome)
}

/** Settles a live run that threw [failure], spending one transient retry if eligible or failing terminally. */
private fun AttachmentDownloadIntentStore.settleFailureRunLocked(
    request: AttachmentTransferRequest,
    token: String,
    failure: Throwable,
): UserInitiatedSettlement {
    val spent = token in readSet(AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT)
    val editor = preferences.edit()
    return if (shouldRetryAttachmentDownloadWork(transientRetrySpent = spent, failure = failure)) {
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT, request, add = true)
        editor.apply()
        UserInitiatedSettlement(wantsReschedule = true, ledgerOutcome = AttachmentTransferOutcome.Retrying)
    } else {
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES, request, add = false)
        stageOwnedLocked(editor, AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT, request, add = false)
        editor.apply()
        bumpGenerationLocked(token)
        UserInitiatedSettlement(wantsReschedule = false, ledgerOutcome = AttachmentTransferOutcome.Failed)
    }
}

/** Settles a live run that completed or ended without retention or after shared-fetch cancellation. */
private fun AttachmentDownloadIntentStore.settleTerminalRunLocked(
    request: AttachmentTransferRequest,
    token: String,
    outcome: UserInitiatedDownloadOutcome,
): UserInitiatedSettlement {
    val editor = preferences.edit()
    stageOwnedLocked(editor, AttachmentDownloadIntentStore.INTERACTIVE_IDENTITIES, request, add = false)
    stageOwnedLocked(editor, AttachmentDownloadIntentStore.TRANSIENT_RETRY_SPENT, request, add = false)
    editor.apply()
    bumpGenerationLocked(token)
    val ledgerOutcome =
        if (outcome == UserInitiatedDownloadOutcome.Completed) {
            AttachmentTransferOutcome.Completed
        } else {
            AttachmentTransferOutcome.Failed
        }
    return UserInitiatedSettlement(wantsReschedule = false, ledgerOutcome = ledgerOutcome)
}

/** Stages adding or removing [request] in [marks] and its account ownership index on [editor]. Caller holds lock. */
private fun AttachmentDownloadIntentStore.stageOwnedLocked(
    editor: SharedPreferences.Editor,
    marks: String,
    request: AttachmentTransferRequest,
    add: Boolean,
) {
    val index = AttachmentDownloadIntentStore.OWNER_INDEXES.getValue(marks)
    val token = requestToken(request)
    val owner = accountToken(request.accountRef) + ":" + token
    val tokens = readSet(marks)
    val owners = readSet(index)
    val nextTokens = if (add) tokens + token else tokens - token
    val nextOwners = if (add) owners + owner else owners - owner
    editor.putStringSet(marks, nextTokens).putStringSet(index, nextOwners)
}
