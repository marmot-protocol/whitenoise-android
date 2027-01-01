package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.diagnostics.DmCreationAttempt
import dev.ipf.whitenoise.android.diagnostics.DmCreationOutcome
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatCreateOpenTiming
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.groupCreateFailureCopyable
import dev.ipf.whitenoise.android.state.privacySafeErrorPresentation
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.startProfileChatErrorDetail
import dev.ipf.whitenoise.android.state.startProfileChatErrorTitle
import dev.ipf.whitenoise.android.state.startProfileChatFailureDetail
import dev.ipf.whitenoise.android.state.startProfileChatFailureIsMissingSetup

/** Traces native lookup boundaries without changing authoritative direct-chat resolution or creation retry. */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun attemptOpenOrStartProfileChat(
    npub: String,
    progressHex: String,
    recipientName: String?,
    retryGroupIdHex: String? = null,
    resolveDirectChat: suspend () -> NewMessageDirectChatResolution,
    createGroup: suspend (String) -> String,
    loadCreatedChatListItem: suspend (String) -> ChatListItem,
    displayName: (String) -> String,
    markCreateOpenStage: (String) -> Unit = {},
    abandonCreateOpenTiming: (String) -> Unit = {},
    directChatLookupAlreadyStarted: Boolean = false,
    diagnosticAttempt: DmCreationAttempt? = null,
    invitationRecipientName: (String) -> String? = { recipientName },
    existingDmGroupIdHex: String? = null,
): StartChatAttemptResult {
    val existingChatResult =
        if (retryGroupIdHex == null) {
            val resolution =
                tracedExistingDirectChatLookup(
                    resolveDirectChat,
                    markCreateOpenStage,
                    abandonCreateOpenTiming,
                    directChatLookupAlreadyStarted,
                    diagnosticAttempt,
                )
            when {
                resolution.item != null ->
                    StartChatAttemptResult.Open(
                        item = resolution.item,
                        newlyCreated = false,
                    )
                !resolution.createRequired -> {
                    abandonCreateOpenTiming(ChatCreateOpenTiming.STAGE_EXISTING_DM_LOOKUP_FAILED)
                    StartChatAttemptResult.Failed(
                        StartChatErrorUiState(
                            npub = npub,
                            progressHex = progressHex,
                            detail = AppText.Resource(R.string.couldnt_load_chats),
                            diagnosticReport = null,
                            recipientName = recipientName,
                            existingDmGroupIdHex = existingDmGroupIdHex,
                        ),
                    )
                }
                else -> null
            }
        } else {
            null
        }
    return existingChatResult ?: attemptStartProfileChat(
        npub = npub,
        progressHex = progressHex,
        recipientName = recipientName,
        retryGroupIdHex = retryGroupIdHex,
        createGroup = createGroup,
        loadCreatedChatListItem = loadCreatedChatListItem,
        displayName = displayName,
        markCreateOpenStage = markCreateOpenStage,
        abandonCreateOpenTiming = abandonCreateOpenTiming,
        diagnosticAttempt = diagnosticAttempt,
        invitationRecipientName = invitationRecipientName,
    )
}

/** Records only typed lookup boundaries while preserving native failures and existing timing ownership. */
@Suppress("TooGenericExceptionCaught")
private suspend fun tracedExistingDirectChatLookup(
    resolveDirectChat: suspend () -> NewMessageDirectChatResolution,
    markCreateOpenStage: (String) -> Unit,
    abandonCreateOpenTiming: (String) -> Unit,
    directChatLookupAlreadyStarted: Boolean,
    diagnosticAttempt: DmCreationAttempt?,
): NewMessageDirectChatResolution {
    diagnosticAttempt?.record(DmCreationPhase.EXISTING_LOOKUP, DmCreationOutcome.START)
    if (!directChatLookupAlreadyStarted) {
        markCreateOpenStage(ChatCreateOpenTiming.STAGE_EXISTING_DM_LOOKUP_START)
    }
    val resolution =
        try {
            resolveDirectChat()
        } catch (failure: Exception) {
            diagnosticAttempt?.failed(DmCreationPhase.EXISTING_LOOKUP, failure)
            if (failure is kotlinx.coroutines.CancellationException) {
                abandonCreateOpenTiming(ChatCreateOpenTiming.STAGE_CANCELLED)
            }
            throw failure
        }
    if (!directChatLookupAlreadyStarted) {
        markCreateOpenStage(ChatCreateOpenTiming.STAGE_EXISTING_DM_LOOKUP_RETURN)
    }
    diagnosticAttempt?.lookupFinished(resolution.item != null || resolution.createRequired)
    return resolution
}

/**
 * MDK created the canonical group but could not load its local chat row yet.
 * The id is safe to retain for a targeted read retry; creating again would
 * create a duplicate conversation.
 */
internal fun createdGroupIdAfterProjectionUnavailable(error: Throwable): String? =
    when (error) {
        is MarmotKitException.CreatedGroupProjectionUnavailable -> error.groupIdHex
        is MarmotKitException.CreatedGroupMemberReportUnavailable -> error.groupIdHex
        else -> null
    }?.takeIf { it.isNotBlank() }

private fun startChatFailureReport(error: Throwable): String? =
    if (groupCreateFailureCopyable(error)) {
        privacySafeErrorPresentation("START_PROFILE_CHAT", error).report
    } else {
        null
    }

internal fun startChatErrorUiState(
    npub: String,
    progressHex: String,
    error: Throwable,
    recipientName: String?,
    invitationRecipientName: (String) -> String? = { recipientName },
    displayName: (String) -> String,
): StartChatErrorUiState {
    val invitation = startProfileChatFailureIsMissingSetup(error)
    return StartChatErrorUiState(
        npub = npub,
        progressHex = progressHex,
        detail = startProfileChatErrorDetail(error, displayName, recipientName),
        diagnosticReport = startChatFailureReport(error),
        recipientName = recipientName,
        invitation = invitation,
        missingInbox = error is MarmotKitException.MissingMemberInboxRoute,
        title = startProfileChatErrorTitle(error, invitationRecipientName),
    )
}

/**
 * Shared direct-chat create/retry state machine used by every profile entry
 * point. Keeping creation and the targeted authoritative read together is
 * important: a successful MLS create must retry by group id rather than
 * creating a second direct chat when projection is merely delayed (#1729).
 */
@Suppress("TooGenericExceptionCaught", "LongParameterList")
internal suspend fun attemptStartProfileChat(
    npub: String,
    progressHex: String,
    recipientName: String?,
    retryGroupIdHex: String? = null,
    createGroup: suspend (String) -> String,
    loadCreatedChatListItem: suspend (String) -> ChatListItem,
    displayName: (String) -> String,
    markCreateOpenStage: (String) -> Unit = {},
    abandonCreateOpenTiming: (String) -> Unit = {},
    diagnosticAttempt: DmCreationAttempt? = null,
    invitationRecipientName: (String) -> String? = { recipientName },
): StartChatAttemptResult {
    val groupIdHex: String =
        try {
            retryGroupIdHex
                ?: run {
                    diagnosticAttempt?.record(DmCreationPhase.CREATE, DmCreationOutcome.START)
                    markCreateOpenStage(ChatCreateOpenTiming.STAGE_MDK_CREATE_START)
                    createGroup(npub).also {
                        diagnosticAttempt?.record(DmCreationPhase.CREATE, DmCreationOutcome.SUCCESS)
                        markCreateOpenStage(ChatCreateOpenTiming.STAGE_MDK_CREATE_RETURN)
                    }
                }
        } catch (error: Throwable) {
            val committedGroupId = createdGroupIdAfterProjectionUnavailable(error)
            if (committedGroupId == null) diagnosticAttempt?.failed(DmCreationPhase.CREATE, error)
            if (error is kotlinx.coroutines.CancellationException) {
                abandonCreateOpenTiming(ChatCreateOpenTiming.STAGE_CANCELLED)
                throw error
            }
            committedGroupId?.also {
                diagnosticAttempt?.record(DmCreationPhase.CREATE, DmCreationOutcome.SUCCESS)
                diagnosticAttempt?.failed(DmCreationPhase.PROJECTION, error)
                markCreateOpenStage(ChatCreateOpenTiming.STAGE_MDK_CREATE_RETURN)
            } ?: run {
                abandonCreateOpenTiming(ChatCreateOpenTiming.STAGE_CREATE_FAILED)
                return StartChatAttemptResult.Failed(
                    startChatErrorUiState(
                        npub = npub,
                        progressHex = progressHex,
                        error = error,
                        recipientName = recipientName,
                        invitationRecipientName = invitationRecipientName,
                        displayName = displayName,
                    ),
                )
            }
        }
    return try {
        runCatchingCancellable {
            diagnosticAttempt?.record(DmCreationPhase.PROJECTION, DmCreationOutcome.START)
            StartChatAttemptResult
                .Open(
                    loadCreatedChatListItem(groupIdHex),
                ).also { diagnosticAttempt?.record(DmCreationPhase.PROJECTION, DmCreationOutcome.SUCCESS) }
        }.getOrElse { error ->
            diagnosticAttempt?.failed(DmCreationPhase.PROJECTION, error)
            abandonCreateOpenTiming(ChatCreateOpenTiming.STAGE_AUTHORITATIVE_READ_FAILED)
            StartChatAttemptResult.Failed(
                projectionFailureUi(npub, progressHex, recipientName, groupIdHex, error, displayName),
            )
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        diagnosticAttempt?.failed(DmCreationPhase.PROJECTION, cancelled)
        abandonCreateOpenTiming(ChatCreateOpenTiming.STAGE_CANCELLED)
        throw cancelled
    }
}

/** Retains the committed group for read-only retry while preserving the existing failure UI. */
private fun projectionFailureUi(
    npub: String,
    progressHex: String,
    recipientName: String?,
    groupIdHex: String,
    error: Throwable,
    displayName: (String) -> String,
): StartChatErrorUiState =
    StartChatErrorUiState(
        npub = npub,
        progressHex = progressHex,
        detail = startProfileChatFailureDetail(error, displayName),
        diagnosticReport = startChatFailureReport(error),
        recipientName = recipientName,
        title = AppText.Resource(R.string.couldnt_load_chats),
        retryGroupIdHex = groupIdHex,
    )

/** Attributes an interrupted tap to its lost owner, while a completed navigation may dispose that owner normally. */
internal suspend fun <T> withDmCreationOwner(
    attempt: DmCreationAttempt,
    isCurrent: () -> Boolean,
    action: suspend (markOpened: () -> Unit) -> T,
): T {
    var opened = false
    try {
        return action { opened = true }
    } finally {
        if (!opened && !isCurrent()) attempt.ownerReplaced()
    }
}
