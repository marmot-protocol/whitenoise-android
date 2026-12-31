@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import android.os.SystemClock
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AGENT_MODEL_SETTING_ID
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AgentModelChange
import dev.ipf.whitenoise.android.state.AgentModelChangeStatus
import dev.ipf.whitenoise.android.state.AgentModelSession
import dev.ipf.whitenoise.android.state.AgentRequestProgress
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.addressGroupTextForAgent
import dev.ipf.whitenoise.android.state.agentModelMatches
import dev.ipf.whitenoise.android.state.answersUnaddressed
import dev.ipf.whitenoise.android.state.canSendAgentControl
import dev.ipf.whitenoise.android.state.captureAgentPromptRoute
import dev.ipf.whitenoise.android.state.currentControllerTargetHex
import dev.ipf.whitenoise.android.state.mayMentionAgent
import dev.ipf.whitenoise.android.state.modelChangesForPrompt
import dev.ipf.whitenoise.android.state.namesBeside
import dev.ipf.whitenoise.android.state.readAgentPromptMentions
import dev.ipf.whitenoise.android.state.reportedModel
import dev.ipf.whitenoise.android.state.reportedModelLabel
import dev.ipf.whitenoise.android.ui.common.LocalKnownAgentAccounts
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerTextState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.delay

/** Observes profile references in the text the composer will actually send. */
@Composable
internal fun rememberComposerModelMentions(
    controller: ConversationController,
    target: String?,
    text: String,
    allowBlank: Boolean = false,
): Set<String>? = rememberComposerAgentMentions(controller, target, text, allowBlank = allowBlank).mentions

internal data class ComposerAgentMentions(
    val mentions: Set<String>?,
    val isCurrent: () -> Boolean,
)

/** Pins the preview route to the same inputs that produced the parsed mentions. */
@Composable
internal fun rememberComposerAgentMentions(
    controller: ConversationController,
    target: String?,
    text: String,
    previewAttempt: Int? = null,
    allowBlank: Boolean = false,
): ComposerAgentMentions {
    val appState = controller.appState
    val targetHex = appState.currentControllerTargetHex(controller)
    val needsParse =
        !controller.isDirectConversation &&
            controller.editingMessageId == null &&
            (text.mayMentionAgent() || (targetHex != null && (allowBlank || text.isNotBlank())))
    if (!needsParse && previewAttempt == null) return ComposerAgentMentions(emptySet()) { true }
    val blocks = appState.runtimeMirrors.blocks
    return key(
        controller,
        text,
        previewAttempt,
        allowBlank,
        needsParse,
        controller.boundAccountRef,
        controller.group.groupIdHex,
        appState.runtimeGeneration,
        target,
        targetHex,
        controller.members,
        controller.membersLoaded,
        controller.membersVerified,
        controller.replySelectionVersion,
        controller.editingMessageId,
        appState.activeAccountRef,
        blocks.revision,
        blocks.accountRef,
        LocalKnownAgentAccounts.current,
    ) {
        val isCurrent =
            remember {
                if (previewAttempt == null) {
                    { true }
                } else {
                    appState.captureAgentPromptRoute(controller, hasRecipientPreview = true)
                }
            }
        var mentions by remember { mutableStateOf<Set<String>?>(if (needsParse) null else emptySet()) }
        if (needsParse) {
            LaunchedEffect(Unit) {
                val addressed = appState.addressGroupTextForAgent(controller, text, allowBlank = allowBlank)
                mentions = addressed?.let { appState.readAgentPromptMentions(it.trim()) }
            }
        }
        ComposerAgentMentions(mentions, isCurrent)
    }
}

/**
 * The chat's agent reads for agents with a model selection. Each choice is checked against the first read that starts
 * after it was made, and against every read after that, even when a look into one of the agent's other sessions failed.
 */
@Composable
internal fun rememberComposerModelSessions(controller: ConversationController): Map<String, AgentSelectorRead> {
    val progress = rememberAgentRequestProgress(controller)
    val agents = progress.trackedModelAgents.sorted()
    val account = controller.conversationAccountRef
    if (account == null || agents.isEmpty()) return emptyMap()
    val sessions = rememberConversationAgentSessions(controller)
    sessions.See(agents)
    for (change in agents.mapNotNull(progress::modelChange)) {
        key(change.target.agent.lowercase()) {
            if (change.status == AgentModelChangeStatus.Pending) {
                LaunchedEffect(progress, change) {
                    delay((change.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    progress.expireModelChange(change)
                }
            }
            val since = remember(change) { sessions.nextSerial }
            LaunchedEffect(change) { sessions.refresh() }
            val read = sessions.read(change.target.agent)?.takeIf { it.began >= since }
            LaunchedEffect(change, read) { if (read != null) progress.observeSelectorSession(change, read) }
        }
    }
    return agents.mapNotNull { agent -> sessions.read(agent)?.let { agent.lowercase() to it } }.toMap()
}

/** An off-screen session can carry the receipt, even when the visible rows contain only newer messages. */
internal fun AgentRequestProgress.observeSelectorSession(
    change: AgentModelChange,
    read: AgentSelectorRead,
    now: Long = SystemClock.elapsedRealtime(),
) {
    val agent = change.target.agent
    if (modelChange(agent) != change) return
    read.settlementRow?.let { reconcile(sequenceOf(it)) }
    modelChange(agent)?.let { observeModelSession(it, read.modelSession(), now) }
}

/** Builds the model session from an open selector read, or null when it is incomplete. */
@Suppress("ReturnCount") // A selector with incomplete session data cannot confirm a model.
internal fun AgentSelectorRead.modelSession(): AgentModelSession? {
    val item = session ?: return null
    val sessionId = item.session?.takeIf { it.isNotBlank() && item.state.isOpen } ?: return null
    val body = item.body as? AgentItemBody.Session ?: return null
    val activeTurnRowId = turns.lastOrNull { it.session == sessionId && it.state.isOpen }?.rowId
    return AgentModelSession(
        item.rowId,
        sessionId,
        body.reportedModel,
        body.foldsPromptsIntoActiveTurn,
        activeTurnRowId,
        item.version,
        body.answersUnaddressed,
        body.reportedModelLabel,
    )
}

/** Reads the live draft text only while at least one agent model change is tracked. */
private fun trackedDraftText(
    progress: AgentRequestProgress,
    textState: ComposerTextState,
): String = if (progress.trackedModelAgents.isNotEmpty()) textState.valueState.value.text else ""

/** Shows the model choice a prompt to these recipients would wait on, reading the draft inside this status scope. */
@Composable
@Suppress("ReturnCount") // Editing and the absence of a local choice both omit the notice.
internal fun ComposerAgentModelStatus(
    controller: ConversationController,
    target: String?,
    textState: ComposerTextState,
    sessions: Map<String, AgentSelectorRead>,
    canFollowUp: Boolean,
) {
    if (controller.editingMessageId != null) return
    val progress = rememberAgentRequestProgress(controller)
    val mentionedAgents =
        rememberComposerModelMentions(
            controller,
            target,
            trackedDraftText(progress, textState),
            allowBlank = !canFollowUp,
        )
    val recipients = controller.modelChangesForPrompt(progress, mentionedAgents.orEmpty())
    val singleRecipientCanFollowUp = canFollowUp && recipients.size == 1
    val selected =
        recipients.firstOrNull {
            !it.allowsPrompt(sessions[it.target.agent.lowercase()]?.modelSession(), singleRecipientCanFollowUp)
        }
            ?: recipients.firstOrNull()
            ?: progress.trackedModelAgents.mapNotNull(progress::modelChange).maxByOrNull { it.expiresAt }
            ?: return
    val appState = controller.appState
    val agent = selected.target.agent
    val account = controller.conversationAccountRef
    val agentName = appState.displayNameForAccount(account, agent)
    val read = sessions[agent.lowercase()]
    val current = read?.modelSession()
    val activeTurn = current?.takeIf { it.foldsPromptsIntoActiveTurn }?.activeTurnRowId
    val rights = (read?.session?.body as? AgentItemBody.Session)?.rights
    val mayPrompt = rights.allowsPrompt(controller.conversationAccountIdHex)
    val canToggleFollowUp = singleRecipientCanFollowUp && mayPrompt && recipients.singleOrNull() == selected
    val freshTurnRequired = selected.status == AgentModelChangeStatus.Confirmed && activeTurn != null
    val retry = rememberModelRetry(controller, selected, read)
    val (chosenModel, reportedModel) = selected.namesBeside(current)
    AgentModelComposerNotice(
        name = agentName,
        model = chosenModel,
        status = selected.status,
        freshTurnRequired = freshTurnRequired,
        followUpSelected = selected.followUpTurnRowId == activeTurn && activeTurn != null,
        onToggleFollowUp =
            if (canToggleFollowUp && freshTurnRequired) {
                { progress.setModelFollowUp(selected, activeTurn.takeUnless { it == selected.followUpTurnRowId }) }
            } else {
                null
            },
        currentModel = reportedModel?.takeIf { mayPrompt },
        onUseCurrent =
            current?.takeIf { mayPrompt }?.let { session ->
                { progress.useCurrentModel(selected, session) }
            },
        onRetry = retry,
        onDismiss =
            if (selected.status == AgentModelChangeStatus.Unconfirmed) {
                { progress.dismissModelChange(selected) }
            } else {
                null
            },
    )
}

/** Returns a retry that resends the choice while the session still accepts it, otherwise null. */
@Composable
@Suppress("ReturnCount") // The recovery action is available only for a currently writable model choice.
private fun rememberModelRetry(
    controller: ConversationController,
    change: AgentModelChange,
    read: AgentSelectorRead?,
): (() -> Unit)? {
    if (change.status != AgentModelChangeStatus.Unconfirmed) return null
    val session = read?.session?.takeIf { it.state.isOpen && !it.session.isNullOrBlank() } ?: return null
    val body = session.body as? AgentItemBody.Session ?: return null
    val model =
        body.settings.firstOrNull {
            it.id == AGENT_MODEL_SETTING_ID &&
                change.value in it.options &&
                !agentModelMatches(change.value, it.value) &&
                body.rights.allowsChange(it, controller.conversationAccountIdHex)
        } ?: return null
    if (!controller.canSendAgentControl || controller.group.pendingConfirmation) return null
    val progress = rememberAgentRequestProgress(controller)
    val sender = rememberAgentRequestSender(session, controller, controller.appState, progress)
    return { sender.send(AgentRequest.Set(model.id, change.value, model.requestSummary(change.value))) }
}

/** Renders one model choice's status and the actions that apply to it. */
@Composable
@Suppress("LongParameterList")
internal fun AgentModelComposerNotice(
    name: String,
    model: String,
    status: AgentModelChangeStatus,
    freshTurnRequired: Boolean,
    followUpSelected: Boolean,
    onToggleFollowUp: (() -> Unit)?,
    currentModel: String?,
    onUseCurrent: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    onDismiss: (() -> Unit)? = null,
) {
    val text = modelNoticeText(status, freshTurnRequired, followUpSelected)
    val recovering = status == AgentModelChangeStatus.Unconfirmed
    // A blank report names no model, so it offers no action that would accept it.
    val canUseCurrent = recovering && !currentModel.isNullOrBlank() && onUseCurrent != null
    val retry = onRetry.takeIf { recovering }
    val dismiss = onDismiss.takeIf { recovering && !canUseCurrent }
    val useCurrent = onUseCurrent.takeIf { canUseCurrent }
    val showActions = listOf(retry, dismiss, useCurrent, onToggleFollowUp).any { it != null }
    WhiteNoiseCallout(
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag(AGENT_MODEL_NOTICE_TAG)
                .semantics { liveRegion = LiveRegionMode.Polite },
        icon = R.drawable.ic_memory,
        text = stringResource(text, name, model),
        content =
            if (showActions) {
                {
                    AgentModelNoticeActions(
                        followUpSelected,
                        onToggleFollowUp,
                        retry,
                        dismiss,
                        currentModel,
                        useCurrent,
                    )
                }
            } else {
                null
            },
    )
}

/** Selects the copy for the request or the choice of turn. */
private fun modelNoticeText(
    status: AgentModelChangeStatus,
    freshTurnRequired: Boolean,
    followUpSelected: Boolean,
): Int =
    when (status) {
        AgentModelChangeStatus.Pending -> R.string.agent_model_change_pending
        AgentModelChangeStatus.Unconfirmed -> R.string.agent_model_change_unconfirmed
        AgentModelChangeStatus.Confirmed ->
            when {
                followUpSelected -> R.string.agent_model_follow_up_selected
                freshTurnRequired -> R.string.agent_model_wait_for_turn
                else -> R.string.agent_model_next_prompt
            }
    }

/**
 * Displays the actions applicable to the selected agent and the composer draft. The current-model action only accepts
 * that model: the person sends the draft with Send afterwards.
 */
@Composable
private fun AgentModelNoticeActions(
    followUpSelected: Boolean,
    onToggleFollowUp: (() -> Unit)?,
    onRetry: (() -> Unit)?,
    onDismiss: (() -> Unit)?,
    currentModel: String?,
    onUseCurrent: (() -> Unit)?,
) {
    FlowRow {
        if (onToggleFollowUp != null) {
            TextButton(onClick = onToggleFollowUp) {
                Text(stringResource(if (followUpSelected) R.string.cancel else R.string.agent_model_follow_up))
            }
        }
        if (onRetry != null) {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
        }
        if (onDismiss != null) {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) }
        }
        if (onUseCurrent != null && currentModel != null) {
            TextButton(onClick = onUseCurrent) { Text(stringResource(R.string.agent_model_use_current, currentModel)) }
        }
    }
}

internal const val AGENT_MODEL_NOTICE_TAG = "composer.agent.model"
