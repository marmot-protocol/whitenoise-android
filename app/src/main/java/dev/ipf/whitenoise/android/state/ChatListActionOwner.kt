package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateMapOf
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListMessagePreviewFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.core.IdentityEntryInput
import kotlinx.coroutines.Job

/** Captures the presentation owner before an asynchronous row action is admitted. */
internal data class ChatListActionOwner(
    val accountRef: String,
    val bindEpoch: Long,
    val runtimeGeneration: Int,
    val activeAccountRef: String?,
    val presentationIsCurrent: () -> Boolean = { true },
)

internal const val CHAT_LIST_BATCH_STEP_TIMEOUT_MS = 30_000L

/** Explicit commands: a mixed selection never becomes a series of toggles. */
internal enum class ChatListBatchCommand { READ, UNREAD, MUTE, UNMUTE, PIN, UNPIN, ARCHIVE, RESTORE, EXCLUDE_FOLDER }

internal enum class ChatListBatchOutcome { CHANGED, SATISFIED, SKIPPED, FAILED, NOT_STARTED, UNCONFIRMED }

internal data class ChatListBatchResult(
    val outcomes: Map<String, ChatListBatchOutcome>,
    val attemptedIds: Set<String> = emptySet(),
) {
    /** Merge only returned target outcomes; a refused attempt never erases previous evidence. */
    fun withAttempt(attempt: ChatListBatchResult?): ChatListBatchResult =
        if (attempt == null) {
            this
        } else {
            ChatListBatchResult(outcomes + attempt.outcomes, attemptedIds + attempt.attemptedIds)
        }

    val changed get() = outcomes.values.count { it == ChatListBatchOutcome.CHANGED }
    val satisfied get() = outcomes.values.count { it == ChatListBatchOutcome.SATISFIED }
    val skipped get() = outcomes.values.count { it == ChatListBatchOutcome.SKIPPED }
    val failed get() = outcomes.values.count { it == ChatListBatchOutcome.FAILED }
    val unconfirmed get() = outcomes.values.count { it == ChatListBatchOutcome.UNCONFIRMED }
    val notStarted get() = outcomes.values.count { it == ChatListBatchOutcome.NOT_STARTED }
    val retryIds get() = outcomes.filterValues { it == ChatListBatchOutcome.FAILED }.keys.toList()

    /** Ineligible targets finish silently; only failed, unknown or unstarted work retains recovery. */
    val needsRecovery get() = failed + unconfirmed + notStarted > 0
}

/** Classifies the latest native row before attempting a transition. Native remains the authority. */
@Suppress("CyclomaticComplexMethod") // Exhaustive table pairs native desired-state and action-capability flags.
internal fun chatListBatchDisposition(
    row: PresentedChatRowFfi,
    command: ChatListBatchCommand,
): ChatListBatchOutcome? {
    val state = row.row
    val satisfied =
        when (command) {
            ChatListBatchCommand.READ -> !state.hasUnread && !state.manuallyMarkedUnread
            ChatListBatchCommand.UNREAD -> state.hasUnread || state.manuallyMarkedUnread
            ChatListBatchCommand.MUTE -> state.muted
            ChatListBatchCommand.UNMUTE -> !state.muted
            ChatListBatchCommand.PIN -> state.pinned
            ChatListBatchCommand.UNPIN -> !state.pinned
            ChatListBatchCommand.ARCHIVE -> state.archived
            ChatListBatchCommand.RESTORE -> !state.archived
            ChatListBatchCommand.EXCLUDE_FOLDER -> false
        }
    if (satisfied) return ChatListBatchOutcome.SATISFIED
    val actions = row.actions
    val allowed =
        when (command) {
            ChatListBatchCommand.READ -> actions.canMarkRead
            ChatListBatchCommand.UNREAD -> actions.canMarkUnread
            ChatListBatchCommand.MUTE -> actions.canMute
            ChatListBatchCommand.UNMUTE -> actions.canUnmute
            ChatListBatchCommand.PIN -> !state.archived && actions.canPin
            ChatListBatchCommand.UNPIN -> actions.canUnpin
            ChatListBatchCommand.ARCHIVE -> actions.canArchive
            ChatListBatchCommand.RESTORE -> actions.canRestore
            ChatListBatchCommand.EXCLUDE_FOLDER -> true
        }
    return if (allowed) null else ChatListBatchOutcome.SKIPPED
}

/** Each selected contiguous run crosses one neighbour; both relative orders remain stable. */
internal fun moveSelectedPinnedChats(
    order: List<String>,
    selected: Set<String>,
    delta: Int,
): List<String> {
    require(delta == -1 || delta == 1)
    val ids = order.toMutableList()
    val selectedKeys = selected.map { it.lowercase(java.util.Locale.ROOT) }.toSet()

    fun isSelected(id: String) = id.lowercase(java.util.Locale.ROOT) in selectedKeys
    val indices = if (delta < 0) 1..ids.lastIndex else (ids.lastIndex - 1 downTo 0)
    for (index in indices) {
        val next = index + delta
        if (isSelected(ids[index]) && !isSelected(ids[next])) {
            val previous = ids[next]
            ids[next] = ids[index]
            ids[index] = previous
        }
    }
    return ids
}

internal enum class ChatListPinMoveResult { MOVED, UNCHANGED, UNAVAILABLE, UNCONFIRMED }

/** Whether [WhiteNoiseAppState.importIdentity] may call the engine — direct import is nsec-only. */
internal fun permitsDirectIdentityImport(trimmed: String): Boolean {
    val kind = IdentityEntryInput.classify(trimmed)
    return kind == IdentityEntryInput.Kind.SecretKey
}

/**
 * How a direct nsec sign-in ended. The engine's account-setup states are kept
 * apart because each one calls for a different thing from the user: two are
 * resumable by signing in again, one says the account was never in the state
 * recovery applies to, and one needs explicit consent before anything rotates.
 */
internal sealed interface IdentityImportOutcome {
    /** The identity reached ordinary account activation. */
    data object Success : IdentityImportOutcome

    /** Identity accepted; explicit setup routing replaces immediate activation. */
    data object SetupStarted : IdentityImportOutcome

    /** Input the engine was never asked about, or a failure with no typed meaning. */
    data object Failed : IdentityImportOutcome

    /** Durable account setup can be resumed by retrying the same sign-in. */
    data object SetupRetryRequired : IdentityImportOutcome

    /** A recoverable KeyPackage setup state exists, so retry rather than reset. */
    data object SetupKeyPackageRecoveryAvailable : IdentityImportOutcome

    /** The account was not in the incomplete-setup state the reset applies to. */
    data object SetupResetNotApplicable : IdentityImportOutcome

    /**
     * Local evidence cannot prove a previously signed KeyPackage was never
     * exposed, so the engine forbids rotation until the host passes an explicit
     * acknowledgement.
     */
    data object SetupRecoveryRequired : IdentityImportOutcome

    /** Another of the account's devices unlinked this one, so the saved profile must be removed before it signs in. */
    data class Unlinked(
        val accountRef: String,
    ) : IdentityImportOutcome
}

/**
 * The two engine login entry points behind a direct nsec sign-in. Injectable so
 * a test can count them: which binding a sign-in reaches is the consent
 * guarantee, and a source-text guard cannot see a bypass routed through some
 * other wrapper.
 */
internal interface IdentityLoginCalls {
    /** Tests may supply the identity-only result before exercising legacy recovery. */
    suspend fun beginOnboarding(nsec: String): OnboardingSnapshotFfi? = null

    /** Runs legacy login only after staged setup declines ownership of the account. */
    suspend fun login(
        nsec: String,
        relays: List<String>,
        keyPackageRelays: List<String>,
    ): AccountSummaryFfi

    /** Retries legacy setup recovery with the caller’s explicit orphan acknowledgment. */
    suspend fun loginRecoveringIncompleteSetup(
        nsec: String,
        relays: List<String>,
        keyPackageRelays: List<String>,
        acknowledgePossibleKeyPackageOrphan: Boolean,
    ): AccountSummaryFfi
}

/** Keeps recovery-requiring engine failures distinct from ordinary sign-in errors. */
internal fun identityImportOutcome(error: Throwable): IdentityImportOutcome =
    when (error) {
        is MarmotKitException.AccountSetupRetryRequired -> IdentityImportOutcome.SetupRetryRequired
        is MarmotKitException.AccountSetupKeyPackageRecoveryAvailable ->
            IdentityImportOutcome.SetupKeyPackageRecoveryAvailable
        is MarmotKitException.AccountSetupResetNotApplicable -> IdentityImportOutcome.SetupResetNotApplicable
        is MarmotKitException.AccountSetupRecoveryRequired -> IdentityImportOutcome.SetupRecoveryRequired
        is MarmotKitException.AccountUnlinked -> IdentityImportOutcome.Unlinked(error.accountRef)
        else -> IdentityImportOutcome.Failed
    }

/** One optimistic preview plus the acceptance order it must retain through reconciliation. */
internal data class OptimisticChatListPreviewEntry(
    val preview: ChatListMessagePreviewFfi,
    val activitySequence: ULong,
    val confirmedMessageIdHex: String? = null,
    val pendingAuthoritativeRow: ChatListRowFfi? = null,
)

/** Mutable per-row reconciliation state; its baseline remains authoritative engine data. */
internal data class OptimisticChatListPreviewState(
    var baselineRow: ChatListRowFfi,
    var baselineActivitySequence: ULong,
    val entries: LinkedHashMap<String, OptimisticChatListPreviewEntry> = linkedMapOf(),
    val reservedActivitySequenceById: LinkedHashMap<String, ULong> = linkedMapOf(),
    var failedFallbackEntry: OptimisticChatListPreviewEntry? = null,
    val confirmedActivitySequenceById: LinkedHashMap<String, ULong> = linkedMapOf(),
    val baselineActivitySequenceByLastMessage: LinkedHashMap<ChatListLastMessageActivity, ULong> = linkedMapOf(),
) {
    /** Deep-copies mutable maps so controller handoff never aliases the outgoing owner. */
    internal fun snapshot(): OptimisticChatListPreviewState =
        copy(
            entries = LinkedHashMap(entries),
            reservedActivitySequenceById = LinkedHashMap(reservedActivitySequenceById),
            confirmedActivitySequenceById = LinkedHashMap(confirmedActivitySequenceById),
            baselineActivitySequenceByLastMessage = LinkedHashMap(baselineActivitySequenceByLastMessage),
        )

    /** A newer accepted send has a truthful pending state even while its Markdown document is unavailable. */
    internal fun awaitingSendPreview(): Boolean =
        (reservedActivitySequenceById.values.maxOrNull() ?: 0uL) >
            maxOf(
                baselineActivitySequence,
                entries.values.maxOfOrNull { it.activitySequence } ?: 0uL,
                failedFallbackEntry?.activitySequence ?: 0uL,
            )

    internal fun hasOptimisticSendPreview(): Boolean {
        val preparedPreviewExists = entries.isNotEmpty() || failedFallbackEntry != null
        return awaitingSendPreview() || preparedPreviewExists
    }

    /** Returns true only after reservations, pending entries, failures, and confirmations are drained. */
    internal fun hasNoOptimisticPreviewWork(): Boolean =
        entries.isEmpty() &&
            reservedActivitySequenceById.isEmpty() &&
            failedFallbackEntry == null &&
            confirmedActivitySequenceById.isEmpty()
}

/** Same-process, account-bound state transferred during a live chat-controller replacement. */
internal data class OptimisticChatListPreviewHandoff(
    val accountRef: String,
    val rowsByGroup: Map<String, ChatListRowFfi>,
    val activitySequenceByGroup: Map<String, ULong>,
    val statesByGroup: Map<String, OptimisticChatListPreviewState>,
    val nextActivitySequence: ULong,
)

/** Stable activity identity used to preserve sequence tie-breakers across repeated projections. */
internal data class ChatListLastMessageActivity(
    val activitySortAt: ULong,
    val timelineAt: ULong?,
    val messageIdHex: String?,
)

/** Restores a previous preview only while the optimistic message still owns it. */
internal fun rollbackOptimisticChatListPreview(
    current: ChatListRowFfi,
    previous: ChatListRowFfi,
    optimisticMessageIdHex: String,
): ChatListRowFfi =
    if (current.lastMessage?.messageIdHex == optimisticMessageIdHex) {
        previous
    } else {
        current
    }

/**
 * The chat-list row a newly opened conversation starts from. The open item can be a copy taken
 * while the list was debounced or hidden, before newer messages arrived; the same account's
 * backing row is current, so the unread line freezes at the boundary the user actually reached.
 */
internal fun conversationEntryChatListRow(
    openChat: ChatListItem,
    chatsController: ChatsController,
    accountRef: String,
): ChatListRowFfi? =
    chatsController
        .takeIf { it.accountRef == accountRef }
        ?.let { it.chatRowsByGroup[it.chatRowKey(openChat.group.groupIdHex)] }
        ?: openChat.projection

/**
 * Starts the controller for [openChat] from its entry chat-list row, whose latest message seeds the first frame
 * on chat-list and non-chat-list opens alike.
 */
internal fun WhiteNoiseAppState.openConversationController(
    openChat: ChatListItem,
    chatsController: ChatsController,
    accountRef: String,
    copy: ConversationControllerCopy,
): ConversationController {
    val entryChatListRow = conversationEntryChatListRow(openChat, chatsController, accountRef)
    return ConversationController(
        appState = this,
        initialGroup = conversationSourceGroup(openChat, accountRef),
        initialMemberSnapshot =
            openChat.memberSnapshot ?: cachedGroupMemberSnapshot(accountRef, openChat.group.groupIdHex),
        initialChatListRow = entryChatListRow,
        initialInviteConfirmationUnresolved = openChat.inviteConfirmationUnresolved,
        initialIsDm = openChat.isDm(),
        initialTimelinePreview = entryChatListRow?.lastMessage,
        accountRefOverride = accountRef.takeIf { it != activeAccountRef },
        startOnConstruction = true,
        copy = copy,
    )
}

/** Owns paired subscription resources, independently of chat projection and actions. */
internal class ChatListSubscriptionOwner {
    val lock = Any()
    var bindJob: Job? = null
    private var active: Attempt? = null
    val windows: ChatListWindowSet? get() = synchronized(lock) { active?.windows }
    val hasChats: Boolean get() = synchronized(lock) { active?.chats != null }

    fun install(attempt: Attempt) = synchronized(lock) { active = attempt }

    fun detach(attempt: Attempt) =
        synchronized(lock) {
            if (active === attempt) active = null
        }

    /** Transfers cleanup authority without closing handles while the controller lock is held. */
    fun take(): Pair<Attempt?, Job?> =
        synchronized(lock) {
            (active to bindJob).also {
                active = null
                bindJob = null
            }
        }

    /** A captured attempt closes once even when teardown and bind-finally both retire it. */
    class Attempt {
        @Volatile var windows: ChatListWindowSet? = null
            private set

        @Volatile var chats: ChatsSubscriptionHandle? = null
            private set
        private var closed = false

        /** Attaches the opened chat-list window set, or closes it immediately if this attempt already closed. */
        @Synchronized
        fun attachWindows(stream: ChatListWindowSet): Boolean {
            if (closed) {
                closeQuietly { stream.close() }
                return false
            }
            windows = stream
            return true
        }

        /** Attaches the opened chats subscription handle, or closes it immediately if this attempt already closed. */
        @Synchronized
        fun attachChats(stream: ChatsSubscriptionHandle): Boolean {
            if (closed) {
                closeQuietly { stream.close() }
                return false
            }
            chats = stream
            return true
        }

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            closeQuietly { windows?.close() }
            closeQuietly { chats?.close() }
        }

        @Suppress("TooGenericExceptionCaught")
        private fun closeQuietly(action: () -> Unit) {
            try {
                action()
            } catch (_: Throwable) {
                // Closing a retired subscription handle is best-effort cleanup.
            }
        }
    }
}

/**
 * Returns whether an ordered subscription event introduces a different last
 * message without moving to an earlier timestamp. Message identifiers are
 * opaque, so their lexical order cannot establish causality within one second.
 */
internal fun observesDistinctNewLastMessage(
    current: ChatListRowFfi,
    incoming: ChatListRowFfi,
    trigger: ChatListUpdateTriggerFfi,
): Boolean {
    val incomingLast = incoming.lastMessage
    val currentLast = current.lastMessage
    return trigger == ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE &&
        incomingLast != null &&
        (
            currentLast == null ||
                (
                    incomingLast.messageIdHex != currentLast.messageIdHex &&
                        incomingLast.timelineAt >= currentLast.timelineAt
                )
        )
}

/** Determines whether this fold carries causally ordered message activity. */
internal fun observesSubscriptionActivity(
    current: ChatListRowFfi?,
    folded: ChatListRowFfi,
    trigger: ChatListUpdateTriggerFfi?,
): Boolean =
    current != null &&
        trigger != null &&
        observesDistinctNewLastMessage(current, folded, trigger)

/** The muted flag and timed-mute expiry one screen shows for a chat. */
internal data class ChatMuteDisplay(
    val muted: Boolean,
    val mutedUntilMs: Long?,
)

/**
 * Android's single owner of chat mute presentation state. MDK owns the durable
 * mute; this keeps only the latest MDK command result until a chat-list
 * projection supersedes it, and counts commands still in flight. Keys are
 * [ChatMutePreferences.compositeKey] values.
 */
internal class ChatMuteOwner {
    val upgrades = NotificationChatUpgrades()
    private val committedResults = mutableStateMapOf<String, ChatNotificationSettingsFfi>()
    private val pendingCommands = mutableStateMapOf<String, Int>()

    /** Keys with a command in flight. */
    internal val pendingKeys: Set<String> get() = pendingCommands.keys.toSet()

    /** Keys whose command result has not been superseded by a projection yet. */
    internal val committedKeys: Set<String> get() = committedResults.keys.toSet()

    fun clear() {
        committedResults.clear()
        pendingCommands.clear()
    }

    fun isPending(key: String): Boolean = (pendingCommands[key] ?: 0) > 0

    /** The command result, with an expired timed mute read as unmuted. */
    fun committedResult(
        key: String,
        nowMillis: Long,
    ): ChatNotificationSettingsFfi? = effectiveMuteOverride(committedResults[key], nowMillis)

    /** The command result's flag, otherwise the chat-list projection's. */
    fun muted(
        key: String,
        nowMillis: Long,
        listMuted: () -> Boolean,
    ): Boolean = committedResult(key, nowMillis)?.muted ?: listMuted()

    /** The command result's expiry, even when null, otherwise the chat-list projection's. */
    fun mutedUntilMs(
        key: String,
        nowMillis: Long,
        listMutedUntilMs: () -> Long?,
    ): Long? =
        if (committedResults.containsKey(key)) {
            committedResult(key, nowMillis)?.mutedUntilMs
        } else {
            listMutedUntilMs()
        }

    /** The command result when there is one, otherwise the caller's own reads. */
    fun display(
        key: String?,
        nowMillis: Long,
        fallback: () -> ChatMuteDisplay,
    ): ChatMuteDisplay =
        key
            ?.let { committedResult(it, nowMillis) }
            ?.let { ChatMuteDisplay(muted = it.muted, mutedUntilMs = it.mutedUntilMs) }
            ?: fallback()

    /** Drops the command result once a projection supersedes it. */
    fun acceptProjection(
        key: String,
        projectedMuted: Boolean,
        projectedMutedUntilMs: Long?,
    ) {
        val committed = committedResults[key] ?: return
        if (shouldDropMuteOverride(committed, projectedMuted, projectedMutedUntilMs, isPending(key))) {
            committedResults.remove(key)
        }
    }

    /**
     * Counts [key] as pending immediately, so readers see the command before
     * it is scheduled. Run the returned command exactly once with [Command.execute].
     */
    fun admit(key: String): Command {
        pendingCommands[key] = (pendingCommands[key] ?: 0) + 1
        return Command(key)
    }

    inner class Command internal constructor(
        private val key: String,
    ) {
        private var released = false

        /** Runs [block] and releases the pending count afterwards, whatever the outcome. */
        suspend fun <T> execute(block: suspend Command.() -> T): T =
            try {
                block()
            } finally {
                release()
            }

        /** Stores MDK's result while the command is still counted as pending. */
        fun commit(settings: ChatNotificationSettingsFfi) {
            check(!released) { "Mute command already released" }
            committedResults[key] = settings
        }

        private fun release() {
            if (released) return
            released = true
            val remaining = (pendingCommands[key] ?: 0) - 1
            if (remaining <= 0) pendingCommands.remove(key) else pendingCommands[key] = remaining
        }
    }
}

/**
 * A command result bridges the gap until the chat-list subscription delivers
 * an authoritative projection. Timed results stop winning at their expiry.
 */
internal fun effectiveMuteOverride(
    override: ChatNotificationSettingsFfi?,
    nowMillis: Long,
): ChatNotificationSettingsFfi? {
    override ?: return null
    val expired = override.muted && override.mutedUntilMs?.let { it <= nowMillis } == true
    return if (expired) override.copy(muted = false, mutedUntilMs = null) else override
}

/** A non-pending projection supersedes the short-lived command result. */
internal fun shouldDropMuteOverride(
    override: ChatNotificationSettingsFfi,
    projectedMuted: Boolean,
    projectedMutedUntilMs: Long?,
    commandPending: Boolean,
): Boolean =
    !commandPending ||
        (override.muted == projectedMuted && override.mutedUntilMs == projectedMutedUntilMs)
