package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ConversationOpenModeFfi
import dev.ipf.marmotkit.GroupStateSubscription
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessagesSubscription
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.state.TimelinePageOutcome.Advanced
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/** Attempts allowed for not-ready or superseded exact-message jumps before asking the reader to retry. */
internal const val CONVERSATION_JUMP_RETRY_ATTEMPTS = 4

/**
 * Lifecycle-shaped seam for conversation live subscriptions. Production binds
 * UniFFI handles; tests supply scripted implementations without subclassing FFI
 * types.
 */
internal interface ConversationTimelineSubscriptionHandle {
    /** Returns the initial authoritative window without waiting for a live update. */
    fun snapshot(): TimelinePageFfi?

    /** Returns MDK's next authoritative, ordered, and bounded timeline window. */
    suspend fun nextWindow(): TimelinePageFfi?

    /**
     * Loads the preceding bounded window while retaining the live subscription, reporting why the
     * window stayed put when it did.
     *
     * Seams without a real window (the legacy timeline subscription, test doubles) cannot tell a
     * deadline from exhausted history, so they report every page as having advanced — which is what
     * a page-shaped result already meant for them.
     */
    suspend fun paginateBackwards(count: UInt): TimelinePageOutcome

    /** Loads the following bounded window while retaining the live subscription. */
    suspend fun paginateForwards(count: UInt): TimelinePageOutcome

    /** Releases the underlying MDK subscription. */
    fun close()

    /** Sidecar of the newest installed window replacement; null on seams without a window. */
    fun latestWindowFrame(): ConversationWindowFrame? = latestInstalledWindow()?.frame

    /** Monitor serializing live validation against replacement installation; defaults to this handle. */
    val installedWindowLock: Any get() = this

    /** Latest installed page as an atomic snapshot; falls back to [latestInstalledWindow]?.page. */
    val latestInstalledPage: TimelinePageFfi? get() = latestInstalledWindow()?.page

    /** Page and sidecar of the newest installed replacement as one revision; null on seams without a window. */
    fun latestInstalledWindow(): InstalledConversationWindow? = null

    /** Reports the row the reader sees; null when the seam has no window or nothing newer was installed. */
    suspend fun setVisibleAnchor(messageIdHex: String): TimelinePageFfi? = null

    /** Recenters on a retained message, preserving whether MDK advanced, delayed, or rejected the target. */
    suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome = ConversationJumpOutcome.Unsupported

    /** Resumes following the tail while preserving retryable delay reasons (`NOT_READY`, `SUPERSEDED`). */
    suspend fun returnToLatest(): TimelinePageOutcome =
        TimelinePageOutcome.Unchanged(
            reason = ConversationWindowUnchangedReason.TERMINAL,
            current = latestInstalledPage,
        )

    /** Wakes pending window operations before [close]; a no-op on seams without a window. */
    suspend fun cancel() = Unit
}

internal typealias WindowLockBlock<T> = (TimelinePageFfi?) -> T

/** Runs [block] serialized against replacement installation with the newest installed page. */
internal inline fun <T> ConversationTimelineSubscriptionHandle.withInstalledWindowLock(block: WindowLockBlock<T>): T =
    synchronized(installedWindowLock) { block(latestInstalledPage) }

/** Result of asking the active timeline seam to materialize one exact message. */
internal sealed interface ConversationJumpOutcome {
    /** A real conversation window answered with its normal page outcome. */
    data class Window(
        val outcome: TimelinePageOutcome,
    ) : ConversationJumpOutcome

    /** MDK proved that the requested message is not retained in the visible projection. */
    data object Missing : ConversationJumpOutcome

    /** The legacy whole-timeline seam has no exact-message jump command. */
    data object Unsupported : ConversationJumpOutcome
}

internal interface ConversationGroupStateSubscriptionHandle {
    fun snapshot(): AppGroupRecordFfi?

    suspend fun next(): AppGroupRecordFfi?

    fun close()
}

internal class FfiConversationTimelineSubscriptionHandle(
    private val subscription: TimelineMessagesSubscription,
) : ConversationTimelineSubscriptionHandle {
    override val installedWindowLock: Any = Any()
    private var latestPage: TimelinePageFfi? = null

    override val latestInstalledPage: TimelinePageFfi?
        get() = synchronized(installedWindowLock) { latestPage }

    /** Delegates the initial-window read to the UniFFI subscription and records it under [installedWindowLock]. */
    override fun snapshot(): TimelinePageFfi? = record(subscription.snapshot())

    /** Delegates the next complete-window read to MDK and records it under [installedWindowLock]. */
    override suspend fun nextWindow(): TimelinePageFfi? = record(subscription.next())

    /** Delegates backward pagination to the active MDK subscription. */
    override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome {
        val page = requireNotNull(record(subscription.paginateBackwards(count)))
        return Advanced(page)
    }

    /** Delegates forward pagination to the active MDK subscription. */
    override suspend fun paginateForwards(count: UInt): TimelinePageOutcome {
        val page = requireNotNull(record(subscription.paginateForwards(count)))
        return Advanced(page)
    }

    /** Closes the UniFFI subscription handle. */
    override fun close() = subscription.close()

    private fun record(page: TimelinePageFfi?): TimelinePageFfi? {
        if (page != null) synchronized(installedWindowLock) { latestPage = page }
        return page
    }
}

internal class FfiConversationGroupStateSubscriptionHandle(
    private val subscription: GroupStateSubscription,
) : ConversationGroupStateSubscriptionHandle {
    override fun snapshot(): AppGroupRecordFfi? = subscription.snapshot()

    override suspend fun next(): AppGroupRecordFfi? = subscription.next()

    override fun close() = subscription.close()
}

internal class ConversationLiveSubscriptions(
    val openTimeline: suspend (
        account: String,
        groupIdHex: String,
        limit: UInt,
    ) -> ConversationTimelineSubscriptionHandle,
    val openGroupState: suspend (
        account: String,
        groupIdHex: String,
    ) -> ConversationGroupStateSubscriptionHandle,
) {
    companion object {
        /** Binds production subscription seams to the app state's serialized MDK access. */
        fun bind(appState: WhiteNoiseAppState): ConversationLiveSubscriptions =
            ConversationLiveSubscriptions(
                openTimeline = { account, groupIdHex, limit ->
                    openOwnedAcrossDispatch(close = ConversationTimelineSubscriptionHandle::close) { deliver ->
                        // Traced on its own: this open is the largest measured segment of a notification
                        // tap, and the route trace alone cannot separate it from the first page (#586).
                        appState.marmotIo(MarmotTraceSection.CONVERSATION_WINDOW_OPEN) {
                            deliver(openTimelineWithFallback(account, groupIdHex, limit))
                        }
                    }
                },
                openGroupState = { account, groupIdHex ->
                    openOwnedAcrossDispatch(close = ConversationGroupStateSubscriptionHandle::close) { deliver ->
                        appState.marmotIo {
                            deliver(
                                FfiConversationGroupStateSubscriptionHandle(subscribeGroupState(account, groupIdHex)),
                            )
                        }
                    }
                },
            )
    }
}

/**
 * Keeps a native subscription handle owned while [dispatch] carries it back from the MDK dispatcher (#4221).
 *
 * [dispatch] opens the handle on its dispatcher and passes it through `deliver` before returning it. When the
 * caller was cancelled while the open ran, `withContext` throws instead of returning, and the caller never sees
 * the handle its cleanup would close. That handle is closed here exactly once, off the caller's thread, before
 * the cancellation propagates. A delivered handle belongs to the caller, whose own cleanup closes it.
 */
internal suspend fun <H : Any> openOwnedAcrossDispatch(
    close: (H) -> Unit,
    dispatch: suspend (deliver: (H) -> H) -> H,
): H {
    val opened = AtomicReference<H?>(null)
    var delivered = false
    try {
        return dispatch { handle -> handle.also(opened::set) }.also { delivered = true }
    } finally {
        if (!delivered) {
            opened.getAndSet(null)?.let { undelivered ->
                withContext(NonCancellable + Dispatchers.IO) { runCatching { close(undelivered) } }
            }
        }
    }
}

/** Opens a native handle with [open] on the MDK dispatcher, and closes it with [close] if the caller was cancelled. */
internal suspend fun <H : Any> WhiteNoiseAppState.marmotIoOwned(
    close: (H) -> Unit,
    open: suspend MarmotInterface.() -> H,
): H = openOwnedAcrossDispatch(close) { deliver -> marmotIo { deliver(open()) } }

/** Returns a test override when installed, otherwise the production MDK binding. */
internal fun WhiteNoiseAppState.conversationLiveSubscriptions(): ConversationLiveSubscriptions =
    liveSubscriptionOverrides.conversation ?: ConversationLiveSubscriptions.bind(this)

/**
 * Opens MarmotKit's conversation window, and when the engine refuses it falls back to the plain timeline
 * subscription the app used before 0.10.0. The screen then loses only the window-only extras (prepared
 * title, capabilities, anchors) and keeps its messages, instead of showing an error for every chat. The
 * refusal is logged as a release-safe marker so field reports name the engine error.
 *
 * Opening keeps MDK's own deadline. MarmotKit 0.10.1 returns the stored conversation before live recovery
 * (mdk#1873), so a healthy open no longer waits on hydration and a shorter app-side deadline would only
 * abandon opens that are about to succeed.
 */
internal suspend fun MarmotInterface.openTimelineWithFallback(
    account: String,
    groupIdHex: String,
    limit: UInt,
    mode: ConversationOpenModeFfi = ConversationOpenModeFfi.AUTOMATIC,
): ConversationTimelineSubscriptionHandle =
    try {
        val window =
            openConversationWindow(
                accountRef = account,
                groupIdHex = groupIdHex,
                mode = mode,
                messageIdHex = null,
                initialRows = limit.coerceIn(1u, CONVERSATION_WINDOW_MAX_ROWS),
                timeoutMs = CONVERSATION_WINDOW_DEFAULT_DEADLINE,
            )
        FfiConversationWindowHandle(window, release = window::close)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (refused: MarmotKitException) {
        Log.e("DMConversation", releaseFailureMarker("CONVERSATION_WINDOW_OPEN", refused) + " fallback=timeline")
        FfiConversationTimelineSubscriptionHandle(subscribeTimelineMessages(account, groupIdHex, limit))
    }
