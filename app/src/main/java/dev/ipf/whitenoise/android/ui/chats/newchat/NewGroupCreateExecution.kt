package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.state.ChatCreateOpenTiming
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.MarmotTraceSection
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.CancellationException

/** Resolves any ready prepared image upload ID, cancelling in-flight work before inline fallback. */
internal suspend fun resolvePreparedSubmissionForCreate(
    preparedImage: NewGroupPreparedImageController,
    baseSubmission: NewGroupSubmission,
    isRetryLoad: Boolean,
): NewGroupSubmission {
    if (isRetryLoad || baseSubmission.image == null) return baseSubmission
    val readyId =
        if (baseSubmission.disappearingMessageSecs == 0L && baseSubmission.resolvedInitialAdmins().isEmpty()) {
            preparedImage.resolveUploadedIdForCreate(baseSubmission.image)
        } else {
            null
        }
    if (readyId == null) preparedImage.cancelInFlightForInlineFallback()
    return baseSubmission.copy(preparedImageUploadId = readyId)
}

/** Create once with all founding options (or prepared upload), or recover the accepted canonical group ID. */
@Suppress("LongParameterList") // Native owner, immutable submission and stage/error delivery belong to this operation.
internal suspend fun createOrRecoverNewGroup(
    appState: WhiteNoiseAppState,
    account: String,
    submission: NewGroupSubmission,
    onStage: (NewGroupCreateStage?) -> Unit,
    onCreateError: (Throwable) -> Unit,
    owner: GroupCreationSession,
    diagnostic: DmCreationAttempt,
    onPreparedUploadRejected: suspend (String) -> Boolean = { false },
): String? =
    runCatchingCancellable {
        diagnostic.record(DmCreationPhase.CREATE, DmCreationOutcome.START)
        onStage(NewGroupCreateStage.Creating)
        if (owner.isCurrent()) {
            appState.markChatCreateOpenStage(ChatCreateOpenTiming.STAGE_MDK_CREATE_START)
        }
        createGroupViaBestPath(appState, account, submission, owner, onPreparedUploadRejected).also {
            diagnostic.record(DmCreationPhase.CREATE, DmCreationOutcome.SUCCESS)
            if (owner.isCurrent()) {
                appState.markChatCreateOpenStage(ChatCreateOpenTiming.STAGE_MDK_CREATE_RETURN)
            }
        }
    }.getOrElse { failure ->
        createdGroupIdAfterProjectionUnavailable(failure)?.also {
            diagnostic.record(DmCreationPhase.CREATE, DmCreationOutcome.SUCCESS)
            diagnostic.record(DmCreationPhase.PROJECTION, DmCreationOutcome.START)
            diagnostic.failed(DmCreationPhase.PROJECTION, failure)
            if (owner.isCurrent()) {
                appState.markChatCreateOpenStage(ChatCreateOpenTiming.STAGE_MDK_CREATE_RETURN)
            }
        } ?: run {
            diagnostic.failed(DmCreationPhase.CREATE, failure)
            if (owner.isCurrent()) {
                appState.abandonChatCreateOpenTiming(ChatCreateOpenTiming.STAGE_CREATE_FAILED)
            }
            onCreateError(failure)
            null
        }
    }

/** Routes creation through the prepared-image fast path with single-shot eviction fallback, or founding options. */
private suspend fun createGroupViaBestPath(
    appState: WhiteNoiseAppState,
    account: String,
    submission: NewGroupSubmission,
    owner: GroupCreationSession,
    onPreparedUploadRejected: suspend (String) -> Boolean,
): String =
    submission.createWith(
        createWithPreparedImage = { name, members, description, uploadId ->
            try {
                val result =
                    appState.marmotIo(MarmotTraceSection.CREATE_GROUP) {
                        owner.ensureOwnsCreation()
                        createGroupWithPreparedInitialImage(account, name, members, description, uploadId)
                    }
                owner.acceptCreatedGroup(result)
            } catch (invalid: MarmotKitException.InvalidMediaReference) {
                if (onPreparedUploadRejected(uploadId)) {
                    createGroupViaOptions(appState, account, submission, owner)
                } else {
                    throw invalid
                }
            }
        },
        createWithOptions = { name, members, options ->
            val result =
                appState.marmotIo(MarmotTraceSection.CREATE_GROUP) {
                    owner.ensureOwnsCreation()
                    createGroupWithOptionsDetailed(account, name, members, options)
                }
            owner.acceptCreatedGroup(result)
        },
    )

/** Executes the full founding-options create path with inline image bytes. */
private suspend fun createGroupViaOptions(
    appState: WhiteNoiseAppState,
    account: String,
    submission: NewGroupSubmission,
    owner: GroupCreationSession,
): String =
    submission.createWith { name, members, options ->
        val result =
            appState.marmotIo(MarmotTraceSection.CREATE_GROUP) {
                owner.ensureOwnsCreation()
                createGroupWithOptionsDetailed(account, name, members, options)
            }
        owner.acceptCreatedGroup(result)
    }

/** Runs the canonical group creation with its staged image and members, reporting each stage. */
@Suppress(
    "LongParameterList", // Coordinates stage, recovery, and completion callbacks for one create mutation.
    "SuspendFunSwallowedCancellation", // Records owner cancellation telemetry before immediately rethrowing.
)
internal suspend fun runNewGroupCreateMutation(
    appState: WhiteNoiseAppState,
    account: String,
    baseSubmission: NewGroupSubmission,
    preparedImage: NewGroupPreparedImageController,
    retryLoadGroupIdHex: String?,
    isRetryLoad: Boolean,
    createRequestToken: Long,
    onStage: (NewGroupCreateStage?) -> Unit,
    onRetryGroupId: (String) -> Unit,
    onCreateError: (Throwable) -> Unit,
    onCreateCompletedOpen: (ChatListItem, Long) -> Unit,
    onRetryGroupIdCleared: () -> Unit,
    onAuthoritativeReadFailed: (Throwable) -> Unit,
    owner: GroupCreationSession,
) {
    val diagnostic = owner.diagnostics.nextAttempt()
    try {
        val submission = resolvePreparedSubmissionForCreate(preparedImage, baseSubmission, isRetryLoad)
        runGroupCreationStages(
            owner = owner,
            createOrRetry = {
                retryLoadGroupIdHex ?: createOrRecoverNewGroup(
                    appState = appState,
                    account = account,
                    submission = submission,
                    onStage = onStage,
                    onCreateError = onCreateError,
                    owner = owner,
                    diagnostic = diagnostic,
                    // Leaving drops the photo's upload state, so its bytes then go with the group itself.
                    onPreparedUploadRejected = { uploadId ->
                        !owner.isCurrent() || preparedImage.invalidateUnusableUpload(uploadId)
                    },
                )
            },
            openCurrentChat = { groupIdHex ->
                onRetryGroupId(groupIdHex)
                onStage(null)
                openCreatedGroupAfterCanonicalCreate(
                    appState = appState,
                    accountRef = account,
                    groupIdHex = groupIdHex,
                    submission = submission,
                    showCreatedToast = !isRetryLoad,
                    createRequestToken = createRequestToken,
                    onCreateCompletedOpen = onCreateCompletedOpen,
                    onRetryGroupIdCleared = onRetryGroupIdCleared,
                    onAuthoritativeReadFailed = onAuthoritativeReadFailed,
                    owner = owner,
                    diagnostic = diagnostic,
                )
            },
        )
    } catch (cancelled: CancellationException) {
        diagnostic.failed(DmCreationPhase.OWNER, cancelled)
        if (owner.isCurrent()) appState.abandonChatCreateOpenTiming(ChatCreateOpenTiming.STAGE_CANCELLED)
        throw cancelled
    }
}

/**
 * Opens the created group once the canonical create confirms, or reports the recovery state. Without MDK's member
 * report, the people missing from the created roster are shown as not added.
 */
@Suppress("LongParameterList") // Carries projection, toast, retry, and open callbacks for canonical recovery.
internal suspend fun openCreatedGroupAfterCanonicalCreate(
    appState: WhiteNoiseAppState,
    accountRef: String,
    groupIdHex: String,
    submission: NewGroupSubmission,
    showCreatedToast: Boolean,
    createRequestToken: Long,
    onCreateCompletedOpen: (ChatListItem, Long) -> Unit,
    onRetryGroupIdCleared: () -> Unit,
    onAuthoritativeReadFailed: (Throwable) -> Unit,
    owner: GroupCreationSession,
    diagnostic: DmCreationAttempt,
) {
    diagnostic.record(DmCreationPhase.PROJECTION, DmCreationOutcome.START)
    runCatchingCancellable {
        val (item, memberIds) =
            owner.creationValue {
                loadCreatedGroupForOwner(appState, accountRef, groupIdHex, owner)
            }
        diagnostic.record(DmCreationPhase.PROJECTION, DmCreationOutcome.SUCCESS)
        val skipped = owner.takeSkippedMembers(appState, submission, memberIds)
        onRetryGroupIdCleared()
        val title = createdGroupNoticeTitle(showCreatedToast && owner.isCurrent(), skipped)
        if (title != null) {
            appState.presentConversationTransient(
                accountRef,
                groupIdHex,
                title,
                skipped,
                kind = if (skipped == null) TransientNoticeKind.Confirmation else TransientNoticeKind.Partial,
            )
        }
        onCreateCompletedOpen(item, createRequestToken)
    }.onFailure {
        diagnostic.failed(DmCreationPhase.PROJECTION, it)
        if (owner.isCurrent()) {
            appState.abandonChatCreateOpenTiming(ChatCreateOpenTiming.STAGE_AUTHORITATIVE_READ_FAILED)
        }
        onAuthoritativeReadFailed(it)
    }
}
