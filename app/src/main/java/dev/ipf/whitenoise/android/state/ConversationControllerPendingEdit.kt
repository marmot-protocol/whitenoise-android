package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.util.UUID

/**
 * Publish a kind-1009 edit replacing the body of [targetMessageId] with
 * [content]. The runtime enforces the wire-level constraint that the
 * edit's signer matches the original; recipients re-enforce
 * through MDK’s accepted-edit projection. Trim is applied before send so a
 * trailing newline from the composer doesn't change the visible body.
 */
suspend fun ConversationController.editMessage(
    targetMessageId: String,
    content: String,
) {
    val account = conversationAccountRef ?: return
    if (!canSendWithSeededMembership) return
    val target = targetMessageId.takeIf { it.isNotBlank() } ?: return
    val trimmed = content.trim()
    if (trimmed.isEmpty()) return
    // Apply the new body locally before the publish round-trips so the
    // bubble flips to the edited text at once instead of showing the old
    // text until the kind-1009 echoes back (~1s). Capture the body shown
    // before this edit (a prior optimistic edit's pre-edit text takes
    // priority over the now-stale displayed text) so a failure reverts
    // verbatim. Pending drives a brief sending indicator on the bubble.
    val preEditText = optimisticEdits[target]?.preEditText ?: currentDisplayedText(target)
    val attempt = OptimisticEditAttempts.begin(this, target, trimmed, preEditText)
    publishTimelineFromIndexes()
    var publishDispatched = false
    runCatchingCancellable(
        onCancellation = {
            if (!publishDispatched) {
                val rollback = OptimisticEditAttempts.rollbackBeforeDispatch(this, attempt)
                if (rollback != null) {
                    publishTimelineFromIndexes()
                    if (rollback.restoredFinishedDurable) recoverPendingEditStatus(rollback.targetKey)
                }
            } else {
                OptimisticEditAttempts.markDispatchedCancelled(this, attempt)
            }
        },
    ) {
        appState.withGroupCommitLock(account, group.groupIdHex) {
            publishDispatched = true
            messageEditPublisher(account, group.groupIdHex, target, trimmed)
        }
    }.fold(
        onSuccess = {
            // Publish accepted: drop the Pending indicator but keep the text
            // overlay so the bubble doesn't flicker back to the old body in the
            // gap before the kind-1009 lands in the timeline. The overlay is
            // pruned once MDK reflects the same latest text.
            // Guarded by monotonic attemptId so equal-text concurrent edits cannot alias.
            val sentOverlay = attempt.overlay.copy(status = MessageStatus.Sent)
            OptimisticEditAttempts.settle(this, attempt, sentOverlay)
            val currentKey = optimisticEdits.entries.firstOrNull { it.value.attemptId == attempt.id }?.key
            if (currentKey != null) {
                optimisticEdits[currentKey] = sentOverlay
            }
            publishTimelineFromIndexes()
        },
        onFailure = { throwable ->
            // Revert the displayed body to the pre-edit text and flip the
            // bubble to Failed, lighting the same retry/discard affordance a
            // failed send shows. Guarded by monotonic attemptId so a newer
            // in-flight attempt's overlay is never clobbered.
            // MDK refuses an edit of a message this account cannot edit; retrying could never succeed, so the
            // original body returns instead of a Failed overlay with Retry.
            val notEditable = throwable is MarmotKitException.InvalidEditTarget
            val failedOverlay = if (notEditable) null else attempt.overlay.copy(status = MessageStatus.Failed)
            OptimisticEditAttempts.settle(this, attempt, failedOverlay)
            val currentKey = optimisticEdits.entries.firstOrNull { it.value.attemptId == attempt.id }?.key
            if (currentKey != null) {
                if (failedOverlay == null) {
                    optimisticEdits.remove(currentKey)
                } else {
                    optimisticEdits[currentKey] = failedOverlay
                }
            }
            publishTimelineFromIndexes()
            presentEditFailure(throwable, notEditable)
        },
    )
}

/** Shows the edit failure, naming a message that can no longer be edited. */
private fun ConversationController.presentEditFailure(
    throwable: Throwable,
    notEditable: Boolean,
) {
    val detail = if (notEditable) R.string.error_message_not_editable else R.string.error_try_again
    appState.presentFailure(R.string.toast_couldnt_edit_message, "MESSAGE_EDIT", throwable, AppText.Resource(detail))
}

/** Transfers the revision to MDK before dismissing the editor, with immutable tokens for safe retries. */
internal suspend fun ConversationController.admitPendingEdit(
    target: String,
    originalToken: String,
    text: String,
    retryIntent: DurablePendingEditIntent? = null,
    onAttemptStarted: () -> Unit = {},
): Boolean {
    val account = conversationAccountRef ?: return false
    val confirmedTarget = pendingMessageEditHandoff.confirmedTarget(pendingEditKey(target))
    val resolvedTarget =
        confirmedTarget?.takeIf {
            it in timelineRecords || "msg:$it" in optimisticMessages
        } ?: target
    val retained =
        optimisticEdits[resolvedTarget]
            ?.takeIf {
                !it.nativeRevisionRejected &&
                    it.text == text &&
                    it.durableIntent?.originalClientToken == originalToken
            }?.durableIntent
    val intent = retryIntent ?: retained ?: DurablePendingEditIntent(originalToken, UUID.randomUUID().toString())
    return if (!pendingEditAdmissions.add(intent.editClientToken)) {
        false
    } else {
        onAttemptStarted()
        performPendingEdit(account, target, resolvedTarget, intent, text)
    }
}

/**
 * The composer's edit mode: publishes [trimmed] as a revision of [editTarget] instead of a new message, then
 * clears edit state. The bubble's text rebinds once the kind-1009 echoes back into the timeline and
 * [ConversationController.editsByTarget] picks it up.
 */
internal suspend fun ConversationController.submitComposerEdit(
    editTarget: String,
    trimmed: String,
) {
    // Native projection tokens come from MDK's retained submission ledger.
    // Keep native edit ordering after publication and controller replacement too.
    val originalToken =
        pendingMessageEditHandoff.originalClientToken(pendingEditKey(editTarget))
            ?: optimisticEdits[editTarget]
                ?.takeIf { it.status != MessageStatus.Sent }
                ?.durableIntent
                ?.originalClientToken
            ?: timelineRecords[editTarget]?.clientToken
    if (originalToken != null && (textPublisher == null || pendingMessageEditPublisher != null)) {
        var session = editSessionRevision
        // Local admission is independent of relay publication. Until it succeeds the editor
        // retains its revision; an unadmitted original cannot silently consume this edit.
        val admitted =
            admitPendingEdit(editTarget, originalToken, trimmed, onAttemptStarted = {
                editSessionRevision += 1
                session = editSessionRevision
            })
        if (admitted && editSessionRevision == session) {
            pendingMessageEditHandoff.abandon(pendingEditKey(editTarget))
            editingMessageId = null
        }
        return
    }
    val handoffKey = pendingEditKey(editTarget)
    if ("msg:$editTarget" in optimisticMessages && !pendingMessageEditHandoff.hasSession(handoffKey)) {
        pendingMessageEditHandoff.begin(handoffKey, editTarget)
    }
    val editSubmission = pendingMessageEditHandoff.submit(handoffKey, editTarget, trimmed)
    editingMessageId = null
    when (editSubmission) {
        is PendingMessageEditHandoff.Submission.Publish -> editMessage(editSubmission.targetId, trimmed)
        PendingMessageEditHandoff.Submission.Deferred -> {
            // The UUID is a client token, not an event id. Keep the
            // revision visible, but publish no kind-1009 until the
            // original has a confirmed target.
            val previous = optimisticEdits[editTarget]?.preEditText ?: currentDisplayedText(editTarget)
            optimisticEdits[editTarget] = OptimisticEdit(trimmed, previous, MessageStatus.Pending)
            publishTimelineFromIndexes()
        }
    }
}

/**
 * Retries the failed edit shown on [target]'s row by re-running its edit publish, never a new message. Editing
 * flips the overlay back to Pending, so a second tap no longer finds a failed edit.
 */
internal suspend fun ConversationController.retryFailedEdit(
    target: String,
    failedEdit: OptimisticEdit,
) {
    val intent = failedEdit.durableIntent
    if (intent == null) {
        editMessage(target, failedEdit.text)
    } else {
        // A definite native rejection owns no publication. Only this deliberate Retry
        // creates a new token; ambiguous admissions keep their original identity.
        val retryIntent = intent.takeUnless { failedEdit.nativeRevisionRejected }
        admitPendingEdit(target, intent.originalClientToken, failedEdit.text, retryIntent)
    }
}

/** Installs a durable pending edit overlay and settles or rolls back its attempt across admission. */
private suspend fun ConversationController.performPendingEdit(
    account: String,
    target: String,
    resolvedTarget: String,
    intent: DurablePendingEditIntent,
    text: String,
): Boolean {
    val previous = optimisticEdits[resolvedTarget]?.preEditText ?: currentDisplayedText(resolvedTarget)
    val attempt = OptimisticEditAttempts.begin(this, resolvedTarget, text, previous, intent)
    publishTimelineFromIndexes()
    var admissionDispatched = false
    var restoredTarget: String? = null
    return try {
        runCatchingCancellable(
            onCancellation = {
                if (!admissionDispatched) {
                    val rollback = OptimisticEditAttempts.rollbackBeforeDispatch(this, attempt)
                    if (rollback != null) {
                        publishTimelineFromIndexes()
                        if (rollback.restoredFinishedDurable) restoredTarget = rollback.targetKey
                    }
                } else {
                    OptimisticEditAttempts.markDispatchedCancelled(this, attempt)
                }
            },
        ) {
            publishPendingEdit(account, intent, text) { admissionDispatched = true }
        }.fold(
            onSuccess = { summary -> completePendingEditAdmission(attempt, intent, summary, text) },
            onFailure = { cause ->
                if (intent.editClientToken in pendingEditPublicationObserved) {
                    OptimisticEditAttempts.settle(this, attempt, attempt.overlay)
                    true
                } else {
                    failPendingEditAdmission(attempt, intent, target, account, cause)
                    // A message MDK will never let this account edit ends the edit too, so the editor closes.
                    cause is MarmotKitException.InvalidEditTarget
                }
            },
        )
    } finally {
        pendingEditAdmissions.remove(intent.editClientToken)
        pendingEditPublicationObserved.remove(intent.editClientToken)
        // A same-text replacement can hold the restored edit's token until this cleanup.
        restoredTarget?.let(::recoverPendingEditStatus)
        if (admissionDispatched) optimisticEditEntry(intent)?.key?.let(::recoverPendingEditStatus)
    }
}

/** The optimistic edit overlay owned by [intent], if any. */
private fun ConversationController.optimisticEditEntry(intent: DurablePendingEditIntent) =
    optimisticEdits.entries.firstOrNull { it.value.durableIntent == intent }

/** Acquires the admission mutex in submission order and invokes native pending edit admission. */
private suspend fun ConversationController.publishPendingEdit(
    account: String,
    intent: DurablePendingEditIntent,
    text: String,
    onDispatched: () -> Unit = {},
) = pendingEditAdmissionMutex.withLock {
    onDispatched()
    // Preserve this controller's submission order at the local native boundary.
    // Newer UI revisions already own their overlay while this admission waits.
    pendingMessageEditPublisher?.invoke(
        account,
        group.groupIdHex,
        intent.originalClientToken,
        text,
        intent.editClientToken,
    ) ?: appState.marmotIo(MarmotTraceSection.MESSAGE_EDIT) {
        admitPendingMessageEdit(account, group.groupIdHex, intent, text)
    }
}

/** Records the admitted native edit message id onto [attempt] and its live overlay when still owned. */
private fun ConversationController.completePendingEditAdmission(
    attempt: OptimisticEditAttempt,
    intent: DurablePendingEditIntent,
    summary: SendSummaryFfi,
    text: String,
): Boolean {
    val settledOverlay = attempt.overlay.copy(nativeEditMessageId = summary.messageIds.firstOrNull())
    OptimisticEditAttempts.settle(this, attempt, settledOverlay)
    val current = optimisticEditEntry(intent)
    if (current != null) {
        optimisticEdits[current.key] = current.value.copy(nativeEditMessageId = summary.messageIds.firstOrNull())
    }
    publishTimelineFromIndexes()
    return current != null ||
        intent.editClientToken in pendingEditPublicationObserved ||
        timelineRecords.values.any { record ->
            record.edit?.latestEditMessageIdHex in summary.messageIds && record.plaintext == text
        }
}

/** Shows a refused pending edit as Failed with Retry, or restores the original text when MDK says it is final. */
private fun ConversationController.failPendingEditAdmission(
    attempt: OptimisticEditAttempt,
    intent: DurablePendingEditIntent,
    target: String,
    account: String,
    cause: Throwable,
) {
    val current = optimisticEditEntry(intent)
    // A message that can no longer be edited gets its original text back; a Retry could never succeed.
    val notEditable = cause is MarmotKitException.InvalidEditTarget
    val dropOverlay = notEditable || optimisticMessages["msg:$target"]?.status == MessageStatus.Failed
    val failedOverlay = if (dropOverlay) null else attempt.overlay.copy(status = MessageStatus.Failed)
    OptimisticEditAttempts.settle(this, attempt, failedOverlay)
    if (current != null) {
        if (failedOverlay == null) {
            optimisticEdits.remove(current.key)
        } else {
            optimisticEdits[current.key] = current.value.copy(status = MessageStatus.Failed)
        }
    }
    publishTimelineFromIndexes()
    if (current != null && appState.activeAccountRef == account) {
        presentEditFailure(cause, notEditable)
    }
}

/** Edit-event delivery can advance without changing the original row's rendered body. */
internal fun ConversationController.recoverPendingEditStatusForProjection(record: TimelineMessageRecordFfi) {
    val targets =
        optimisticEdits
            .filterValues { edit ->
                edit.nativeEditMessageId == record.messageIdHex ||
                    (record.clientToken != null && edit.durableIntent?.editClientToken == record.clientToken)
            }.keys
            .toList()
    recoverPendingEditStatus(record.messageIdHex)
    if (record.kind == MESSAGE_EDIT_EVENT_KIND && record.sourceMessageIdHex != null) {
        targets.forEach { target ->
            optimisticEdits[target]?.let { edit ->
                edit.durableIntent
                    ?.editClientToken
                    ?.takeIf { it in pendingEditAdmissions }
                    ?.let(pendingEditPublicationObserved::add)
                val updated =
                    edit.copy(
                        status = MessageStatus.Sent,
                        nativeEditMessageId = record.messageIdHex,
                    )
                optimisticEdits[target] = updated
                OptimisticEditAttempts.updateOverlay(this, updated)
            }
        }
        if (targets.isNotEmpty()) publishTimelineFromIndexes()
    } else {
        targets.filter(timelineRecords::containsKey).forEach(::recoverPendingEditStatus)
    }
}

/** Recover native engine ownership or terminal rejection when the target reprojects. */
private fun ConversationController.recoverPendingEditStatus(target: String) {
    val edit = optimisticEdits[target]
    val intent = edit?.durableIntent
    val account = conversationAccountRef
    if (edit == null || intent == null || account == null) return
    val unresolvedFailure = edit.status == MessageStatus.Failed && !edit.nativeRevisionRejected
    val shouldRecover = !controllerCleared && (edit.status == MessageStatus.Pending || unresolvedFailure)
    if (!shouldRecover || intent.editClientToken in pendingEditAdmissions) {
        return
    }
    if (!pendingEditStatusReads.add(intent.editClientToken)) {
        pendingEditStatusRechecks.add(intent.editClientToken)
    } else {
        controllerScope.launch { readPendingEditStatus(account, intent) }
    }
}

private suspend fun ConversationController.readPendingEditStatus(
    account: String,
    intent: DurablePendingEditIntent,
) {
    try {
        val status =
            runCatchingCancellable {
                pendingEditStatusReader(account, group.groupIdHex, intent.editClientToken)
            }.getOrNull()
        if (controllerCleared) return
        val current =
            optimisticEdits.entries.firstOrNull {
                it.value.durableIntent == intent && it.value.status != MessageStatus.Sent
            }
        if (current != null) {
            optimisticEdits[current.key] = current.value.withNativeEditStatus(status)
            publishTimelineFromIndexes()
        }
    } finally {
        pendingEditStatusReads.remove(intent.editClientToken)
        // Coalesce native events received during the read, including identical rows.
        if (pendingEditStatusRechecks.remove(intent.editClientToken) && !controllerCleared) {
            optimisticEditEntry(intent)?.key?.let(::recoverPendingEditStatus)
        }
    }
}

internal fun ConversationController.handoffPendingMessageEdit(
    clientToken: String,
    confirmedId: String,
    ready: Boolean,
) {
    val queuedText = pendingMessageEditHandoff.confirm(pendingEditKey(clientToken), confirmedId, ready)
    if (!ready || confirmedId == clientToken) return
    optimisticEdits.remove(clientToken)?.let { edit ->
        // An edit already submitted against the confirmed row is newer than the temporary overlay.
        if (confirmedId !in optimisticEdits) optimisticEdits[confirmedId] = edit
    }
    if (queuedText != null) {
        // Projection installation can still be mid-batch here. Resume on
        // the next main turn before publishing and rebuilding the timeline.
        appState.launchMutation {
            yield()
            editMessage(confirmedId, queuedText)
        }
    }
}

/**
 * Body shown for [targetId] before any in-flight optimistic edit: the
 * latest confirmed kind-1009 text if one exists, otherwise the message's
 * original plaintext. Captured as an optimistic edit's revert target.
 */
internal fun ConversationController.currentDisplayedText(targetId: String): String =
    editsByTarget[targetId]?.latestText
        ?: messageById[targetId]?.plaintext
        ?: optimisticMessages["msg:$targetId"]?.record?.plaintext
        ?: ""
