package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ConversationParticipationFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import kotlinx.coroutines.channels.Channel
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

/** The step of a native cancellation that fails. Everything before it is already saved. */
internal enum class CancelBreak {
    /** Nothing was saved, so the leave is still there. */
    BEFORE_THE_LEAVE_IS_CLEARED,

    /** The leave is gone, but the account still reads as LEFT until MarmotKit opens the account again. */
    BEFORE_THE_MEMBERSHIP_IS_WRITTEN,

    /** The cancellation is complete, only its answer is lost. */
    BEFORE_THE_ANSWER_ARRIVES,
}

/**
 * One group of three as the pinned MarmotKit reports it while this account's leave is blocked. The group stream and
 * the conversation window carry the leave. The details snapshot carries only the membership, so it reads like a
 * finished departure: a published leave already reads as LEFT although the account is still among the members. A leave
 * that never went out ([leavePublished] is false) is recorded all the same, and leaves the account a member.
 */
internal class BlockedLeaveEngine(
    @Volatile private var blocked: Boolean,
    private val leavePublished: Boolean = true,
) {
    private val groupUpdates = Channel<AppGroupRecordFfi>(Channel.UNLIMITED)
    private val windowUpdates = Channel<TimelinePageFfi>(Channel.UNLIMITED)
    private var sequence = 1uL

    /** False models the first window of an opening chat, which withholds every permission until MDK is live. */
    @Volatile private var windowIsLive = true

    /** The membership that MarmotKit wrote down, which is what every read returns. */
    @Volatile private var membership =
        if (blocked && leavePublished) SelfMembershipFfi.LEFT else SelfMembershipFfi.MEMBER

    @Volatile private var installed = window()

    /** The sidecar of the newest window. */
    val frame: ConversationWindowFrame get() = installed.frame

    /** Thrown by every details read while set. */
    @Volatile var detailsFailure: Throwable? = null

    /** False keeps the streams silent after a cancellation, so the last window still offers one. */
    @Volatile var announcesCancellation = true

    /** Runs before every details read. */
    @Volatile var beforeDetails: suspend () -> Unit = {}

    /** Where the next cancellations break off with an error. Null lets them succeed. */
    @Volatile var cancelBreaksOff: CancelBreak? = null

    /** The account and group of every native cancellation, also of those that return an error. */
    val cancellations = CopyOnWriteArrayList<Pair<String, String>>()

    /** The streams an open conversation reads. */
    val subscriptions =
        ConversationLiveSubscriptions(
            openTimeline = { _, _, _ -> WindowHandle() },
            openGroupState = { _, _ -> GroupHandle() },
        )

    /** A runtime that answers `cancelLeave` and refuses every other native call. */
    val runtime: AppMarmotRuntime
        get() =
            AppMarmotRuntime(
                rootPath = "blocked-leave-test",
                marmot =
                    Proxy.newProxyInstance(
                        MarmotInterface::class.java.classLoader,
                        arrayOf(MarmotInterface::class.java),
                    ) { _, method, arguments ->
                        check(method.name == "cancelLeave") { "unexpected native call ${method.name}" }
                        cancel(arguments[0] as String, arguments[1] as String)
                    } as MarmotInterface,
            )

    /** The other admin steps down first, which blocks this account's leave. */
    fun block() {
        blocked = true
        if (leavePublished) membership = SelfMembershipFfi.LEFT
        announce()
    }

    /** The leave is cancelled on MarmotKit's side, without a word on the streams. */
    fun endLeave() {
        blocked = false
        membership = SelfMembershipFfi.MEMBER
    }

    /** Opening the account again repairs a membership whose write failed, and tells the streams. */
    fun reopenAccount() {
        if (!blocked) membership = SelfMembershipFfi.MEMBER
        announce()
    }

    /** Opens the conversation the way the app does, and waits for its first window. */
    fun openConversation(): ConversationController {
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(subscriptions, marmotRuntime = runtime),
                initialGroup = group(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> roster() },
                groupSnapshotReader = { _, _ -> details() },
                startOnConstruction = true,
            )
        awaitConversationCondition { !controller.isLoading && controller.window.frame != null }
        return controller
    }

    /** Lets the chat open on a window that withholds every permission, which a real one does before MDK is live. */
    fun withholdPermissions() {
        windowIsLive = false
        installed = window()
    }

    /** Replaces the withheld window with a live one. */
    fun goLive() {
        windowIsLive = true
        announce()
    }

    /** The group record as the stream delivers it, with the leave. */
    fun group(): AppGroupRecordFfi =
        conversationTimelineTestGroup().copy(
            selfMembership = membership,
            leaveRequestPending = blocked,
            leaveRequestedAtMs = if (blocked) 1uL else null,
            leaveBlocked = blocked,
        )

    /** The details snapshot, whose record and capabilities say nothing about the leave. */
    suspend fun details(): GroupConversationSnapshotFfi {
        beforeDetails()
        detailsFailure?.let { throw it }
        val snapshot = groupConversationSnapshotFixture("Timeline group", admin = true)
        return snapshot.copy(
            details =
                snapshot.details.copy(
                    group = snapshot.details.group.copy(selfMembership = membership),
                    members = members(),
                    mlsState = snapshot.details.mlsState.copy(memberCount = MEMBER_COUNT),
                ),
        )
    }

    /** The member list, which keeps this account for as long as the leave is blocked. */
    fun roster(): GroupRosterFfi =
        conversationTimelineGroupRoster().copy(
            members = members(),
            memberCount = MEMBER_COUNT,
            selfMembership = membership,
        )

    /**
     * Records the call, clears the leave, makes the account a member again and tells the streams, in MarmotKit's order.
     * An error after a step keeps what the steps before it wrote. A leave that is not blocked is refused.
     */
    private fun cancel(
        account: String,
        groupIdHex: String,
    ) {
        cancellations += account to groupIdHex
        check(blocked) { "LeaveNotBlocked" }
        check(cancelBreaksOff != CancelBreak.BEFORE_THE_LEAVE_IS_CLEARED) { "native storage unavailable" }
        blocked = false
        check(cancelBreaksOff != CancelBreak.BEFORE_THE_MEMBERSHIP_IS_WRITTEN) { "native storage unavailable" }
        membership = SelfMembershipFfi.MEMBER
        if (announcesCancellation) announce()
        check(cancelBreaksOff != CancelBreak.BEFORE_THE_ANSWER_ARRIVES) { "native response lost" }
    }

    /** Advance the handle while the timeline batch still holds the previous presentation. */
    fun queueLeavingFrame() {
        check(blocked)
        sequence += 1uL
        installed = window()
    }

    /** Delivers the current state on both streams, the group record first. */
    private fun announce() {
        sequence += 1uL
        installed = window()
        groupUpdates.trySend(group())
        windowUpdates.trySend(installed.page)
    }

    /** This account, the former admin and one more member. */
    private fun members(): List<GroupMemberDetailsFfi> {
        val self = conversationTimelineGroupRoster().members.single()
        return listOf(self) +
            listOf("cc", "dd").map { byte ->
                self.copy(
                    memberIdHex = byte.repeat(MEMBER_ID_BYTES),
                    account = null,
                    local = false,
                    isAdmin = false,
                    isSelf = false,
                )
            }
    }

    /** The window at the current sequence. Its page never changes, only its header does. */
    private fun window(): InstalledConversationWindow {
        val frame = MarmotWindowTestFakes.conversationFrame("Timeline group")
        val capabilities =
            frame.header.capabilities.copy(
                participation =
                    if (blocked) ConversationParticipationFfi.LEAVING else ConversationParticipationFfi.ACTIVE,
                canSend = windowIsLive && !blocked,
                canLeave = windowIsLive && !blocked,
                canCancelLeave = windowIsLive && blocked,
            )
        return InstalledConversationWindow(
            page = emptyTimelinePage(),
            frame =
                frame.copy(
                    revision = ConversationWindowRevisionFfi("test", sequence),
                    header = frame.header.copy(capabilities = capabilities),
                ),
        )
    }

    /** Installs each replacement before streaming it, as MarmotKit's window handle does. */
    private inner class WindowHandle : ConversationTimelineSubscriptionHandle {
        /** The installed page doubles as the opening snapshot. */
        override fun snapshot(): TimelinePageFfi = installed.page

        /** Delivers the next replacement, or ends the stream once the chat is closed. */
        override suspend fun nextWindow(): TimelinePageFfi? = windowUpdates.receiveCatching().getOrNull()

        /** There is no older page. */
        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = Advanced(installed.page)

        /** There is no newer page. */
        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = Advanced(installed.page)

        /** The newest window, with the header that carries the offer. */
        override fun latestInstalledWindow(): InstalledConversationWindow = installed

        /** Ends the window stream. */
        override fun close() {
            windowUpdates.close()
        }
    }

    /** Streams the group record for as long as the conversation is open. */
    private inner class GroupHandle : ConversationGroupStateSubscriptionHandle {
        /** The record the chat opens with. */
        override fun snapshot(): AppGroupRecordFfi = group()

        /** Delivers the next record, or ends the stream once the chat is closed. */
        override suspend fun next(): AppGroupRecordFfi? = groupUpdates.receiveCatching().getOrNull()

        /** Ends the group stream. */
        override fun close() {
            groupUpdates.close()
        }
    }

    private companion object {
        const val MEMBER_COUNT = 3u
        const val MEMBER_ID_BYTES = 32
    }
}
