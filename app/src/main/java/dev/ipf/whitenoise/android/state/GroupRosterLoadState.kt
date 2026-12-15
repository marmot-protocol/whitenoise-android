package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.GroupCommitDeliveryFfi
import dev.ipf.marmotkit.GroupCommitRefusedRelayFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.ReplyMediaKind
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import kotlinx.coroutines.CompletableDeferred

internal enum class GroupRosterLoadState {
    LOADING,
    READY,
    FAILED,
    INCONSISTENT,
}

internal enum class GroupRosterRefreshEvent {
    STARTED,
    SUCCEEDED,
    FAILED,
    INCONSISTENT,
}

internal fun reduceGroupRosterLoadState(
    current: GroupRosterLoadState,
    event: GroupRosterRefreshEvent,
): GroupRosterLoadState =
    when (event) {
        GroupRosterRefreshEvent.STARTED ->
            if (current == GroupRosterLoadState.READY) {
                current
            } else {
                GroupRosterLoadState.LOADING
            }
        GroupRosterRefreshEvent.SUCCEEDED -> GroupRosterLoadState.READY
        GroupRosterRefreshEvent.FAILED ->
            if (current == GroupRosterLoadState.READY) {
                current
            } else {
                GroupRosterLoadState.FAILED
            }
        GroupRosterRefreshEvent.INCONSISTENT -> GroupRosterLoadState.INCONSISTENT
    }

internal fun restoreGroupRosterLoadStateAfterCancellation(
    previous: GroupRosterLoadState,
    current: GroupRosterLoadState,
): GroupRosterLoadState =
    if (current != GroupRosterLoadState.LOADING) {
        current
    } else {
        previous.takeUnless { it == GroupRosterLoadState.LOADING } ?: GroupRosterLoadState.FAILED
    }

internal class GroupRosterLoadTracker(
    initial: GroupRosterLoadState,
) {
    var state by mutableStateOf(initial)
        private set

    private var lastSettledState =
        initial.takeUnless { it == GroupRosterLoadState.LOADING }
            ?: GroupRosterLoadState.FAILED

    fun transition(event: GroupRosterRefreshEvent) {
        state = reduceGroupRosterLoadState(state, event)
        if (state != GroupRosterLoadState.LOADING) {
            lastSettledState = state
        }
    }

    fun restoreAfterCancellation() {
        state =
            restoreGroupRosterLoadStateAfterCancellation(
                previous = lastSettledState,
                current = state,
            )
    }
}

internal data class AppliedGroupDetails(
    val group: AppGroupRecordFfi,
    val members: List<AppGroupMemberRecordFfi>,
)

internal enum class GroupRosterInvariant {
    GROUP_ID_MISMATCH,
    EMPTY_JOINED_ROSTER,
    LOCAL_MEMBER_MISSING,
    MEMBER_COUNT_MISMATCH,
}

internal data class GroupRosterResolution(
    val applied: AppliedGroupDetails,
    val invariant: GroupRosterInvariant?,
    val uniqueMemberCount: Int,
    val mlsMemberCount: UInt,
    val containsLocalMember: Boolean,
)

internal fun applyAuthoritativeGroupDetails(details: GroupDetailsFfi): AppliedGroupDetails =
    AppliedGroupDetails(
        group = details.group,
        members = distinctMemberRecords(details.members),
    )

internal fun resolveAuthoritativeGroupRoster(
    details: GroupDetailsFfi,
    activeAccountIdHex: String?,
): GroupRosterResolution =
    buildGroupRosterResolution(
        applied = applyAuthoritativeGroupDetails(details),
        members = details.members,
        activeAccountIdHex = activeAccountIdHex,
        matchesCurrentGroup = true,
        observedMemberCount = details.members.size.toLong(),
        mlsMemberCount = details.mlsState.memberCount,
    )

/** Convert the lightweight MDK roster projection without a second details read. */
internal fun applyAuthoritativeGroupRoster(
    currentGroup: AppGroupRecordFfi,
    roster: GroupRosterFfi,
): AppliedGroupDetails =
    AppliedGroupDetails(
        group =
            currentGroup.copy(
                admins = roster.members.filter { it.isAdmin }.map { it.memberIdHex },
                selfMembership = roster.selfMembership,
                unrecoverable = roster.lifecycleState == GroupLifecycleStateFfi.UNRECOVERABLE,
                disbanded = roster.lifecycleState == GroupLifecycleStateFfi.DISBANDED,
                reinitialized =
                    currentGroup.reinitialized || roster.lifecycleState == GroupLifecycleStateFfi.REINITIALIZED,
            ),
        members = distinctMemberRecords(roster.members),
    )

internal fun resolveAuthoritativeGroupRoster(
    currentGroup: AppGroupRecordFfi,
    roster: GroupRosterFfi,
    activeAccountIdHex: String?,
): GroupRosterResolution {
    val applied = applyAuthoritativeGroupRoster(currentGroup, roster)
    val matchesCurrentGroup =
        currentGroup.groupIdHex.trim().equals(roster.groupIdHex.trim(), ignoreCase = true)
    return buildGroupRosterResolution(
        applied = applied,
        members = roster.members,
        activeAccountIdHex = activeAccountIdHex,
        matchesCurrentGroup = matchesCurrentGroup,
        observedMemberCount = GroupProjector.uniqueMemberCount(applied.members).toLong(),
        mlsMemberCount = roster.memberCount,
    )
}

private fun distinctMemberRecords(members: List<GroupMemberDetailsFfi>): List<AppGroupMemberRecordFfi> =
    GroupProjector.identityDistinctMembers(
        members.map { member ->
            AppGroupMemberRecordFfi(
                memberIdHex = member.memberIdHex,
                account = member.account,
                local = member.local,
            )
        },
    )

@Suppress("LongParameterList")
private fun buildGroupRosterResolution(
    applied: AppliedGroupDetails,
    members: List<GroupMemberDetailsFfi>,
    activeAccountIdHex: String?,
    matchesCurrentGroup: Boolean,
    observedMemberCount: Long,
    mlsMemberCount: UInt,
): GroupRosterResolution {
    val uniqueMemberCount = GroupProjector.uniqueMemberCount(applied.members)
    val containsLocalMember =
        members.any { member ->
            member.isSelf ||
                activeAccountIdHex?.let { accountId ->
                    member.memberIdHex.equals(accountId, ignoreCase = true)
                } == true
        }
    val activeJoinedGroup =
        applied.group.selfMembership == SelfMembershipFfi.MEMBER &&
            !applied.group.pendingConfirmation
    val invariant =
        when {
            !matchesCurrentGroup -> GroupRosterInvariant.GROUP_ID_MISMATCH
            !activeJoinedGroup -> null
            uniqueMemberCount == 0 -> GroupRosterInvariant.EMPTY_JOINED_ROSTER
            !containsLocalMember -> GroupRosterInvariant.LOCAL_MEMBER_MISSING
            observedMemberCount != mlsMemberCount.toLong() -> GroupRosterInvariant.MEMBER_COUNT_MISMATCH
            else -> null
        }
    return GroupRosterResolution(
        applied = applied,
        invariant = invariant,
        uniqueMemberCount = uniqueMemberCount,
        mlsMemberCount = mlsMemberCount,
        containsLocalMember = containsLocalMember,
    )
}

/** A newer canonical group observation invalidated the captured roster read. */
internal class SupersededGroupRosterRead : Exception()

/**
 * Relays that refused one of the user's confirmed changes to this chat for good, as MDK reports them through
 * `groupCommitDelivery`, and the user's dismissal. MDK keeps the refusal across restarts until it is acknowledged,
 * and blocks further group changes meanwhile.
 */
internal class GroupCommitRefusalState {
    /** The refusing relays from the latest successful read, a failed read keeps the previous answer. */
    var refusedRelays by mutableStateOf<List<GroupCommitRefusedRelayFfi>>(emptyList())
        internal set

    /** Whether the user's dismissal is running. */
    var dismissing by mutableStateOf(false)
        internal set

    /** Why the latest dismissal failed, as a localized message, or null. */
    @get:StringRes
    var dismissFailure by mutableStateOf<Int?>(null)
        internal set

    /** Test seam for MDK's commit-delivery read, null reads through the runtime. */
    internal var deliveryReader: (suspend (String, String) -> GroupCommitDeliveryFfi?)? = null

    /** Test seam for MDK's acknowledgement of the refusal, null acknowledges through the runtime. */
    internal var acknowledger: (suspend (String, String) -> Boolean)? = null
}

/**
 * Receipt/application acknowledgements for one bounded subscription attempt.
 * No message data is retained here. Foreground work captures only the already
 * received tail; later arrivals cannot extend its presentation wait.
 * The existing bounded receive channel and single sequential apply pump bound
 * outstanding receipts; settlement removes each batch before consuming another.
 */
internal class ConversationTimelineHandoff {
    private val pending = linkedSetOf<CompletableDeferred<Boolean>>()
    private var closed = false

    /** Registers a local receipt before its page crosses back to the main dispatcher. */
    @Synchronized
    fun received(): CompletableDeferred<Boolean> =
        CompletableDeferred<Boolean>().also { ticket ->
            if (closed) ticket.complete(false) else pending.add(ticket)
        }

    /** Captures the current local handoff without starting a native read or waiting for a future receipt. */
    @Synchronized
    fun pendingAtForeground(): CompletableDeferred<Boolean>? = pending.lastOrNull()

    /** Settles a batch only after the actual commit callback or explicit supersession. */
    @Synchronized
    fun settled(
        tickets: List<CompletableDeferred<Boolean>>,
        applied: Boolean,
    ) {
        tickets.forEach { ticket ->
            if (pending.remove(ticket)) ticket.complete(applied)
        }
    }

    /** Retirement wakes every waiter without admitting an uncommitted or replacement-owner page. */
    @Synchronized
    fun close() {
        closed = true
        pending.forEach { it.complete(false) }
        pending.clear()
    }
}

/** Live reads from the current app-state owner; this adapter stores no protocol data. */
@Suppress("TooManyFunctions") // One bounded read adapter avoids a callback class per cold-path dependency.
internal interface NotificationContentSource {
    /** Reads the account-scoped local contact alias. */
    fun contactNickname(
        accountRef: String?,
        accountIdHex: String,
    ): String?

    /** Reads the persisted display name through the existing off-main binding. */
    suspend fun readDisplayName(accountIdHex: String): String?

    /** Reads the current notification payload hint. */
    fun displayNameHint(accountIdHex: String): String?

    /** Returns the existing shortened identity fallback. */
    fun cachedShortNpub(accountIdHex: String): String

    /** Reads already hydrated profile presentation under its owner's lock. */
    fun hydratedDisplayName(accountIdHex: String): String?

    /** Schedules profile hydration only when the caller permits remote work. */
    fun requestProfile(accountIdHex: String)

    /** Decodes an identity through the existing binding boundary. */
    suspend fun accountIdHex(bech32: String): String?

    /** Parses message content through the canonical Markdown binding. */
    suspend fun parseMarkdown(raw: String): MarkdownDocumentFfi

    /** Finds the recipient identity from the owner's current accounts. */
    fun recipientAccountIdHex(ref: String): String?

    /** Reads the exact stored timeline record for this account and update. */
    suspend fun timelineRecord(update: NotificationUpdateFfi): TimelineMessageRecordFfi?

    /** Reads authoritative group membership for this account and conversation. */
    suspend fun groupMembers(update: NotificationUpdateFfi): List<AppGroupMemberRecordFfi>

    /** Reads whether the stored chat row identifies this conversation as direct. */
    suspend fun isDirectConversation(update: NotificationUpdateFfi): Boolean = false

    /** Classifies media from the exact stored message. */
    suspend fun mediaKind(update: NotificationUpdateFfi): ReplyMediaKind

    /** Returns current signing-account identities for conversation-specific recipient relevance. */
    fun signedInAccountIds(): Set<String>
}

/** MDK confirmed the discard, but this account still needs a fresh KeyPackage before pairing. */
internal class DeviceRepairPublicationFailed(
    cause: Throwable,
) : Exception(cause)

/** Only a new explicit Repair decision can resolve an uncertain destructive native call. */
internal class DeviceRepairConfirmationRequired(
    cause: Throwable? = null,
) : Exception(cause)

/**
 * Completes an explicitly confirmed repair across screen and process lifetimes. Callers hold account lifetime
 * on native IO. A saved true means the discard outcome is unknown, false means only publication is due.
 */
internal class DeviceLinkRepair(
    private val preferences: SharedPreferences,
    accountIdHex: String,
) {
    private val key = DeviceLinkOffers.REPAIR_PREFIX + accountIdHex.trim().lowercase(java.util.Locale.ROOT)

    /** Show Repair for an uncertain outcome even when MDK's current group is healthy. */
    val needsConfirmation: Boolean
        get() = preferences.getBoolean(key, false)

    /** Only call from the destructive Repair confirmation. A normal pairing attempt can never discard a group. */
    suspend fun reset(
        discard: suspend () -> Unit,
        rotate: suspend () -> Unit,
    ) {
        if (!preferences.contains(key) || needsConfirmation) confirmDiscard(discard)
        runCatchingCancellable { publishIfPending(rotate) }.getOrElse { throw DeviceRepairPublicationFailed(it) }
    }

    /** A lost reply keeps the uncertainty durable. Only MDK's authoritative discard or absence advances the receipt. */
    private suspend fun confirmDiscard(discard: suspend () -> Unit) {
        val retry = needsConfirmation
        save(uncertain = true)
        val failure = runCatchingCancellable { discard() }.exceptionOrNull()
        if (failure != null) {
            val refusal = deviceGroupRefusal(failure)
            if (refusal == null) throw DeviceRepairConfirmationRequired(failure)
            if (!retry || refusal != "no_device_group") {
                if (!retry) clear()
                throw failure
            }
        }
        save(uncertain = false)
    }

    /** Every new pairing completes owed publication and refuses an uncertain discard until the user confirms Repair. */
    suspend fun start(
        rotate: suspend () -> Unit,
        pair: suspend () -> DeviceLinkSnapshotFfi,
    ): DeviceLinkSnapshotFfi {
        publishIfPending(rotate)
        return pair()
    }

    private suspend fun publishIfPending(rotate: suspend () -> Unit) {
        if (needsConfirmation) throw DeviceRepairConfirmationRequired()
        if (!preferences.contains(key)) return
        rotate()
        clear()
    }

    private fun save(uncertain: Boolean) {
        check(preferences.edit().putBoolean(key, uncertain).commit()) { "Could not record link repair stage" }
    }

    private fun clear() {
        check(preferences.edit().remove(key).commit()) { "Could not finish link repair" }
    }
}

/** How many of a sender's newest messages in a chat are read to see whether it has sent an agent item. */
private const val AGENT_PROBE_ROWS = 50u

/** A sender that has not sent an agent item is checked again after this long, so a new agent is noticed. */
private const val NOT_AN_AGENT_RECHECK_MILLIS = 2 * 60 * 1000L

private const val MAX_REMEMBERED_SENDERS = 256

/**
 * Whether a chat member is an AI agent: it has sent an agent item (a session, turn or tool row) in that chat. The
 * answer comes from stored messages, never from a name, an emoji or the words of a reply. An agent stays one for
 * the life of the process; a member that is not yet one is looked at again after [NOT_AN_AGENT_RECHECK_MILLIS].
 */
internal class AgentSenderClassifier(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val onAgent: (account: String, group: String, sender: String) -> Unit = { _, _, _ -> },
) {
    private val agents = LinkedHashSet<String>()
    private val checkedAt = LinkedHashMap<String, Long>()

    /** [probe] reads the stored messages once; a failed read counts as not an agent and is not remembered. */
    suspend fun isAgent(
        account: String,
        group: String,
        sender: String,
        probe: suspend () -> Boolean?,
    ): Boolean {
        val key = keyOf(account, group, sender)
        val now = nowMillis()
        val known =
            synchronized(this) {
                when {
                    key in agents -> true
                    checkedAt[key]?.let { now - it < NOT_AN_AGENT_RECHECK_MILLIS } == true -> false
                    else -> null
                }
            }
        val found = known ?: probe()?.also { record(account, group, sender, it, now) }
        return found ?: false
    }

    private fun keyOf(
        account: String,
        group: String,
        sender: String,
    ) = "$account|$group|${sender.lowercase()}"

    private fun record(
        account: String,
        group: String,
        sender: String,
        found: Boolean,
        now: Long,
    ) {
        val key = keyOf(account, group, sender)
        synchronized(this) {
            if (found) {
                agents += key
                onAgent(account, group, sender)
                checkedAt.remove(key)
            } else {
                checkedAt[key] = now
            }
            while (agents.size > MAX_REMEMBERED_SENDERS) agents.remove(agents.first())
            while (checkedAt.size > MAX_REMEMBERED_SENDERS) checkedAt.remove(checkedAt.keys.first())
        }
    }
}

/** True when [sender]'s newest stored messages in [group] include an agent item that is not deleted. */
internal fun hasAgentItems(
    group: String,
    sender: String,
    read: (TimelineMessageQueryFfi) -> TimelinePageFfi,
): Boolean =
    read(
        TimelineMessageQueryFfi
            .page(group, null, null, null, null, null, AGENT_PROBE_ROWS)
            .copy(sender = sender),
    ).messages.any { it.agentItem != null && !it.deleted && it.invalidationStatus == null }

private val agentSenders = AgentSenderClassifier(onAgent = AgentSenderRegistry::remember)

/**
 * Returns [update] unchanged after remembering the sender of a plain chat message when it is an AI agent, so the
 * message is posted on the quiet Agent replies channel. MDK classifies only its legacy agent events; an agent's
 * final answer arrives as an ordinary message. A reaction, a message from the user or a failed read leaves the
 * routing alone, so nothing is hidden by mistake.
 */
internal suspend fun WhiteNoiseAppState.rememberAgentSender(update: NotificationUpdateFfi): NotificationUpdateFfi {
    val sender = update.sender.accountIdHex.trim()
    val plainMessage =
        update.trigger == NotificationTriggerFfi.NEW_MESSAGE &&
            !update.isFromSelf &&
            !LocalNotificationFormatter.isReaction(update)
    if (!plainMessage || sender.isEmpty()) return update
    val isAgent =
        agentSenders.isAgent(update.accountRef, update.groupIdHex, sender) {
            runCatchingCancellable {
                marmotIo { hasAgentItems(update.groupIdHex, sender) { timelineMessages(update.accountRef, it) } }
            }.getOrNull()
        }
    if (isAgent) {
        rememberKnownAgent(update.accountRef, sender)
    }
    return update
}
