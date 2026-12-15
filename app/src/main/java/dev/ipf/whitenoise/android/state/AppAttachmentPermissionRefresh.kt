package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Log
import androidx.work.NetworkType
import androidx.work.WorkManager
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.MarmotClientRootGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private const val NATIVE_ATTACHMENT_PERMISSION_RETRY_LIMIT = 3
private const val NATIVE_ATTACHMENT_PERMISSION_RETRY_DELAY_MILLIS = 500L

/**
 * Owns the host's automatic attachment permission refresh, from a network or settings change to native approval.
 * Download admission reads the same [permissions] state that runtime replacement invalidates.
 */
internal class AppAttachmentPermissionRefresh(
    private val appState: WhiteNoiseAppState,
    private val currentRuntime: () -> AppMarmotRuntime?,
    private val preferenceCommitMutex: Mutex,
    private val onApplied: () -> Unit,
) {
    internal val permissions = NativeAttachmentPermissions()

    /** Whether a network callback asked for a permission refresh that has not started applying yet. */
    private val networkPermissionRefreshRequested = AtomicBoolean(false)

    /** Whether the coalesced network refresh is running, from its start until its apply has finished. */
    private val networkPermissionRefreshRunning = AtomicBoolean(false)

    /** Makes a refresh's invalidate and in-flight mark, and a settle timeout's check before it, one step. */
    private val permissionRefreshLock = Any()

    /** Retire prior revisions at the native runtime publication boundary. */
    internal fun invalidateRuntime(runtime: AppMarmotRuntime?) {
        permissions.invalidate(runtime)
    }

    /** Refreshes after a preference, account or runtime change and widens waiting downloads under the new policy. */
    internal fun refresh(): Job? = refreshPermissions(widenWaiting = true, networkCallback = false)

    private fun refreshPermissions(
        widenWaiting: Boolean,
        networkCallback: Boolean,
    ): Job? {
        val accountRefs = appState.accounts.filterNot { it.signedOut }.map { it.label }
        AutomaticAttachmentNetworkWaits.policyNetworkType = ::liveAutomaticNetworkType
        if (widenWaiting) widenWaitingAutomaticDownloads(accountRefs)
        val runtime: AppMarmotRuntime?
        val revision: Long
        synchronized(permissionRefreshLock) {
            runtime = currentRuntime()
            revision =
                if (networkCallback && runtime != null) {
                    permissions.beginNetworkRefresh(
                        attachmentPermissionNetworkSnapshot(),
                        accountRefs.toSet(),
                        runtime,
                    ) ?: return null
                } else {
                    permissions.invalidate(runtime).also {
                        if (runtime != null) permissions.beginRefresh(it)
                    }
                }
        }
        return runtime?.let { activeRuntime ->
            val engine = activeRuntime.marmot
            // Marmot binding calls remain on the mutations scope's Main.immediate dispatcher.
            appState.mutationsScope.launch {
                try {
                    applyNativeAttachmentPermissions(revision, activeRuntime, engine, accountRefs, networkCallback)
                } finally {
                    permissions.endRefresh(revision)
                }
            }
        }
    }

    /** Detached platform facts used for both network-only evaluation and its equivalence key. */
    private fun attachmentPermissionNetworkSnapshot(): AttachmentPermissionNetworkSnapshot =
        AttachmentPermissionNetworkSnapshot(
            defaultNetworkHandle = appState.network.activeDefaultNetwork.identitySnapshot(),
            validatedNetworkHandles = appState.network.validatedInternetNetworks.identitySnapshot(),
            hasActiveNetwork = appState.network.hasActiveNetworkSnapshot,
            hasValidatedInternet = appState.hasValidatedInternet(),
            networkTypes = appState.activeNetworkTypes().toSet(),
            systemSaverRestricted = appState.systemSaverRestrictsAutoDownloads,
        )

    /**
     * Coalesces refreshes requested by network callbacks, which can arrive in bursts. One refresh runs at a time and
     * stays running until its apply has finished; callbacks that arrive meanwhile fold into a single follow-up that
     * reads the network when it starts, so the latest state applies without invalidating the generation still
     * applying. Such refreshes never widen waiting work, since a network edge cannot change its target.
     */
    internal fun requestNetworkPermissionRefresh() {
        networkPermissionRefreshRequested.set(true)
        if (!networkPermissionRefreshRunning.compareAndSet(false, true)) return
        appState.mutationsScope.launch {
            try {
                while (networkPermissionRefreshRequested.getAndSet(false)) {
                    refreshPermissions(widenWaiting = false, networkCallback = true)?.join()
                }
            } finally {
                networkPermissionRefreshRunning.set(false)
                // A callback that landed after the last check but before the flag cleared still gets its refresh.
                if (networkPermissionRefreshRequested.get()) requestNetworkPermissionRefresh()
            }
        }
    }

    /**
     * Starts a refresh for a settle timeout unless one under the latest revision is already applying. The check and
     * the refresh's invalidate share [permissionRefreshLock], so album workers that time out together start at
     * most one refresh instead of each superseding the generation another just began.
     */
    internal fun refreshAfterSettleTimeout() {
        synchronized(permissionRefreshLock) {
            if (!permissions.refreshInFlight(currentRuntime())) {
                refreshPermissions(widenWaiting = false, networkCallback = false)
            }
        }
    }

    /** Applies [revision]'s permissions for [accountRefs], retrying failed accounts while it stays current. */
    private suspend fun applyNativeAttachmentPermissions(
        revision: Long,
        runtime: AppMarmotRuntime,
        engine: MarmotInterface,
        accountRefs: List<String>,
        networkCallback: Boolean = false,
    ) {
        var pending = accountRefs.toSet()
        var attempt = 0
        while (pending.isNotEmpty() && permissions.isCurrent(revision, runtime)) {
            pending =
                permissions.update(revision, runtime, engine, pending.toList()) { account ->
                    // The editor commits off-main. Revoke first, then wait for queued
                    // settings saves so this generation never restores an obsolete matrix.
                    preferenceCommitMutex.withLock {
                        val evaluatedNetwork = attachmentPermissionNetworkSnapshot()
                        if (networkCallback) {
                            permissions.noteNetworkEvaluation(revision, runtime, evaluatedNetwork)
                        }
                        evaluatedNetwork.fetchPlan(
                            appState.settings.loadMediaAutoDownloadMatrix(account),
                            appState.isAutomaticDownloadPausedForAccount(account),
                        )
                    }
                }
            if (!permissions.isCurrent(revision, runtime)) return
            if (pending.isEmpty()) {
                onApplied()
                return
            }
            attempt += 1
            if (attempt >= NATIVE_ATTACHMENT_PERMISSION_RETRY_LIMIT) break
            delay(NATIVE_ATTACHMENT_PERMISSION_RETRY_DELAY_MILLIS * attempt)
        }
        if (pending.isNotEmpty() && permissions.isCurrent(revision, runtime)) {
            Log.w("AttachmentPermissions", "permission_update_failed accounts=${pending.size}")
        }
    }

    /**
     * The network [accountRef]'s live policy allows [type] on, for settling a receipt against the current policy.
     * Null for an account that is not loaded and signed in, so an unknown policy never widens a waiting spec.
     */
    private fun liveAutomaticNetworkType(
        accountRef: String,
        type: MediaAutoDownloadType,
    ): NetworkType? {
        if (appState.accounts.none { it.label == accountRef && !it.signedOut }) return null
        return runCatching { appState.automaticAttachmentPolicy(accountRef).networkType(type) }.getOrNull()
    }

    /**
     * Widens waiting automatic downloads of the signed-in [accountRefs] to the network each one's type is allowed
     * on now (#3308), so a policy that starts allowing a wider network, such as metered downloads turned on, reaches
     * work queued under the old one without a new receipt or a reconnect. Only work recorded as narrowed is read;
     * the policy is computed after queued settings saves, and the WorkManager reads run off the main thread.
     */
    private fun widenWaitingAutomaticDownloads(accountRefs: List<String>) {
        if (accountRefs.isEmpty()) return
        val waits = AutomaticAttachmentNetworkWaits.get(appState.appContext)
        appState.mutationsScope.launch {
            val policies =
                preferenceCommitMutex.withLock { accountRefs.associateWith(appState::automaticAttachmentPolicy) }
            withContext(Dispatchers.IO) {
                // One read of the sealed records serves every account of the sweep.
                runCatching {
                    waits.widenAll(WorkManager.getInstance(appState.appContext)) { account, type ->
                        policies[account]?.networkType(type)
                    }
                }.onSuccess { count ->
                    if (count > 0) Log.i(INCOMING_ATTACHMENT_TAG, "attachment_network_widened count=$count")
                }.onFailure { Log.w(INCOMING_ATTACHMENT_TAG, "attachment_network_widening_failed") }
            }
        }
    }
}

/** Selects the production bootstrap client under the same root lease used to publish it. */
internal fun openBootstrapMarmotRuntime(context: Context): AppMarmotRuntime {
    val app = context.applicationContext as? WhiteNoiseApplication
    return app?.backgroundAccountWorkerRuntime?.takeForBootstrap() ?: openMarmotRuntime(context)
}

/** Shares an eligible cold preflight client with bootstrap while the requesting worker still owns its visit. */
internal class BackgroundAccountWorkerRuntime(
    private val existingRuntime: () -> MarmotInterface?,
    private val openRuntime: () -> AppMarmotRuntime,
) {
    private class Offer(
        val runtime: AppMarmotRuntime,
        var visits: Int = 0,
    )

    private var offered: Offer? = null

    /** Transfers the only outstanding cold client to bootstrap under the native root lease. */
    fun takeForBootstrap(): AppMarmotRuntime? = offered?.runtime.also { offered = null }

    /**
     * Runs [work] only after an authoritative signed-in account read. An ineligible read leaves app state cold.
     * Bootstrap can adopt the unstarted client. If it never does, the last visit closes it even on cancellation.
     */
    suspend fun <T> visit(
        skipped: T,
        work: suspend () -> T,
    ): T {
        var borrowed: Offer? = null
        try {
            val eligible =
                withContext(Dispatchers.IO) {
                    MarmotClientRootGate.withLease {
                        val live = existingRuntime()
                        if (live != null) {
                            hasSignedInAccount(live.listAccounts())
                        } else {
                            borrowed = offered ?: openIfEligible()?.also { offered = it }
                            borrowed?.let { it.visits += 1 }
                            borrowed != null
                        }
                    }
                }
            return if (eligible) work() else skipped
        } finally {
            // Cancellation at the return from IO can suppress the eligibility result, but the borrowed offer is owned.
            borrowed?.let { offer ->
                withContext(NonCancellable) { release(offer) }
            }
        }
    }

    /** Closes an empty or unreadable client's lease before any other caller can open the root. */
    private suspend fun openIfEligible(): Offer? {
        val runtime = openRuntime()
        var eligible = false
        try {
            eligible = hasSignedInAccount(runtime.marmot.listAccounts())
            return if (eligible) Offer(runtime) else null
        } finally {
            if (!eligible) withContext(NonCancellable) { runtime.marmot.shutdownAndClose() }
        }
    }

    /** Releases only this visit's share of its offer. Bootstrap owns the client once it takes the offer. */
    private suspend fun release(offer: Offer) =
        withContext(Dispatchers.IO) {
            MarmotClientRootGate.withLease {
                offer.visits -= 1
                if (offered === offer && offer.visits == 0) {
                    offered = null
                    offer.runtime.marmot.shutdownAndClose()
                }
            }
        }
}

/** Newest-first attachment slots read per page while finding one received message's attachments. */
internal const val RECEIPT_ATTACHMENT_PAGE_LIMIT = 50u

/**
 * Pages read at most for one receipt. A burst of newer media can push a message's slots past this bound;
 * its bubbles then fetch it when shown, as before, but a receipt never becomes a history scan.
 */
internal const val RECEIPT_ATTACHMENT_PAGE_BUDGET = 3

/** The automatic-download row MDK's own category puts an attachment in; a rejected slot has none. */
internal fun AttachmentCategoryFfi.autoDownloadType(): MediaAutoDownloadType? =
    when (this) {
        AttachmentCategoryFfi.IMAGE -> MediaAutoDownloadType.Image
        AttachmentCategoryFfi.VIDEO -> MediaAutoDownloadType.Video
        AttachmentCategoryFfi.AUDIO -> MediaAutoDownloadType.Audio
        AttachmentCategoryFfi.FILE -> MediaAutoDownloadType.Document
        AttachmentCategoryFfi.REJECTED -> null
    }

/** One attachment of a received message, with the policy row that decides whether it downloads automatically. */
internal data class IncomingAttachment(
    val request: AttachmentTransferRequest,
    val type: MediaAutoDownloadType,
    val sender: String = "",
)

/**
 * Picks [messageIdHex]'s accepted, encrypted slots out of history [entries], each under its own type's
 * policy row. No category is excluded here: images, animated images, video, voice and audio, and files
 * all reach the receipt scheduler, which applies the receiving account's policy per type.
 */
internal fun incomingAttachments(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
    entries: List<AttachmentEntryFfi>,
): List<IncomingAttachment> =
    entries.filter { it.messageIdHex.equals(messageIdHex, ignoreCase = true) }.mapNotNull { entry ->
        val accepted = entry.attachment as? MediaAttachmentOutcomeFfi.Accepted
        val type = entry.category.autoDownloadType()
        if (accepted == null || type == null || accepted.reference.sourceEpoch == 0uL) {
            null
        } else {
            IncomingAttachment(
                request =
                    AttachmentTransferRequest(
                        accountRef = accountRef,
                        groupIdHex = groupIdHex,
                        messageIdHex = entry.messageIdHex,
                        attachmentIndex = accepted.attachmentIndex.toInt(),
                        sourceMessageIdHex = entry.sourceMessageIdHex,
                    ),
                type = type,
                sender = entry.sender,
            )
        }
    }

/**
 * How far before a receipt a page's slots may have been received while the received message could still be
 * further down. A page received entirely earlier than this ends the read, which keeps a text message's
 * receipt to one page read in a group whose recent attachments are older.
 */
internal const val RECEIPT_RECENT_WINDOW_SECONDS = 30L * 60L

/** Restarts allowed when history changes under the read's cursor, before the read gives up. */
private const val RECEIPT_LOOKUP_RESTARTS = 1

/** How one receipt's bounded history read ended, as a privacy-safe log key. */
internal enum class ReceiptLookupEnd(
    val key: String,
) {
    /** The received message's run of slots ended. */
    Passed("passed"),

    /** A page held nothing received recently, so the message carries no attachments that far down. */
    Stale("stale"),

    /** The group's attachment history ended. */
    HistoryEnd("history_end"),

    /** The page budget ran out first. */
    Exhausted("exhausted"),

    /** History kept changing under the cursor, or MDK refused the read. */
    Unavailable("unavailable"),
}

/** One receipt's planned attachments, with how many pages the read took and why it stopped. */
internal data class ReceiptAttachmentLookup(
    val attachments: List<IncomingAttachment>,
    val pages: Int,
    val end: ReceiptLookupEnd,
)

/**
 * Decides, for one newest-first page, whether the read can stop. [seenBefore] carries across pages that the
 * message's run already started, so a run ending exactly on a page boundary still stops at the next page.
 * Returns whether the message has been seen so far, and the reason to stop, or null to read on.
 */
internal fun List<AttachmentEntryFfi>.receiptPageEnd(
    messageIdHex: String,
    seenBefore: Boolean,
    recentSinceSeconds: Long,
): Pair<Boolean, ReceiptLookupEnd?> {
    val first = indexOfFirst { it.messageIdHex.equals(messageIdHex, ignoreCase = true) }
    val seen = seenBefore || first >= 0
    val passed =
        when {
            first >= 0 -> drop(first).any { !it.messageIdHex.equals(messageIdHex, ignoreCase = true) }
            else -> seenBefore && isNotEmpty()
        }
    val stale = !seen && none { it.receivedAt.toLong() >= recentSinceSeconds }
    val end =
        when {
            passed -> ReceiptLookupEnd.Passed
            stale -> ReceiptLookupEnd.Stale
            else -> null
        }
    return seen to end
}

/**
 * Finds a received message's attachments in MDK's authoritative attachment history, newest first, reading at
 * most [pageBudget] pages of [pageLimit] slots. The read stops once the message's run of slots has ended, or
 * on a page with nothing received within [RECEIPT_RECENT_WINDOW_SECONDS] of [receivedAtMillis]. A cursor made
 * stale by a history change restarts the read from the newest page once, without spending the page budget,
 * and the bubbles still cover anything missed.
 */
@Suppress("ReturnCount", "CyclomaticComplexMethod") // Each page outcome ends the bounded read directly.
internal suspend fun WhiteNoiseAppState.receivedMessageAttachments(
    accountRef: String,
    groupIdHex: String,
    messageIdHex: String,
    receivedAtMillis: Long,
    pageLimit: UInt = RECEIPT_ATTACHMENT_PAGE_LIMIT,
    pageBudget: Int = RECEIPT_ATTACHMENT_PAGE_BUDGET,
): ReceiptAttachmentLookup {
    val recentSince = receivedAtMillis / MILLIS_PER_SECOND - RECEIPT_RECENT_WINDOW_SECONDS
    val found = mutableListOf<IncomingAttachment>()
    var seen = false
    var pages = 0
    var restarts = 0
    var cursor: AttachmentHistoryCursor? = null

    fun lookup(end: ReceiptLookupEnd) = ReceiptAttachmentLookup(found.toList(), pages, end)
    try {
        while (pages < pageBudget) {
            // The cursor is consumed by this read, so the outer cleanup must never close it a second time.
            val previous = cursor
            cursor = null
            val read =
                try {
                    marmotIo(MarmotTraceSection.MEDIA_LIST) {
                        attachmentHistoryPage(accountRef, groupIdHex, pageLimit, previous)
                    }
                } finally {
                    previous?.close()
                }
            val page =
                when (read) {
                    is AttachmentPageReadFfi.Page -> read.page.also { pages += 1 }
                    AttachmentPageReadFfi.RestartRequired,
                    AttachmentPageReadFfi.CursorMismatch,
                    -> {
                        if (restarts++ >= RECEIPT_LOOKUP_RESTARTS) return lookup(ReceiptLookupEnd.Unavailable)
                        // The restarted read gets the whole page budget again, as documented above.
                        found.clear()
                        seen = false
                        pages = 0
                        continue
                    }
                    AttachmentPageReadFfi.InvalidLimit -> return lookup(ReceiptLookupEnd.Unavailable)
                }
            val next = page.nextCursor
            var kept = false
            try {
                found += incomingAttachments(accountRef, groupIdHex, messageIdHex, page.entries)
                val (seenNow, end) = page.entries.receiptPageEnd(messageIdHex, seen, recentSince)
                seen = seenNow
                if (end != null) return lookup(end)
                if (!page.hasMore || next == null) return lookup(ReceiptLookupEnd.HistoryEnd)
                cursor = next
                kept = true
            } finally {
                if (!kept) next?.close()
                page.version.close()
            }
        }
    } finally {
        cursor?.close()
    }
    return lookup(ReceiptLookupEnd.Exhausted)
}

private const val MILLIS_PER_SECOND = 1_000L
