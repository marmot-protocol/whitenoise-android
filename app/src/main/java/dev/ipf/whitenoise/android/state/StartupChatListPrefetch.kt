package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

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
    /** Which stored rows this read saw, see [FirstListDemand]. */
    val rowsRevision: Long,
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

/** A finished [StartupChatListPrefetch]: its [rows], and which stored rows they were. */
internal class StartupChatListRows(
    val rows: List<PresentedChatRowFfi>,
    val rowsRevision: Long,
)

/** Holds at most one [StartupChatListPrefetch]; replacing or clearing it cancels the previous read. */
internal class StartupChatListPrefetchSlot {
    private var prefetch: StartupChatListPrefetch? = null
    private var skipped: MarmotInterface? = null

    /** Stores [next], cancelling any read it replaces. */
    @Synchronized
    fun replace(next: StartupChatListPrefetch?) {
        prefetch?.cancel()
        prefetch = next
        skipped = null
    }

    /** Records that [runtime] started without this read, because no screen existed. */
    @Synchronized
    fun skip(runtime: MarmotInterface) {
        replace(null)
        skipped = runtime
    }

    /** Removes and returns the runtime whose read was skipped, while startup can still use the rows. */
    @Synchronized
    fun takeSkipped(): MarmotInterface? = skipped.also { skipped = null }

    /** Removes and returns the stored read. */
    @Synchronized
    fun take(): StartupChatListPrefetch? = prefetch.also { prefetch = null }
}

/**
 * One targeted `chatListRow` read for an eligible cold-start message notification, started beside
 * `Marmot.start()` so cold notification launches do not wait for native startup and pre-activation
 * phases before loading the tapped chat row. Consumed at most once and cancelled on mismatch,
 * migration write, or runtime replacement.
 */
internal class StartupNotificationRowPrefetch(
    val accountRef: String,
    val groupIdHex: String,
    val runtimeGeneration: Int,
    private val runtime: MarmotInterface,
    private val row: Deferred<ChatListRowFfi?>,
) {
    /** Whether this read belongs to [accountRef], [groupIdHex], [runtimeGeneration], and [current] runtime. */
    fun matches(
        accountRef: String,
        groupIdHex: String,
        runtimeGeneration: Int,
        current: MarmotInterface?,
    ): Boolean =
        this.accountRef == accountRef &&
            this.groupIdHex.equals(groupIdHex, ignoreCase = true) &&
            this.runtimeGeneration == runtimeGeneration &&
            runtime === current

    /** The prefetched row, or null when the read failed or found no row and the caller should read live. */
    suspend fun await(): ChatListRowFfi? = row.await()

    /** Abandons a read nobody will consume. */
    fun cancel() = row.cancel()
}

/** Holds at most one [StartupNotificationRowPrefetch]; replacing or clearing it cancels the previous read. */
internal class StartupNotificationRowPrefetchSlot {
    private var prefetch: StartupNotificationRowPrefetch? = null

    /** Stores [next], cancelling any read it replaces. */
    @Synchronized
    fun replace(next: StartupNotificationRowPrefetch?) {
        prefetch?.cancel()
        prefetch = next
    }

    /** Removes and returns the stored read. */
    @Synchronized
    fun take(): StartupNotificationRowPrefetch? = prefetch.also { prefetch = null }
}

/**
 * Starts either the targeted cold-start notification row read or the remembered account's full
 * chat-list read for [runtime] before `start()`, replacing any earlier prefetch. A start without a
 * screen reads neither, see [onChatListScreenExpected].
 */
internal fun WhiteNoiseAppState.beginStartupChatListPrefetch(runtime: MarmotInterface) {
    val coldNotificationTarget =
        notificationOpenPriority.peekEligibleColdStartMessageTarget(
            appLockRequired = appLock.required,
            appLockScreenVisible = appLock.screenVisible,
            appLockEvaluationPending = appLock.evaluationPending,
        )
    if (coldNotificationTarget != null) {
        accountSwitchHandoff.startupPrefetch.replace(null)
        accountSwitchHandoff.startupNotificationRowPrefetch.replace(
            launchStartupNotificationRowPrefetch(runtime, coldNotificationTarget),
        )
    } else {
        accountSwitchHandoff.startupNotificationRowPrefetch.replace(null)
        if (accountSwitchHandoff.firstList.hasScreen()) {
            accountSwitchHandoff.startupPrefetch.replace(launchStartupChatListPrefetch(runtime))
        } else {
            accountSwitchHandoff.startupPrefetch.skip(runtime)
        }
    }
}

/**
 * Discards prefetched rows from a failed startup, local migration write, or completed bootstrap.
 * When [keepNotificationRow] is true (after successful bootstrap), the one-shot notification target
 * row remains available for the imminent route open right after `AppPhase.Ready`.
 */
internal fun WhiteNoiseAppState.abandonStartupChatListPrefetch(keepNotificationRow: Boolean = false) {
    accountSwitchHandoff.startupPrefetch.replace(null)
    if (!keepNotificationRow) accountSwitchHandoff.startupNotificationRowPrefetch.replace(null)
}

/** Discards any unconsumed cold-start notification row prefetch. */
internal fun WhiteNoiseAppState.abandonStartupNotificationRowPrefetch() {
    accountSwitchHandoff.startupNotificationRowPrefetch.replace(null)
}

/**
 * Starts [StartupNotificationRowPrefetch] for an eligible cold-start message notification target
 * before [runtime] starts. MDK serves `chatListRow` from account storage without waiting for `start()`.
 */
private fun WhiteNoiseAppState.launchStartupNotificationRowPrefetch(
    runtime: MarmotInterface,
    target: NotificationTarget,
): StartupNotificationRowPrefetch {
    val capturedGeneration = runtimeGeneration
    val row =
        profileScope.async(Dispatchers.Default) {
            try {
                val prefetched =
                    marmotIo(MarmotTraceSection.CHAT_ROW_READ) {
                        check(this === runtime) { "Startup runtime changed before notification row prefetch" }
                        chatListRow(target.accountRef, target.groupIdHex)
                    }?.takeIf { it.groupIdHex.equals(target.groupIdHex, ignoreCase = true) }
                prefetched?.takeIf { runtimeGeneration == capturedGeneration && marmotOrNull() === runtime }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Throwable,
            ) {
                appStateDebug(failure) { "startup notification row prefetch failed: ${failure.readableMessage()}" }
                null
            }
        }
    return StartupNotificationRowPrefetch(
        accountRef = target.accountRef,
        groupIdHex = target.groupIdHex,
        runtimeGeneration = capturedGeneration,
        runtime = runtime,
        row = row,
    )
}

/**
 * Consumes the one-shot cold-start notification row prefetch matching [accountRef], [groupIdHex],
 * and the live runtime generation, re-verifying runtime, generation, and account validity after
 * awaiting so a runtime replacement while suspended never delivers a stale row.
 */
internal suspend fun WhiteNoiseAppState.consumeStartupNotificationRowPrefetch(
    accountRef: String,
    groupIdHex: String,
): ChatListRowFfi? {
    val prefetch = accountSwitchHandoff.startupNotificationRowPrefetch.take() ?: return null
    return try {
        if (prefetch.matches(accountRef, groupIdHex, runtimeGeneration, marmotOrNull())) {
            val row = prefetch.await()
            val stillCurrent =
                prefetch.matches(accountRef, groupIdHex, runtimeGeneration, marmotOrNull()) &&
                    accounts.any { it.label == accountRef && !it.signedOut }
            row?.takeIf { stillCurrent }
        } else {
            null
        }
    } finally {
        prefetch.cancel()
    }
}

/**
 * Reads the notification target's exact pre-read chat-list row, consuming any matching one-shot
 * cold-start prefetch first. Otherwise [readNotificationChatListProjection] reads it, accepting a
 * verified ReInit successor; its failure intentionally fails the targeted fast path so navigation
 * waits for the broad authoritative list instead of opening with a fabricated zero unread count.
 */
internal suspend fun WhiteNoiseAppState.loadNotificationChatListProjection(
    accountRef: String,
    groupIdHex: String,
): ChatListRowFfi =
    consumeStartupNotificationRowPrefetch(accountRef, groupIdHex)
        ?.takeIf { it.groupIdHex.equals(groupIdHex, ignoreCase = true) }
        ?: readNotificationChatListProjection(accountRef, groupIdHex)

/**
 * Starts [StartupChatListPrefetch] for the remembered active account before [runtime] starts. MDK serves this read
 * from account storage, not from an account worker, so it does not wait for `start()`. Any failure leaves the
 * ordinary post-start read in place.
 */
private fun WhiteNoiseAppState.launchStartupChatListPrefetch(runtime: MarmotInterface): StartupChatListPrefetch? {
    val accountRef = activeAccountRef ?: return null
    val rowsRevision = accountSwitchHandoff.firstList.capture(accountRef)
    val rows =
        profileScope.async(Dispatchers.Default) {
            try {
                val rows =
                    marmotIo(MarmotTraceSection.CHAT_LIST_READ) {
                        check(this === runtime) { "Startup runtime changed before chat-list prefetch" }
                        presentedChatList(accountRef, includeArchived = true)
                    }.rows
                // Spend the avatar budget here. Activation collects the ready pixels once it adopts these rows.
                prewarmFirstFrameDurableAvatars(accountRef, rows)
                rows
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Throwable,
            ) {
                appStateDebug(failure) { "startup chat-list prefetch failed: ${failure.readableMessage()}" }
                null
            }
        }
    return StartupChatListPrefetch(accountRef, runtime, rowsRevision, rows)
}

/** Consumes the matching prefetch once and cancels it if activation stops waiting. */
internal suspend fun WhiteNoiseAppState.awaitStartupChatListPrefetch(accountRef: String): StartupChatListRows? {
    val prefetch = accountSwitchHandoff.startupPrefetch.take() ?: return null
    return try {
        val rows = if (prefetch.matches(accountRef, marmotOrNull())) prefetch.await() else null
        rows?.let { StartupChatListRows(it, prefetch.rowsRevision) }
    } finally {
        prefetch.cancel()
    }
}
