package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AppGroupRecordFfi

/** One decline of [invitation], from the tap on Decline until it is settled or withdrawn. */
internal class PendingInviteDecline(
    val accountIdHex: String?,
    val invitation: InviteAcceptanceGeneration,
) {
    /** True once every question is answered and the page may close, which also takes the row off the chat list. */
    var left = false
        private set
    private var listedAtLeave: AppGroupRecordFfi? = null

    /** The user is done here. [listed] is the chat list's own record, which can lag behind the page's. */
    fun leave(listed: AppGroupRecordFfi?) {
        left = true
        listedAtLeave = listed
    }

    /**
     * Whether the chat list's current record [listed] still belongs to this decline. It no longer does once the
     * invitation was answered elsewhere or replaced since the user left. An unknown record proves neither.
     */
    fun covers(listed: AppGroupRecordFfi?): Boolean =
        when (listed) {
            null, listedAtLeave -> true
            else -> canAcceptRenderedInvite(listed, invitation)
        }
}

/**
 * Declines the user started and MDK has not finished (#5938). The app owns them, because a decline outlives the page
 * it was tapped on. They change no group or row: ending one brings the invitation back exactly as MDK has it.
 * Main thread only.
 */
internal class PendingInviteDeclines {
    private val pending = mutableStateListOf<PendingInviteDecline>()
    private val stepDownQuestions = mutableStateMapOf<String, InviteAcceptanceGeneration>()

    /** Whether this account is declining exactly this invitation. Observable. */
    fun isRunning(
        accountIdHex: String?,
        invitation: InviteAcceptanceGeneration,
    ): Boolean = pending.any { it.accountIdHex == accountIdHex && it.invitation == invitation }

    /** Starts a decline, or returns null while the same one is already running. */
    fun begin(
        accountIdHex: String?,
        invitation: InviteAcceptanceGeneration,
    ): PendingInviteDecline? =
        if (isRunning(accountIdHex, invitation)) {
            null
        } else {
            PendingInviteDecline(accountIdHex, invitation).also(pending::add)
        }

    /** False once [decline] ended, or its account signed out. */
    fun isCurrent(decline: PendingInviteDecline): Boolean = decline in pending

    /** Withdraws [decline], whatever became of it. */
    fun end(decline: PendingInviteDecline) {
        pending.remove(decline)
    }

    /** Whether the chat list leaves out this group, whose current record is [listed]. */
    fun hides(
        accountIdHex: String?,
        groupIdHex: String,
        listed: AppGroupRecordFfi?,
    ): Boolean =
        pending.any {
            it.left && it.accountIdHex == accountIdHex && it.invitation.groupIdHex == groupIdHex && it.covers(listed)
        }

    /** The invitation whose decline waits for the user to agree to step down as admin first. Observable. */
    fun stepDownQuestion(
        accountIdHex: String?,
        groupIdHex: String,
    ): InviteAcceptanceGeneration? = stepDownQuestions[questionKey(accountIdHex, groupIdHex)]

    /** Raises the step-down question for [invitation], or withdraws the group's question when it is null. */
    fun askToStepDown(
        accountIdHex: String?,
        groupIdHex: String,
        invitation: InviteAcceptanceGeneration?,
    ) {
        val key = questionKey(accountIdHex, groupIdHex)
        if (invitation == null) stepDownQuestions.remove(key) else stepDownQuestions[key] = invitation
    }

    /** Drops everything of an account that signed out or was wiped. */
    fun forget(accountIdHex: String) {
        pending.removeAll { it.accountIdHex.equals(accountIdHex, ignoreCase = true) }
        val prefix = questionKey(accountIdHex, "")
        stepDownQuestions.keys.filter { it.startsWith(prefix) }.forEach(stepDownQuestions::remove)
    }

    private fun questionKey(
        accountIdHex: String?,
        groupIdHex: String,
    ) = "${accountIdHex.orEmpty()}|$groupIdHex".lowercase()
}

/** Whether Decline is under way for the invitation on this page, on whichever page it was tapped. Observable. */
internal val ConversationController.decliningInvite: Boolean
    get() = appState.attachedChatList.inviteDeclines.isRunning(conversationAccountIdHex, inviteGeneration(group))

/**
 * The invitation whose decline waits for the user to agree to step down as admin first. It outlives the page, so a
 * question MDK raises after the user left is there when the invitation is opened again. Observable.
 */
internal var ConversationController.inviteDeclineStepDownRequest: InviteAcceptanceGeneration?
    get() = appState.attachedChatList.inviteDeclines.stepDownQuestion(conversationAccountIdHex, group.groupIdHex)
    set(value) {
        appState.attachedChatList.inviteDeclines.askToStepDown(conversationAccountIdHex, group.groupIdHex, value)
    }

/** The chat list's own record of this conversation's group, which keeps arriving after the page has closed. */
internal val ConversationController.listedGroup: AppGroupRecordFfi?
    get() {
        val chats = appState.attachedChatList.forAccount(conversationAccountRef)
        return chats?.groupRecordsById?.get(group.groupIdHex)
    }

/** Shows [invitation] as being declined while [block] runs. Returns null without running it while one already is. */
internal suspend fun <T> ConversationController.whileDeclining(
    invitation: InviteAcceptanceGeneration,
    block: suspend (PendingInviteDecline) -> T,
): T? {
    val declines = appState.attachedChatList.inviteDeclines
    val decline = declines.begin(conversationAccountIdHex, invitation) ?: return null
    return try {
        block(decline)
    } finally {
        declines.end(decline)
        if (decline.left) refreshListedInvitation()
    }
}

/** Takes the invitation off the chat list, then closes its page through [close]. MDK is asked only afterwards. */
internal fun ConversationController.leaveWhileDeclining(
    decline: PendingInviteDecline,
    close: () -> Unit,
) {
    decline.leave(listedGroup)
    refreshListedInvitation()
    close()
}

/** Whether [decline] may still act on MDK after its page closed: same runtime, account and invitation. */
internal fun ConversationController.ownsLeftDecline(decline: PendingInviteDecline): Boolean =
    decline.left &&
        !isAccountTeardownRequested() &&
        appState.runtimeGeneration == conversationRuntimeGeneration &&
        stillDeclining(decline) &&
        decline.covers(listedGroup) &&
        (controllerCleared || canAcceptRenderedInvite(group, decline.invitation))

/**
 * Whether MDK itself still has this invitation open. MDK declines by leaving the group and takes only a group ID,
 * so a closed page, which gets no updates, must ask it first: the chat list's record can lag behind an answer given
 * on another device. An open page follows its own live group instead.
 */
internal suspend fun ConversationController.mdkStillOffers(
    account: String,
    decline: PendingInviteDecline,
): Boolean =
    !decline.left ||
        canAcceptRenderedInvite(
            appState.marmotIo { groupDetails(account, decline.invitation.groupIdHex) }.group,
            decline.invitation,
        )

/** Whether the page or the chat list already has a newer invitation to the group than the one [decline] answers. */
internal fun ConversationController.invitationReplaced(decline: PendingInviteDecline): Boolean =
    listOfNotNull(group, listedGroup).any { it.pendingConfirmation && inviteGeneration(it) != decline.invitation }

/** False once the account signed out, so a late answer from MDK neither asks nor tells it anything. */
internal fun ConversationController.stillDeclining(decline: PendingInviteDecline): Boolean {
    val declines = appState.attachedChatList.inviteDeclines
    return declines.isCurrent(decline)
}

/** Redraws this account's chat list after an invitation left it or came back. */
private fun ConversationController.refreshListedInvitation() {
    appState.attachedChatList.forAccount(conversationAccountRef)?.scheduleRecompute()
}
