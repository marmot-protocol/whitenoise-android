package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import kotlinx.coroutines.Job

/** Owns the live chat-list binding and dispatches row updates to the account that owns them. */
internal class AttachedChatList(
    private val draftStore: DraftStore,
) {
    var controller: ChatsController? = null
        private set

    private val attached = mutableStateOf(Unit, neverEqualPolicy())
    private var pickerLists by mutableStateOf<List<ChatsController>>(emptyList())

    /** Tracks optimistic or awaiting-authority Join projections until positive native confirmation settles. */
    val unconfirmedInviteJoins = UnconfirmedInviteJoinTracker()

    /** Chats whose leave the user confirmed and MDK has not recorded yet. */
    val leavingChats = LeavingChats()

    /** Group names, descriptions and timers the user changed that MDK has not confirmed yet. */
    val pendingGroupEdits = PendingGroupEdits()

    /** Invitations being declined, kept off the list once the user has answered everything. */
    val inviteDeclines = PendingInviteDeclines()

    /** Presentation-only read overlay while visible conversation mark-read commits are in flight. */
    val optimisticReads = ChatListOptimisticReadOverlay()

    /** Attaches or permanently detaches the chat-list projection without transferring private row state. */
    fun attach(controller: ChatsController?) {
        this.controller = controller
        attached.value = Unit
        bindDraftSortOrderCallback()
    }

    /** Transfers in-flight previews when replacing the attached controller. */
    fun replace(
        outgoing: ChatsController,
        replacement: ChatsController,
        activeAccountRef: String?,
    ) {
        val handoff = outgoing.takeIf { controller === it }?.captureOptimisticPreviewHandoff()
        controller = replacement
        attached.value = Unit
        handoff?.let { replacement.restoreOptimisticPreviewHandoff(it, activeAccountRef) }
        bindDraftSortOrderCallback()
    }

    /** Routes future draft-order invalidations to the controller that is attached at callback time. */
    private fun bindDraftSortOrderCallback() {
        // Route draft start/clear and coalesced authoritative-time re-sorts to
        // whichever controller is attached; resolve the field at call time so
        // a later re-attach still receives the callback.
        draftStore.onDraftSortOrderChanged = { controller?.onDraftSortOrderChanged() }
    }

    /** Lets [list], which a picker shows for another account, answer for that account's chats while it is [shown]. */
    fun showInPicker(
        list: ChatsController,
        shown: Boolean,
    ) {
        pickerLists = if (shown) pickerLists + list else pickerLists - list
    }

    /**
     * The list whose rows and records say whether a chat of [accountRef] withholds its pictures (#6279). A caller in a
     * snapshot learns when another list takes over.
     */
    fun answeringFor(accountRef: String?): ChatsController? {
        attached.value
        return forAccount(accountRef) ?: pickerLists.firstOrNull { it.boundAccountRef == accountRef }
    }

    /** Returns the mounted list when its bound account matches, including two null accounts. */
    fun forAccount(accountRef: String?): ChatsController? = controller?.takeIf { it.boundAccountRef == accountRef }

    /**
     * Bridges native projection gaps for matching accounts; null retains active-controller routing.
     * Pass [unconfirmedInviteJoin] when projecting an optimistic/awaiting-authority Join (`true`) or
     * settling it (`false`); unrelated local updates leave any existing unconfirmed state untouched.
     */
    fun applyLocalGroupUpdate(
        record: AppGroupRecordFfi,
        accountRef: String? = null,
        clearedName: String? = null,
        unconfirmedInviteJoin: Boolean? = null,
    ) {
        if (unconfirmedInviteJoin != null) {
            val owner = accountRef ?: controller?.boundAccountRef
            unconfirmedInviteJoins.setUnconfirmed(owner, record.groupIdHex, unconfirmedInviteJoin)
        }
        controller.applyLocalGroupUpdateForAccount(record, accountRef, clearedName)
    }

    /**
     * Bridges authoritative group-details reads/mutations that also carry the live MLS roster so Start-DM
     * never reuses an abandoned unnamed DM after a member removal (#825). Pass [unconfirmedInviteJoin] when
     * retaining (`true`) or settling (`false`) an optimistic/awaiting-authority Join projection.
     */
    fun applyLocalGroupDetails(
        accountRef: String,
        record: AppGroupRecordFfi,
        members: List<AppGroupMemberRecordFfi>,
        unconfirmedInviteJoin: Boolean? = null,
    ) {
        if (unconfirmedInviteJoin != null) {
            unconfirmedInviteJoins.setUnconfirmed(accountRef, record.groupIdHex, unconfirmedInviteJoin)
        }
        forAccount(accountRef)
            ?.applyLocalGroupDetails(record, members)
    }

    /**
     * Begin a presentation-only chat-list archive intent for a
     * conversation-surface archive/restore, scoped to the bound
     * [ChatsController] account like the other chat-list bridges so an intent
     * from one account cannot land on another controller after a switch.
     */
    fun beginChatListArchiveIntent(
        accountRef: String?,
        groupIdHex: String,
        archived: Boolean,
    ): OptimisticArchiveIntent? =
        forAccount(accountRef)
            ?.beginConversationArchiveIntent(groupIdHex, archived)

    /** Retire [intent] once its engine commit settled; a rebound controller ignores it. */
    fun finishChatListArchiveIntent(
        accountRef: String?,
        groupIdHex: String,
        intent: OptimisticArchiveIntent?,
    ) {
        intent ?: return
        forAccount(accountRef)
            ?.finishConversationArchiveIntent(groupIdHex, intent)
    }

    /**
     * Apply the authoritative chat-list row returned by a mark-read operation.
     * Scoped to the bound [ChatsController] account so a mark-read on one
     * account cannot fold onto another after a switch. Returns whether the row
     * reached that bound controller — when it did, the fold's recompute also
     * reconciles the acting account's per-account unread aggregate.
     */
    fun applyChatListRowFromMarkRead(
        accountRef: String,
        row: ChatListRowFfi?,
    ): Boolean = foldChatListRowFromMarkRead(accountRef, row) != null

    /** A fold into the bound list, with the keyed lookup to await before retiring any visible overlay. */
    class MarkReadFold(
        val lookupToAwait: Job?,
    )

    /**
     * Folds [row] like [applyChatListRowFromMarkRead], but also reports the keyed lookup a visible read waits for.
     * Null when the row did not reach a list bound to [accountRef].
     */
    fun foldChatListRowFromMarkRead(
        accountRef: String,
        row: ChatListRowFfi?,
    ): MarkReadFold? {
        val projected = row ?: return null
        val boundController = forAccount(accountRef)?.takeIf { it.containsGroup(projected.groupIdHex) } ?: return null
        return MarkReadFold(boundController.applyMarkReadChatListRowWithSettlement(projected))
    }

    // A self-leave stops that group's subscription, so the engine pushes no
    // chat-list update to flip the row to its left state. The chat-list
    // leaveGroup updates its own row state inline, but a leave from the
    // conversation Details screen runs on a different controller; forward the
    // removal here so the active ChatsController flips the row immediately
    // regardless of which surface initiated the leave (issue #767). Scoped to
    // the leaving account so a switch mid-leave can't flip the row on a
    // controller that has since rebound to a different account.
    fun markGroupLeftOnChatList(
        accountRef: String,
        groupIdHex: String,
    ) {
        forAccount(accountRef)
            ?.markGroupLeft(groupIdHex)
    }
}
