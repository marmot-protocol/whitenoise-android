package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.DetailedGroupCreationResultFfi
import dev.ipf.marmotkit.GroupCreationResultFfi
import dev.ipf.marmotkit.MemberResolutionOutcomeFfi
import dev.ipf.whitenoise.android.diagnostics.CreationOperation
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ChatCreateOpenTiming
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.MarmotTraceSection
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.chatListItemFromAuthoritativeGroupDetails
import dev.ipf.whitenoise.android.state.chatListItemFromProjection
import dev.ipf.whitenoise.android.state.groupMemberSelectionFailure
import dev.ipf.whitenoise.android.state.missingGroupMembersDetail
import dev.ipf.whitenoise.android.state.skippedGroupMembersDetail
import dev.ipf.whitenoise.android.state.skippedGroupMembersDetailFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Fences process-owned mutations from a dismissed or replaced group setup screen. Showing results and opening the
 * group need the screen ([isCurrent]); a running creation needs only its account and runtime ([ownsCreation]).
 */
internal class GroupCreationSession(
    private val currentOwner: () -> Boolean,
) {
    private var active = true

    /** Whether the account selection a creation was submitted under still stands; set when one is submitted. */
    var submittedSelection: () -> Boolean = { true }

    /** Remembers the partial outcome until the newly created group can open. */
    private var skippedMembers: AppText? = null

    /** Raw MDK member outcomes kept until the committed retry ID is saved and labels can resolve off-main. */
    private var memberOutcomes: List<MemberResolutionOutcomeFfi>? = null

    /** Whether [skippedMembers] came from MDK's member report rather than being unknown until the roster is read. */
    private var memberReportCaptured = false

    /** Committed chat row for this screen's accepted create, when native projection succeeded. */
    var createdRow: ChatListRowFfi? = null
        private set
    val diagnostics = DmCreationInteraction(operation = CreationOperation.GROUP_CREATE)

    /** Records MDK's committed group row and raw member report synchronously before saving the retry ID. */
    fun acceptCreatedGroup(result: DetailedGroupCreationResultFfi): String {
        val groupId = result.created?.groupIdHex ?: throw groupMemberSelectionFailure(result.memberOutcomes)
        ensureOwnsCreation()
        createdRow = result.created?.chatListRow?.takeIf { it.groupIdHex == groupId }
        memberOutcomes = result.memberOutcomes
        skippedMembers = null
        memberReportCaptured = true
        return groupId
    }

    /** Records MDK's prepared-image create result (without a projection row) and raw member report. */
    fun acceptCreatedGroup(result: GroupCreationResultFfi): String {
        val groupId = result.groupIdHex ?: throw groupMemberSelectionFailure(result.memberOutcomes)
        ensureOwnsCreation()
        createdRow = null
        memberOutcomes = result.memberOutcomes
        skippedMembers = null
        memberReportCaptured = true
        return groupId
    }

    /** Records MDK's skipped-member report for this screen, then returns the committed group ID. */
    fun acceptCreatedGroup(
        groupId: String?,
        memberOutcomes: List<MemberResolutionOutcomeFfi>,
        row: ChatListRowFfi? = null,
        shortKey: (String) -> String = { "" },
        displayName: (String) -> String,
    ): String {
        if (groupId == null) throw groupMemberSelectionFailure(memberOutcomes)
        ensureOwnsCreation()
        createdRow = row?.takeIf { it.groupIdHex == groupId }
        this.memberOutcomes = null
        skippedMembers = memberOutcomes.skippedGroupMembersDetail(shortKey = shortKey, displayName = displayName)
        memberReportCaptured = true
        return groupId
    }

    /**
     * Resolves and consumes the not-added notice after the committed retry ID is already saved.
     * Checks [ensureOwnsCreation] after any off-main display-key lookup before clearing the captured report.
     */
    suspend fun takeSkippedMembers(
        appState: WhiteNoiseAppState,
        submission: NewGroupSubmission,
        memberIds: List<String>,
    ): AppText? {
        val outcomes = memberOutcomes
        if (outcomes != null) {
            val skipped = creationValue { outcomes.skippedGroupMembersDetailFor(appState, submission.memberLabels) }
            memberOutcomes = null
            skippedMembers = null
            memberReportCaptured = false
            return skipped
        }
        return takeSkippedMembers(submission.members, memberIds, appState::displayName)
    }

    /**
     * Returns the not-added notice for the group being opened and clears it. MDK's member report wins when this screen
     * received one. An unavailable projection or member report discards that report, so the [submitted] people missing
     * from the created roster's [memberIds] are then the only evidence of who was not added.
     */
    fun takeSkippedMembers(
        submitted: List<String>,
        memberIds: List<String>,
        displayName: (String) -> String,
    ): AppText? {
        val skipped =
            if (memberReportCaptured) {
                skippedMembers
            } else {
                submitted
                    .filterNot { ref -> memberIds.any { it.equals(ref, ignoreCase = true) } }
                    .missingGroupMembersDetail(displayName)
            }
        skippedMembers = null
        memberReportCaptured = false
        return skipped
    }

    /** Reads the live account, including changes before Compose disposes the old screen. */
    fun isCurrent(): Boolean = active && currentOwner()

    /**
     * True while the account and runtime that started a creation may still finish it, also after the user left. Going
     * to another account ends it, even when the user comes back.
     */
    val ownsCreation: Boolean get() = currentOwner() && submittedSelection()

    /** Stops a creation's next stage once another account or runtime took over. */
    fun ensureOwnsCreation() {
        if (!ownsCreation) throw CancellationException("Group creation owner was replaced")
    }

    /** Runs one stage of a creation, which leaving the screen does not stop but an account change does. */
    suspend fun <T> creationValue(load: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureOwnsCreation()
        val value = load()
        currentCoroutineContext().ensureActive()
        ensureOwnsCreation()
        return value
    }

    /** Ends the screen's right to act or open the group. A creation it started continues for its account. */
    fun dispose() {
        active = false
    }

    /** Stops the next stage before it can resolve a different account's native owner. */
    fun ensureCurrent() {
        if (!isCurrent()) throw CancellationException("Group creation screen was replaced")
    }

    /** Rejects non-cooperative late values as well as operations that have not started yet. */
    suspend fun <T> currentValue(load: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureCurrent()
        val value = load()
        currentCoroutineContext().ensureActive()
        ensureCurrent()
        return value
    }
}

/** Loads the committed chat row, with a full details read for recovered creates. */
internal suspend fun loadCreatedGroupForOwner(
    appState: WhiteNoiseAppState,
    accountRef: String,
    groupIdHex: String,
    owner: GroupCreationSession,
): Pair<ChatListItem, List<String>> {
    owner.ensureOwnsCreation()
    val accountHex = appState.accounts.firstOrNull { it.label == accountRef }?.accountIdHex
    // The conversation loads its full roster after opening from this committed row.
    owner.createdRow?.takeIf { it.groupIdHex == groupIdHex }?.let { row ->
        return chatListItemFromProjection(row = row, activeAccountIdHex = accountHex) to emptyList()
    }
    appState.markChatCreateOpenStage(ChatCreateOpenTiming.STAGE_AUTHORITATIVE_READ_START)
    val details =
        appState.marmotIo(MarmotTraceSection.CREATED_GROUP_DETAILS) {
            owner.ensureOwnsCreation()
            groupDetails(accountRef, groupIdHex)
        }
    owner.ensureOwnsCreation()
    appState.markChatCreateOpenStage(ChatCreateOpenTiming.STAGE_AUTHORITATIVE_READ_RETURN)
    return chatListItemFromAuthoritativeGroupDetails(details, accountHex) to details.members.map { it.memberIdHex }
}
