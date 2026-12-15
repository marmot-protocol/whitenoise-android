package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentedChatRowFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One local chat-list read for the remembered account, started beside `Marmot.start()` so a force-stop launch
 * does not read rows and decode first-frame avatars only after native startup returns. The rows only seed the
 * first frame — the chat list's live subscription replaces them right after it draws, as it does for a read made
 * after start. Nothing is stored, and the result is used at most once, by the startup activation of the same
 * account on the same runtime.
 */
internal class StartupChatListPrefetch(
    val accountRef: String,
    private val runtime: MarmotInterface,
    private val rows: Deferred<List<PresentedChatRowFfi>?>,
) {
    /** Whether this read belongs to [accountRef] on the [current] runtime. */
    fun matches(
        accountRef: String,
        current: MarmotInterface?,
    ): Boolean = this.accountRef == accountRef && runtime === current

    /** The prefetched rows, or null when the read failed and the caller should read again. */
    suspend fun await(): List<PresentedChatRowFfi>? = rows.await()

    /** Abandons a read nobody will consume, such as one for a runtime that failed to start. */
    fun cancel() = rows.cancel()
}

/** Holds at most one [StartupChatListPrefetch]; replacing or clearing it cancels the previous read. */
internal class StartupChatListPrefetchSlot {
    private var prefetch: StartupChatListPrefetch? = null

    /** Stores [next], cancelling any read it replaces. */
    @Synchronized
    fun replace(next: StartupChatListPrefetch?) {
        prefetch?.cancel()
        prefetch = next
    }

    /** Removes and returns the stored read. */
    @Synchronized
    fun take(): StartupChatListPrefetch? = prefetch.also { prefetch = null }
}

/** Starts the remembered account's read for [runtime] before it starts, replacing any earlier one. */
internal fun WhiteNoiseAppState.beginStartupChatListPrefetch(runtime: MarmotInterface) {
    val skipForNotificationLaunch =
        notificationOpenPriority.hasEligibleColdStartMessageTarget(
            appLockRequired = appLock.required,
            appLockScreenVisible = appLock.screenVisible,
            appLockEvaluationPending = appLock.evaluationPending,
        )
    accountSwitchHandoff.startupPrefetch.replace(
        if (skipForNotificationLaunch) null else launchStartupChatListPrefetch(runtime),
    )
}

/** Discards rows from a failed startup or from before a local migration write. */
internal fun WhiteNoiseAppState.abandonStartupChatListPrefetch() = accountSwitchHandoff.startupPrefetch.replace(null)

/**
 * Starts [StartupChatListPrefetch] for the remembered active account before [runtime] starts. MDK serves this read
 * from account storage, not from an account worker, so it does not wait for `start()`. Any failure leaves the
 * ordinary post-start read in place.
 */
private fun WhiteNoiseAppState.launchStartupChatListPrefetch(runtime: MarmotInterface): StartupChatListPrefetch? {
    val accountRef = activeAccountRef ?: return null
    val rows =
        profileScope.async(Dispatchers.Default) {
            runCatchingCancellable {
                val rows =
                    marmotIo(MarmotTraceSection.CHAT_LIST_READ) {
                        check(this === runtime) { "Startup runtime changed before chat-list prefetch" }
                        presentedChatList(accountRef, includeArchived = true)
                    }.rows
                // Spend the avatar budget here. Activation collects the ready pixels once it adopts these rows.
                prewarmFirstFrameDurableAvatars(accountRef, rows)
                rows
            }.onFailure { failure ->
                appStateDebug(failure) { "startup chat-list prefetch failed: ${failure.readableMessage()}" }
            }.getOrNull()
        }
    return StartupChatListPrefetch(accountRef, runtime, rows)
}

/** Consumes the matching prefetch once and cancels it if activation stops waiting. */
internal suspend fun WhiteNoiseAppState.awaitStartupChatListPrefetch(accountRef: String): List<PresentedChatRowFfi>? {
    val prefetch = accountSwitchHandoff.startupPrefetch.take() ?: return null
    return try {
        if (prefetch.matches(accountRef, marmotOrNull())) prefetch.await() else null
    } finally {
        prefetch.cancel()
    }
}

/** How long an unanswered link request counts towards a profile's repeated requests. */
internal const val REPEATED_LINK_REQUEST_WINDOW_MS = 60 * 60 * 1000L

/**
 * How many unanswered link requests within [REPEATED_LINK_REQUEST_WINDOW_MS] make a profile's requests repeated. The
 * second one is enough: someone linking their own device answers the first, and anyone who keeps asking without an
 * answer is the pattern that wears people into approving.
 */
internal const val REPEATED_LINK_REQUESTS = 2

/**
 * Whether a request in this state went, or is still going, without this user linking it: it still waits for an
 * answer, or it ended without being linked here or on another of the account's devices. A request this user approved
 * ([DeviceLinkPromptStateFfi.Linking] onwards, or a link that failed after both users confirmed) is answered.
 */
internal fun DeviceLinkPromptStateFfi.isUnanswered(): Boolean =
    when (this) {
        DeviceLinkPromptStateFfi.Preparing,
        is DeviceLinkPromptStateFfi.Comparing,
        DeviceLinkPromptStateFfi.CompetingRequests,
        is DeviceLinkPromptStateFfi.RateLimited,
        is DeviceLinkPromptStateFfi.CannotLink,
        DeviceLinkPromptStateFfi.UpdateNewDevice,
        DeviceLinkPromptStateFfi.UpdateThisDevice,
        DeviceLinkPromptStateFfi.TooManyDevices,
        -> true
        DeviceLinkPromptStateFfi.Linking,
        DeviceLinkPromptStateFfi.Linked,
        is DeviceLinkPromptStateFfi.AddedElsewhere,
        -> false
        is DeviceLinkPromptStateFfi.Ended ->
            reason != DeviceLinkEndReasonFfi.LINK_FAILED && reason != DeviceLinkEndReasonFfi.ANSWERED_ELSEWHERE
    }

/**
 * Per profile in [snapshots], when each unanswered request was first seen ([nowMs]), from [before] and MDK's latest
 * prompts. MDK removes a declined prompt at once and a settled one some minutes after it settles, so a request it no
 * longer lists keeps the place it had; a listed one is kept only while it is still unanswered, so a request the user
 * linked stops counting. Entries older than [REPEATED_LINK_REQUEST_WINDOW_MS], and profiles no longer watched, drop.
 * This holds only when requests were seen, in memory: it is not a second store of MDK's prompts.
 */
internal fun unansweredLinkRequests(
    before: Map<String, Map<String, Long>>,
    snapshots: Map<String, DeviceLinkSnapshotFfi>,
    nowMs: Long,
): Map<String, Map<String, Long>> =
    snapshots
        .mapValues { (account, snapshot) ->
            val seen = before[account].orEmpty()
            val listed = snapshot.prompts.associateBy { it.promptId }
            val kept = seen.filterKeys { id -> listed[id]?.state?.isUnanswered() ?: true }
            val added =
                snapshot.prompts
                    .filter { it.state.isUnanswered() && it.promptId !in seen }
                    .associate { it.promptId to nowMs }
            (kept + added).filterValues { nowMs - it in 0 until REPEATED_LINK_REQUEST_WINDOW_MS }
        }.filterValues { it.isNotEmpty() }

/** The profiles whose [unanswered] requests are repeated, so Link is no longer offered for any of their requests. */
internal fun repeatedLinkRequestAccounts(unanswered: Map<String, Map<String, Long>>): Set<String> =
    unanswered.filterValues { it.size >= REPEATED_LINK_REQUESTS }.keys

/** Local notice history only. MDK remains the owner of link requests and their answers. */
internal class DeviceLinkRequestHistory(
    context: Context,
) {
    private val lock = Any()
    private val pendingRemovedAccounts = mutableSetOf<String>()
    private val preferences = context.getSharedPreferences("device_link_request_history", Context.MODE_PRIVATE)

    fun read(): Map<String, Map<String, Long>> =
        synchronized(lock) {
            preferences.all
                .mapValues { (_, stored) ->
                    (stored as? Set<*>)
                        .orEmpty()
                        .mapNotNull { item ->
                            val value = item as? String ?: return@mapNotNull null
                            val seen = value.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
                            val prompt = value.substringAfter(':', "")
                            prompt.takeIf(String::isNotEmpty)?.let { it to seen }
                        }.toMap()
                }.filterValues { it.isNotEmpty() }
        }

    fun write(
        history: Map<String, Map<String, Long>>,
        commit: Boolean = false,
    ) {
        synchronized(lock) {
            val removedKeys = preferences.all.keys - history.keys
            pendingRemovedAccounts.removeAll(history.keys)
            val edit = preferences.edit().clear()
            history.forEach { (account, requests) ->
                edit.putStringSet(account, requests.mapTo(mutableSetOf()) { (prompt, seen) -> "$seen:$prompt" })
            }
            if (commit) {
                if (edit.commit()) pendingRemovedAccounts.clear() else pendingRemovedAccounts.addAll(removedKeys)
            } else {
                pendingRemovedAccounts.addAll(removedKeys)
                edit.apply()
            }
        }
    }

    /** Marks matching stored accounts for durable commit even if an async write evicts them first. */
    fun markPendingRemoval(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            pendingRemovedAccounts.addAll(preferences.all.keys.filter(removeAccount))
        }
    }

    /** Best-effort durable removal for an active wipe; retains failed deletes for later reconciliation. */
    fun forgetAccount(accountRef: String): Boolean =
        synchronized(lock) {
            val stale = preferences.all.keys.filter { it == accountRef }
            val toRemove = stale + pendingRemovedAccounts
            if (toRemove.isEmpty()) return@synchronized true
            val edit = preferences.edit()
            toRemove.forEach(edit::remove)
            val saved = edit.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
            } else {
                pendingRemovedAccounts.addAll(stale)
                pendingRemovedAccounts.add(accountRef)
            }
            saved
        }

    /** Durably removes unanswered link-request history for every account [removeAccount] selects. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(lock) {
            val stale = preferences.all.keys.filter(removeAccount)
            val toRemove = stale + pendingRemovedAccounts
            if (toRemove.isEmpty()) return
            val edit = preferences.edit()
            toRemove.forEach(edit::remove)
            val saved = edit.commit()
            if (saved) {
                pendingRemovedAccounts.clear()
            } else {
                pendingRemovedAccounts.addAll(stale)
                error("device link request history cleanup not saved")
            }
        }
    }
}

internal interface ChatMuteGateway {
    fun read(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi

    fun mute(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
    ): ChatNotificationSettingsFfi

    fun unmute(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi
}

internal class MarmotChatMuteGateway(
    private val marmot: () -> MarmotInterface,
) : ChatMuteGateway {
    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi = marmot().chatNotificationSettings(accountRef, groupIdHex)

    override fun mute(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
    ): ChatNotificationSettingsFfi = marmot().setChatMuted(accountRef, groupIdHex, mutedUntilMs)

    override fun unmute(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi = marmot().clearChatMuted(accountRef, groupIdHex)
}

/** Serialized, off-main command boundary for MDK-owned chat mute state. */
internal class ChatMuteRepository(
    private val gateway: ChatMuteGateway,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lockTableGuard = Any()
    private val lockTable = mutableMapOf<Key, Entry>()
    private val commandQueueGuard = Any()
    private val commandTails = mutableMapOf<Key, CompletableDeferred<Unit>>()

    suspend fun settings(
        accountRef: String,
        groupIdHex: String,
    ): Result<ChatNotificationSettingsFfi> = call(accountRef, groupIdHex) { gateway.read(accountRef, groupIdHex) }

    suspend fun setMuted(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
        isCurrent: () -> Boolean = { true },
    ): Result<ChatNotificationSettingsFfi> =
        command(accountRef, groupIdHex) {
            if (!isCurrent()) throw CancellationException("Chat action owner retired")
            resolveAmbiguous(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                matches = { it.muted && it.mutedUntilMs == mutedUntilMs },
            ) { gateway.mute(accountRef, groupIdHex, mutedUntilMs) }
        }

    suspend fun clearMuted(
        accountRef: String,
        groupIdHex: String,
        isCurrent: () -> Boolean = { true },
    ): Result<ChatNotificationSettingsFfi> =
        command(accountRef, groupIdHex) {
            if (!isCurrent()) throw CancellationException("Chat action owner retired")
            resolveAmbiguous(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                matches = { !it.muted },
            ) { gateway.unmute(accountRef, groupIdHex) }
        }

    private suspend fun command(
        accountRef: String,
        groupIdHex: String,
        block: () -> ChatNotificationSettingsFfi,
    ): Result<ChatNotificationSettingsFfi> {
        val key = Key(accountRef, groupIdHex)
        val completion = CompletableDeferred<Unit>()
        val predecessor =
            synchronized(commandQueueGuard) {
                commandTails.put(key, completion)
            }
        try {
            predecessor?.await()
            return call(accountRef, groupIdHex, block = block)
        } finally {
            completion.complete(Unit)
            synchronized(commandQueueGuard) {
                if (commandTails[key] === completion) commandTails.remove(key)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun resolveAmbiguous(
        accountRef: String,
        groupIdHex: String,
        matches: (ChatNotificationSettingsFfi) -> Boolean,
        command: () -> ChatNotificationSettingsFfi,
    ): ChatNotificationSettingsFfi =
        runCatchingException {
            command()
        }.getOrElse { cause ->
            val authoritative = runCatching { gateway.read(accountRef, groupIdHex) }.getOrNull()
            if (authoritative != null && matches(authoritative)) authoritative else throw cause
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun call(
        accountRef: String,
        groupIdHex: String,
        block: () -> ChatNotificationSettingsFfi,
    ): Result<ChatNotificationSettingsFfi> =
        withContext(ioDispatcher) {
            val key = Key(accountRef, groupIdHex)
            val entry = synchronized(lockTableGuard) { lockTable.getOrPut(key) { Entry() }.also { it.users++ } }
            try {
                entry.mutex.withLock {
                    runCatchingException { block() }
                }
            } finally {
                synchronized(lockTableGuard) {
                    entry.users--
                    if (entry.users == 0 && lockTable[key] === entry) lockTable.remove(key)
                }
            }
        }

    private data class Key(
        val accountRef: String,
        val groupIdHex: String,
    )

    private class Entry(
        val mutex: Mutex = Mutex(),
        var users: Int = 0,
    )
}
