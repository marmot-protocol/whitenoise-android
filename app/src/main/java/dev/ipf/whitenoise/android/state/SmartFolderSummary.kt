package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.whitenoise.android.core.SmartFolderAccountFacts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Coalesces rapid bursts of chat-list, message, and outbox updates into one account-wide summary read. */
private const val SMART_FOLDER_SUMMARY_DEBOUNCE_MS = 150L

/**
 * Hydrates account-wide MDK Smart Folder pending-send facts (`folderPendingSends`) off the main
 * thread, keyed by `(accountRef, runtimeGeneration)`.
 *
 * All state mutations run on [scope]'s main-thread dispatcher; blocking FFI reads run on [ioDispatcher].
 * Stale facts are cleared immediately on account switch, runtime reset, or sign-out. Each completed
 * read for the current binding publishes immediately and loops once more if a refresh arrived in flight.
 */
internal class SmartFolderSummary(
    private val scope: CoroutineScope,
    private val readPendingSends: (suspend (account: String) -> List<String>)?,
    private val currentRuntimeGeneration: () -> Int,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val refreshDebounceMs: Long = SMART_FOLDER_SUMMARY_DEBOUNCE_MS,
) {
    private data class BoundSummary(
        val accountRef: String? = null,
        val runtimeGeneration: Int = -1,
        val facts: SmartFolderAccountFacts = SmartFolderAccountFacts.UNKNOWN,
    )

    private var bound by mutableStateOf(BoundSummary())
    private var targetAccount: String? = null
    private var targetGeneration: Int = -1
    private var epoch: Long = 0L
    private var version: Long = 0L
    private var hydratedOnce: Boolean = false
    private var deferredWhileStopped: Boolean = false
    private var editorDemandCount: Int = 0
    private var job: Job? = null

    /** Whether an open folder editor currently requires hydrated pending-send facts. */
    internal val hasEditorDemand: Boolean get() = editorDemandCount > 0

    /**
     * Current hydrated facts for ([accountRef], [runtimeGeneration]), or [SmartFolderAccountFacts.UNKNOWN]
     * before hydration, on read failure, or when the account or runtime generation does not match.
     */
    fun current(
        accountRef: String?,
        runtimeGeneration: Int,
    ): SmartFolderAccountFacts {
        val snapshot = bound
        val matches =
            accountRef != null &&
                snapshot.accountRef == accountRef &&
                snapshot.runtimeGeneration == runtimeGeneration &&
                currentRuntimeGeneration() == runtimeGeneration
        return if (matches) snapshot.facts else SmartFolderAccountFacts.UNKNOWN
    }

    /**
     * Requests a fresh read for ([accountRef], [runtimeGeneration]). A call carrying an outdated generation
     * is ignored so it cannot wipe valid facts for the current runtime. Passing `null` clears immediately.
     */
    @Suppress("ReturnCount")
    fun refresh(
        accountRef: String?,
        runtimeGeneration: Int,
    ) {
        if (runtimeGeneration != currentRuntimeGeneration()) return
        if (accountRef == null) {
            clear()
            return
        }
        val bindingChanged = targetAccount != accountRef || targetGeneration != runtimeGeneration
        if (bindingChanged) {
            epoch += 1L
            version += 1L
            job?.cancel()
            job = null
            targetAccount = accountRef
            targetGeneration = runtimeGeneration
            hydratedOnce = false
            bound = BoundSummary(accountRef, runtimeGeneration, SmartFolderAccountFacts.UNKNOWN)
        } else {
            version += 1L
        }
        deferredWhileStopped = false
        if (readPendingSends == null) return
        if (job?.isActive == true) return
        val requestEpoch = epoch
        job =
            scope.launch {
                runRefreshLoop(accountRef, runtimeGeneration, requestEpoch)
            }
    }

    /** Registers active folder-editor demand and triggers hydration; invoke the returned callback on dispose. */
    internal fun acquireEditorDemand(
        accountRef: String,
        runtimeGeneration: Int,
    ): () -> Unit {
        editorDemandCount += 1
        refresh(accountRef, runtimeGeneration)
        var released = false
        return {
            if (!released) {
                released = true
                editorDemandCount = (editorDemandCount - 1).coerceAtLeast(0)
            }
        }
    }

    /** Records that an update arrived while the host Activity was stopped so resume can flush it once. */
    internal fun markDeferredWhileStopped() {
        deferredWhileStopped = true
    }

    /** Consumes and clears any refresh deferred while the host Activity was stopped. */
    internal fun consumeDeferredWhileStopped(): Boolean {
        val hadPending = deferredWhileStopped
        deferredWhileStopped = false
        return hadPending
    }

    /** Cancels in-flight reads and clears all hydrated sets for sign-out or controller teardown. */
    fun clear() {
        epoch += 1L
        version += 1L
        job?.cancel()
        job = null
        targetAccount = null
        targetGeneration = -1
        hydratedOnce = false
        deferredWhileStopped = false
        val empty = BoundSummary()
        if (bound != empty) bound = empty
    }

    /**
     * Runs coalesced off-main reads, publishing each completed round for the current binding so sustained
     * event streams never starve updates, then looping once more when a newer refresh arrived mid-read.
     */
    private suspend fun runRefreshLoop(
        account: String,
        generation: Int,
        requestEpoch: Long,
    ) {
        var settled = false
        var attempt = 0
        while (!settled && isCurrent(account, generation, requestEpoch)) {
            if ((hydratedOnce || attempt > 0) && refreshDebounceMs > 0L) {
                delay(refreshDebounceMs)
            }
            attempt += 1
            if (isCurrent(account, generation, requestEpoch)) {
                val readVersion = version
                val facts = readFactsOffMain(account)
                if (isCurrent(account, generation, requestEpoch)) {
                    val next = BoundSummary(account, generation, facts)
                    if (bound != next) bound = next
                    hydratedOnce = true
                    settled = version == readVersion
                }
            }
        }
    }

    /** Reads the account-wide pending-send summary on [ioDispatcher]. */
    private suspend fun readFactsOffMain(account: String): SmartFolderAccountFacts =
        withContext(ioDispatcher) {
            SmartFolderAccountFacts.of(pendingSends = readPendingSendsSafely(account))
        }

    /** Executes `folderPendingSends`, degrading non-cancellation failures to null so absence stays unknown. */
    @Suppress("TooGenericExceptionCaught") // Native read failures must degrade to unknown, never crash the scope.
    private suspend fun readPendingSendsSafely(account: String): List<String>? {
        val reader = readPendingSends ?: return null
        return try {
            reader(account)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("DMChats", "SMART_FOLDER_SUMMARY_READ_FAILED kind=pending_sends reason=${error.javaClass.simpleName}")
            null
        }
    }

    /** Whether [requestEpoch] still owns ([account], [generation]) in the live runtime. */
    private fun isCurrent(
        account: String,
        generation: Int,
        requestEpoch: Long,
    ): Boolean =
        epoch == requestEpoch &&
            targetAccount == account &&
            targetGeneration == generation &&
            currentRuntimeGeneration() == generation
}

/** Whether any saved folder of [accountRef] references [FolderField.PENDING_SEND]. */
internal fun ChatFolderPreferences.hasPendingSendFolder(accountRef: String): Boolean =
    foldersFor(accountRef).any { folder ->
        folderRule(accountRef, folder.id)
            ?.smartFilter
            ?.let { SmartFolderCodec.decode(it)?.takeIf(SmartFolderCodec::valid) }
            ?.references(FolderField.PENDING_SEND) == true
    }

/** Creates the controller's [ChatFolderMembership] together with its [SmartFolderSummary]. */
internal fun ChatsController.newChatFolderMembership(): ChatFolderMembership =
    ChatFolderMembership(
        scope = recomputeScope,
        queryIds = liveSubscriptions.chatListQueryIds,
        summary =
            SmartFolderSummary(
                scope = recomputeScope,
                readPendingSends = liveSubscriptions.folderPendingSends,
                currentRuntimeGeneration = { appState.runtimeGeneration },
            ),
    )

/** Account-wide MDK pending-send summary owned by this controller. */
internal val ChatsController.smartFolderSummary: SmartFolderSummary
    get() = requireNotNull(folderMembership.summary)

/** Clears hydrated Smart Folder facts if folder membership was already initialized. */
internal fun ChatsController.clearSmartFolderSummary() {
    if (folderMembershipLazy.isInitialized()) folderMembership.summary?.clear()
}

/** Whether [accountRef] has any saved pending-send folder or an active editor draft requesting pending sends. */
internal fun ChatsController.needsSmartFolderSummary(accountRef: String): Boolean =
    appState.chatFolderPreferences.hasPendingSendFolder(accountRef) ||
        (folderMembershipLazy.isInitialized() && folderMembership.summary?.hasEditorDemand == true)

/** Refreshes draft and Smart Folder account-wide summaries when [accountRef] binds. */
internal fun ChatsController.refreshBoundAccountSummaries(accountRef: String) {
    appState.refreshDraftSummaries(accountRef)
    refreshSmartFolderSummary()
}

/** Schedules member, preview, and Smart Folder summary background work after a visible recompute. */
internal fun ChatsController.scheduleRecomputeEnrichment(unreadAccountRef: String?) {
    memberFetches.schedulePendingMemberFetches()
    previewEnrichment.schedule(chatRows, accountRef, bindEpoch)
    if (unreadAccountRef != null) refreshSmartFolderSummary()
}

/** Refreshes [targetAccountRef]'s pending-send summary when a folder or editor needs it and the host is started. */
@Suppress("ReturnCount")
internal fun ChatsController.refreshSmartFolderSummary(
    targetAccountRef: String? = accountRef,
    runtimeGeneration: Int = appState.runtimeGeneration,
) {
    if (isCleared) return
    if (targetAccountRef == null) {
        clearSmartFolderSummary()
        return
    }
    if (!needsSmartFolderSummary(targetAccountRef)) {
        clearSmartFolderSummary()
        return
    }
    if (!presentationLifetime.isHostStarted) {
        smartFolderSummary.markDeferredWhileStopped()
        return
    }
    smartFolderSummary.refresh(targetAccountRef, runtimeGeneration)
}

/** Dispatches a refresh onto Main when a background runtime event updates [accountRef]. */
internal fun ChatsController.refreshSmartFolderSummaryFromBackground(accountRef: String) {
    if (isCleared) return
    recomputeScope.launch {
        if (!isCleared && this@refreshSmartFolderSummaryFromBackground.accountRef == accountRef) {
            refreshSmartFolderSummary()
        }
    }
}

/** Current hydrated Smart Folder facts for [accountRef] from [controller] or the attached chat list. */
internal fun WhiteNoiseAppState.smartFolderAccountFacts(
    accountRef: String?,
    controller: ChatsController? = null,
): SmartFolderAccountFacts =
    (controller ?: chatsController)?.smartFolderSummary?.current(accountRef, runtimeGeneration)
        ?: SmartFolderAccountFacts.UNKNOWN

/** Refreshes Smart Folder summary when MDK emits a message, outbox projection, or group update for an account. */
internal fun WhiteNoiseAppState.refreshSmartFolderSummaryForEvent(event: MarmotEventFfi) {
    val accountLabel =
        when (event) {
            is MarmotEventFfi.MessageReceived -> event.received.accountLabel
            is MarmotEventFfi.ProjectionUpdated -> event.update.accountLabel
            is MarmotEventFfi.GroupStateUpdated -> event.accountLabel
            is MarmotEventFfi.GroupJoined -> event.accountLabel
            else -> null
        } ?: return
    chatsController?.refreshSmartFolderSummaryFromBackground(accountLabel)
}
