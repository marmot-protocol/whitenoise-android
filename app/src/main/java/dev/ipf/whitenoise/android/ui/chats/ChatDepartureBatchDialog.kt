package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.BulkLeaveBlockReason
import dev.ipf.whitenoise.android.state.ChatDepartureStage
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.LocalChatDeleteObserver
import dev.ipf.whitenoise.android.state.LocalRemovalWording
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.prepareChatListDeparture
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupActingAccountIdentity
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupMemberReviewPair
import dev.ipf.whitenoise.android.ui.chats.newchat.GroupReviewDestinationIdentity
import dev.ipf.whitenoise.android.ui.chats.newchat.MemberReviewGroup
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerRow
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberChatListGroupAvatar
import dev.ipf.whitenoise.android.ui.group.GroupAbandonmentDialog
import dev.ipf.whitenoise.android.ui.group.GroupAbandonmentTarget
import dev.ipf.whitenoise.android.ui.group.groupAbandonmentBatchLabel
import dev.ipf.whitenoise.android.ui.group.showTransferAdminPicker
import kotlinx.coroutines.CompletableDeferred

/**
 * One reviewed selection for the batch dialog, captured with its account and runtime owner. When [abandon] is set the
 * batch abandons each chat on this device through MDK's forget (#3310) instead of leaving or deleting it, and
 * [abandonmentTargets] holds the identities its confirmation names.
 */
internal class PendingChatDeparture(
    items: List<ChatListItem>,
    controller: ChatsController,
    appState: WhiteNoiseAppState,
    titleCopy: GroupTitleCopy,
    val abandon: Boolean = false,
    val mode: ChatDepartureMode = if (abandon) ChatDepartureMode.ABANDON else ChatDepartureMode.LEAVE_AND_DELETE,
    val preExcludedTargets: List<ChatDepartureTarget> = emptyList(),
    val preResolvedOutcomes: Map<String, ChatDepartureOutcome> = emptyMap(),
    val preResolvedReasons: Map<String, BulkLeaveBlockReason> = emptyMap(),
) {
    val keepHistory: Boolean get() = mode == ChatDepartureMode.LEAVE_KEEP_HISTORY
    val owner = PendingLocalChatDelete.capture(items, controller, appState)
    val actingAccountRef = controller.accountRef
    val reviewItems = items.toList()
    val targets =
        items.distinctBy { it.group.groupIdHex.lowercase() }.map {
            ChatDepartureTarget(
                it.group.groupIdHex,
                chatListItemDisplayTitle(it, appState, titleCopy),
                it.isDm(),
                forgetsDm = !keepHistory && it.isDm() && it.offersLocalAbandonment(),
            )
        }
    val allReportedTargets: List<ChatDepartureTarget> = targets + preExcludedTargets
    val abandonmentTargets: List<GroupAbandonmentTarget> =
        controller.accountRef
            ?.takeIf { abandon }
            ?.let { account ->
                targets.map { GroupAbandonmentTarget(account, it.groupId, it.title, it.isDm) }
            }.orEmpty()
}

internal class ChatDepartureUi {
    var confirmed by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var progress by mutableStateOf("")
    var result by mutableStateOf<ChatDepartureBatchResult?>(null)
    var decision by mutableStateOf<ChatDepartureDecision?>(null)
    var selected by mutableStateOf<AppGroupMemberRecordFfi?>(null)
    val stages = mutableStateMapOf<String, ChatDepartureStage>()
    var active = true
    var roster: DepartureRoster? = null
        private set

    /** Both batches prepare then choose one group at a time under the existing departure step deadline. */
    fun <T> prepare(
        controller: ChatsController,
        read: suspend (String) -> T,
    ): suspend (String) -> T =
        { groupId ->
            // We cannot order a projection delivered during the native read against its result.
            // Repeat only the read, never the leave or grant, until the two sources no longer overlap.
            var snapshot: DepartureRoster
            var result: T
            do {
                snapshot = DepartureRoster(controller, groupId)
                result = read(groupId)
            } while (snapshot.changed())
            roster = snapshot
            result
        }
}

/** Only projections published after a stable native read can supersede its handover list. */
internal class DepartureRoster(
    private val chats: ChatsController,
    private val groupId: String,
) {
    private val initialGroup = chats.groupRecordsById[groupId]
    private val initialRoster = chats.memberCacheByGroup[groupId]
    private var lastPublished: List<AppGroupMemberRecordFfi>? = null

    /** Ignore updates to other chats while preparing this group. */
    fun changed(): Boolean =
        chats.groupRecordsById[groupId] !== initialGroup ||
            chats.memberCacheByGroup[groupId] !== initialRoster

    /** A sole admin can offer any other member until a newer role projection says otherwise. */
    fun candidates(prepared: List<AppGroupMemberRecordFfi>): List<AppGroupMemberRecordFfi> {
        chats.memberSnapshotsRevision
        val actor = chats.boundAccountIdHex() ?: return emptyList()
        val current = chats.memberCacheByGroup[groupId]
        // A live group update evicts the roster even on a rename. Off-window rows may never
        // reload it. Keep the last published membership, including an explicitly empty list.
        if (current != null && current !== initialRoster) lastPublished = current
        val group = chats.groupRecordsById[groupId]
        val published = lastPublished
        val known = if (published == null) emptySet() else prepared.mapTo(hashSetOf()) { it.memberIdHex.lowercase() }
        val members = published?.withoutActor(actor, known) ?: prepared
        return when {
            group == null -> members
            group !== initialGroup -> members.filter { GroupProjector.canTransferAdminTo(group, it, actor) }
            published == null -> prepared
            // A roster refresh alone cannot supersede the roles checked by native preflight.
            // Consult the older group projection only for members outside that result.
            else ->
                members.filter {
                    it.memberIdHex.lowercase() in known || GroupProjector.canTransferAdminTo(group, it, actor)
                }
        }
    }

    /** An ID-only snapshot can lose the account mapping for the acting member's distinct MLS seat. */
    private fun List<AppGroupMemberRecordFfi>.withoutActor(
        actor: String,
        known: Set<String>,
    ): List<AppGroupMemberRecordFfi> {
        val others = filterNot { GroupProjector.isActiveAccountMember(it, actor) }
        if (others.size < size) return others
        // Without proof of which seat is ours, only retain members already cleared by native preparation.
        return filter { it.memberIdHex.lowercase() in known }
    }
}

internal class ChatDepartureDecision(
    val target: ChatDepartureTarget,
    val members: List<AppGroupMemberRecordFfi>,
    private val roster: DepartureRoster? = null,
) {
    val answer = CompletableDeferred<AppGroupMemberRecordFfi?>()

    /** Execution rechecks the chosen identity under the commit lock. */
    fun candidates(): List<AppGroupMemberRecordFfi> = roster?.candidates(members) ?: members

    /** A roster refresh may replace a detailed member record with its identifier-only projection. */
    fun current(member: AppGroupMemberRecordFfi): AppGroupMemberRecordFfi? =
        candidates().firstOrNull { it.memberIdHex.equals(member.memberIdHex, ignoreCase = true) }
}

internal class ChatDepartureActions(
    val onDismiss: () -> Unit,
    val onAccepted: () -> Unit = {},
    val canStart: () -> Boolean = { true },
    val onBusyChange: (Boolean) -> Unit = {},
)

/** The same captured selection drives single-row and bulk departure, with per-group skip and scoped retry. */
@Composable
@Suppress("FunctionNaming", "LongMethod")
internal fun ChatDepartureBatchDialog(
    request: PendingChatDeparture,
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    actions: ChatDepartureActions,
) {
    val ui = remember(request) { ChatDepartureUi() }
    val actionLabel = stringResource(request.actionLabel())
    val isCurrent = { request.owner.isCurrent(appState, controller) }
    DisposableEffect(ui) {
        onDispose {
            ui.active = false
            // A navigation cannot strand the batch waiting for a vanished handover dialog.
            ui.decision?.answer?.complete(null)
        }
    }

    fun start(targets: List<ChatDepartureTarget>) {
        launchChatDepartureBatch(targets, request, appState, controller, ui, actions, isCurrent)
    }
    if (!ui.confirmed) {
        ChatDepartureReview(
            ownerKey = request,
            abandonmentTargets = request.abandonmentTargets.takeIf { request.abandon },
            targetCount = request.targets.size,
            forgetsDm = request.targets.any { it.forgetsDm },
            keepHistory = request.keepHistory,
            actionLabel = actionLabel,
            onConfirm = { start(request.targets) },
            onDismiss = actions.onDismiss,
            appState = appState,
            confirmEnabled = isCurrent(),
            identity = {
                GroupActingAccountIdentity(appState, request.actingAccountRef)
                ChatDepartureReviewTargets(request, appState)
                BulkLeaveReviewSkippedNote(request)
            },
        )
    } else if (ui.decision != null) {
        ChatDepartureSuccessor(ui, appState, request.actingAccountRef, isCurrent)
    } else {
        ChatDepartureProgressView(request, ui, actionLabel, actions.onDismiss, ::start)
    }
}

private fun launchChatDepartureBatch(
    targets: List<ChatDepartureTarget>,
    request: PendingChatDeparture,
    appState: WhiteNoiseAppState,
    controller: ChatsController,
    ui: ChatDepartureUi,
    actions: ChatDepartureActions,
    isCurrent: () -> Boolean,
) {
    if (ui.busy || !isCurrent() || !actions.canStart()) return
    if (!ui.confirmed) actions.onAccepted()
    val previousResult = ui.result
    ui.confirmed = true
    ui.busy = true
    actions.onBusyChange(true)
    ui.result = null
    val departingGroups = targets.mapTo(mutableSetOf()) { it.groupId }
    appState.launchMutation {
        try {
            // Only a question about one of these chats pauses the budget, not one from elsewhere.
            val questionOpen = {
                val question = appState.groupChangeConfirmations.pending
                question != null && question.target.groupIdHex in departingGroups
            }
            val runResult =
                if (request.keepHistory) {
                    val callbacks = bulkLeaveCallbacks(controller, ui, isCurrent, questionOpen)
                    runBulkLeaveKeepHistoryBatch(
                        targets = targets,
                        isCurrent = isCurrent,
                        callbacks = callbacks,
                        preResolvedOutcomes = if (previousResult == null) request.preResolvedOutcomes else emptyMap(),
                        preResolvedReasons = if (previousResult == null) request.preResolvedReasons else emptyMap(),
                    )
                } else {
                    val callbacks = departureCallbacks(request, controller, ui, isCurrent, questionOpen)
                    runChatDepartureBatch(targets, isCurrent, callbacks)
                }
            if (isCurrent()) ui.result = previousResult?.mergedWith(runResult) ?: runResult
        } finally {
            ui.busy = false
            actions.onBusyChange(false)
            ui.decision?.answer?.complete(null)
            ui.decision = null
        }
    }
}

/** The batch's action label: abandonment, keep-history leave, direct-chat local delete, or leave and delete. */
@StringRes
private fun PendingChatDeparture.actionLabel(): Int =
    when {
        abandon -> groupAbandonmentBatchLabel(targets.map { it.isDm })
        keepHistory -> if (targets.size == 1) R.string.leave_group else R.string.chats_leave_groups_action
        targets.all { it.isDm } -> R.string.delete_from_device
        else -> R.string.leave_and_delete
    }

/**
 * The confirmation before anything is submitted. An abandonment, given its [abandonmentTargets], uses the shared review
 * that names every chat and the acting account (#3282), and closes instead when it was captured without an account. A
 * departure, with null targets, keeps its handover-aware confirmation for [targetCount] chats, adding what forgetting a
 * direct chat means when [forgetsDm].
 */
@Composable
@Suppress("FunctionNaming")
internal fun ChatDepartureReview(
    abandonmentTargets: List<GroupAbandonmentTarget>?,
    targetCount: Int,
    actionLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    appState: WhiteNoiseAppState,
    identity: (@Composable () -> Unit)? = null,
    confirmEnabled: Boolean = true,
    forgetsDm: Boolean = false,
    ownerKey: Any? = Unit,
    keepHistory: Boolean = false,
) {
    if (abandonmentTargets != null) {
        // Never review an abandonment without its acting account and chats, captured with the request.
        if (abandonmentTargets.isEmpty()) {
            LaunchedEffect(abandonmentTargets) { onDismiss() }
        } else {
            GroupAbandonmentDialog(
                targets = abandonmentTargets,
                onConfirm = onConfirm,
                onDismiss = onDismiss,
                appState = appState,
                confirmEnabled = confirmEnabled,
            )
        }
    } else {
        val confirm =
            pluralStringResource(
                if (keepHistory) R.plurals.chat_bulk_leave_confirm else R.plurals.chat_departure_confirm,
                targetCount,
                targetCount,
            )
        ConfirmDialog(
            ownerKey = ownerKey,
            title = actionLabel,
            message =
                if (forgetsDm) {
                    val forget = stringResource(R.string.chat_departure_forget_dm)
                    stringResource(R.string.chat_departure_confirm_with_forget_dm, confirm, forget)
                } else {
                    confirm
                },
            confirmLabel = actionLabel,
            identity = identity,
            confirmEnabled = confirmEnabled,
            destructive = true,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
}

/**
 * The batch steps. An abandonment takes the same journaled forget as the row action, never a leave or a receiving
 * delete (#3310), and a departure prepares and confirms any handover before it leaves, pausing its step budget while
 * [questionOpen] reports a group-change question about one of the departing chats.
 */
internal fun departureCallbacks(
    request: PendingChatDeparture,
    controller: ChatsController,
    ui: ChatDepartureUi,
    isCurrent: () -> Boolean,
    questionOpen: () -> Boolean,
): ChatDepartureCallbacks {
    val onProgress = { title: String, completed: Int, total: Int -> ui.progress = "$completed / $total · $title" }
    if (request.abandon) return abandonmentDepartureCallbacks(controller, onProgress)
    return ChatDepartureCallbacks(
        ui.prepare(controller, controller::prepareChatListDeparture),
        choose = { target, members -> chooseDepartureSuccessor(ui, target, members) },
        remove = { target, successor -> removeChatDepartureTarget(target, successor, controller, ui, isCurrent) },
        onProgress = onProgress,
        questionOpen = questionOpen,
    )
}

/** Waits for the choice belonging to this group and releases only its own pending decision. */
internal suspend fun chooseDepartureSuccessor(
    ui: ChatDepartureUi,
    target: ChatDepartureTarget,
    members: List<AppGroupMemberRecordFfi>,
): AppGroupMemberRecordFfi? {
    if (!ui.active) return null
    val decision = ChatDepartureDecision(target, members, ui.roster)
    ui.selected = decision.candidates().singleOrNull()
    ui.decision = decision
    return try {
        decision.answer.await()
    } finally {
        if (ui.decision === decision) ui.decision = null
    }
}

private suspend fun removeChatDepartureTarget(
    target: ChatDepartureTarget,
    successor: AppGroupMemberRecordFfi?,
    controller: ChatsController,
    ui: ChatDepartureUi,
    isCurrent: () -> Boolean,
): Boolean =
    when {
        target.isDm -> {
            var deferred = false
            val deleted =
                controller.deleteGroupLocalFromChatList(
                    target.groupId,
                    notify = false,
                    forgetProtocol = target.forgetsDm,
                    observer =
                        LocalChatDeleteObserver(onCleanupDeferred = {
                            deferred = true
                            if (isCurrent()) ui.stages[target.groupId] = ChatDepartureStage.CLEANUP_PENDING
                        }),
                )
            deleted && !deferred
        }
        successor != null ->
            controller.transferAdminThenDeleteFromChatList(target.groupId, successor) {
                if (isCurrent()) ui.stages[target.groupId] = it
            }
        else ->
            controller.leaveAndDeleteFromChatList(target.groupId) {
                if (isCurrent()) ui.stages[target.groupId] = it
            }
    }

/** Show only current successors and check the same choice again after the confirmation closes. */
@Composable
@Suppress("FunctionNaming")
internal fun ChatDepartureSuccessor(
    ui: ChatDepartureUi,
    appState: WhiteNoiseAppState,
    actingAccountRef: String? = appState.activeAccountRef,
    isCurrent: () -> Boolean = { true },
) {
    val decision = ui.decision ?: return
    val selected = ui.selected

    /** Rejects input from a completed decision or an earlier account session. */
    fun canChoose() = isCurrent() && ui.decision === decision && !decision.answer.isCompleted
    if (!isCurrent() || (selected != null && decision.current(selected) == null)) {
        LaunchedEffect(decision) { decision.answer.complete(null) }
    } else if (selected == null) {
        key(decision) {
            appState.showTransferAdminPicker(
                description = decision.target.title,
                candidates = decision::candidates,
                onPick = { if (canChoose()) ui.selected = it },
                onDismiss = { decision.answer.complete(null) },
            ) { member, index, count, pick ->
                val hex = member.memberIdHex
                WhiteNoisePickerRow(
                    item = WhiteNoisePickerItem(hex, appState.displayName(hex)),
                    index = index,
                    count = count,
                    checked = false,
                    multiple = false,
                    onSelect = { pick() },
                    modifier = Modifier.testTag("entity.choice.$hex"),
                )
            }
        }
    } else {
        val selectedName = appState.displayName(selected.memberIdHex).ifBlank { stringResource(R.string.member) }
        ConfirmDialog(
            ownerKey = decision to selected.memberIdHex,
            title = stringResource(R.string.confirm_transfer_admin_title),
            message = stringResource(R.string.confirm_sole_admin_transfer_then_leave_message, selectedName),
            confirmLabel = stringResource(R.string.group_action_transfer_and_leave),
            destructive = true,
            confirmEnabled = isCurrent(),
            identity = {
                GroupActingAccountIdentity(appState, actingAccountRef)
                GroupMemberReviewPair(
                    appState = appState,
                    group = MemberReviewGroup(decision.target.groupId, decision.target.title),
                    member =
                        RecipientSearch.Candidate(
                            selected.memberIdHex,
                            appState.displayName(selected.memberIdHex),
                            appState.npubForDisplay(selected.memberIdHex),
                        ),
                )
            },
            onConfirm = {
                if (canChoose() && ui.selected == selected) {
                    decision.answer.complete(decision.current(selected))
                }
            },
            onDismiss = { decision.answer.complete(null) },
        )
    }
}

/**
 * Readable per-group partial stages stay scrollable without pushing the dialog actions out of reach. An [abandon]
 * batch reports each unfinished chat in abandonment wording, since it has no leave or handover stages.
 */
@Composable
@Suppress("FunctionNaming")
internal fun ChatDepartureResultContent(
    result: ChatDepartureBatchResult,
    targets: List<ChatDepartureTarget>,
    stages: Map<String, ChatDepartureStage>,
    abandon: Boolean = false,
) {
    Column(Modifier.fadingVerticalScroll(rememberScrollState())) {
        Text(stringResource(R.string.chat_departure_result, result.completed, result.outstanding.size, result.skipped))
        targets.filter { it.groupId in result.outstanding }.forEach { target ->
            val detail = departureOutcomeDetail(target, stages[target.groupId], abandon)
            EmojiLabel(target.title, suffix = ": ${stringResource(detail)}")
        }
    }
}

/** The unfinished chat's detail: abandonment wording in an abandon batch, otherwise the departure stage it reached. */
@StringRes
private fun departureOutcomeDetail(
    target: ChatDepartureTarget,
    stage: ChatDepartureStage?,
    abandon: Boolean,
): Int =
    when {
        abandon -> LocalRemovalWording.abandonment(target.isDm).failureTitle
        stage == ChatDepartureStage.ADMIN_GRANTED -> R.string.chat_departure_admin_granted
        stage == ChatDepartureStage.ADMIN_DEMOTED -> R.string.toast_demoted_but_couldnt_leave
        stage == ChatDepartureStage.LEFT || stage == ChatDepartureStage.CLEANUP_PENDING ->
            R.string.toast_left_chat_delete_failed
        target.isDm -> R.string.toast_couldnt_delete_chat
        else -> R.string.toast_leave_not_confirmed_history_kept
    }

@Composable
@Suppress("FunctionNaming")
private fun ChatDepartureReviewTargets(
    request: PendingChatDeparture,
    appState: WhiteNoiseAppState,
) {
    request.targets.forEach { target ->
        val item = request.reviewItems.first { it.group.groupIdHex == target.groupId }
        val avatar = rememberChatListGroupAvatar(appState, item)
        GroupReviewDestinationIdentity(
            MemberReviewGroup(
                target.groupId,
                target.title,
                avatar.pictureUrl,
                avatar.image,
                groupAnimation = avatar.groupAnimation,
            ),
            actionLabel =
                stringResource(
                    when {
                        request.keepHistory -> R.string.leave_group
                        target.isDm -> R.string.delete_from_device
                        else -> R.string.leave_and_delete
                    },
                ),
        )
    }
}
