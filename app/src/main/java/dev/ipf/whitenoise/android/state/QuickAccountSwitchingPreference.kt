package dev.ipf.whitenoise.android.state

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.BatteryManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Owns only the app-wide preference; account activation and native eligibility remain independent. */
internal class QuickAccountSwitchingPreference(
    private val preferences: SharedPreferences,
) {
    /** Reads the same on-by-default key once per AppState, retaining Compose observation on explicit updates. */
    var enabled by mutableStateOf(preferences.getBoolean(QUICK_ACCOUNT_SWITCHING_KEY, true))
        private set

    /** Stores an explicit user choice immediately without selecting an account or modifying native state. */
    fun update(enabled: Boolean) {
        this.enabled = enabled
        preferences.edit().putBoolean(QUICK_ACCOUNT_SWITCHING_KEY, enabled).apply()
    }
}

/** The app-wide choice survives account changes/sign-out; a fresh owner reads true after preferences are erased. */
internal val WhiteNoiseAppState.quickAccountSwitching: Boolean
    get() = quickAccountSwitchingPreference.enabled

/** Persists the Appearance choice through the AppState-owned preference holder. */
internal fun WhiteNoiseAppState.updateQuickAccountSwitching(enabled: Boolean) {
    quickAccountSwitchingPreference.update(enabled)
}

/**
 * The account list [WhiteNoiseAppState] owns, held as Compose state for the UI and published as a [StateFlow] for
 * owners that can run with no Compose runtime. A background-only process never dispatches snapshot apply
 * notifications, so a `snapshotFlow` over these values would miss every write made before an Activity opens.
 */
internal class AccountInventory(
    initialAccounts: List<AccountSummaryFfi>,
) {
    private var accountsState by mutableStateOf(initialAccounts)
    private var loadedState by mutableStateOf(initialAccounts.isNotEmpty())
    private val published = MutableStateFlow(initialAccounts.takeIf { loadedState })

    /** The last authoritative account list, or null while the list is unread or its latest read failed. */
    val authoritativeAccounts: StateFlow<List<AccountSummaryFfi>?> = published.asStateFlow()

    /** The accounts to show, which may be a retained projection after a failed read. */
    var accounts: List<AccountSummaryFfi>
        get() = accountsState
        set(value) {
            accountsState = value
            publish()
        }

    /**
     * Whether the current [accounts] came from a successful account read (or the process's initial accounts), so a
     * missing account can tell "removed" from "not read". Automatic work for an account an authoritative list lacks
     * ends; any other waits (#3308). A failed read clears it, since the list it leaves behind says nothing about
     * which accounts survive, so a surviving account's work is never ended by a refresh that did not complete.
     */
    var loaded: Boolean
        get() = loadedState
        set(value) {
            loadedState = value
            publish()
        }

    /** Republishes after either write, so the flow never pairs a new list with a stale read result. */
    private fun publish() {
        synchronized(published) {
            published.value = if (loadedState) accountsState else null
        }
    }
}

/** The platform facts MDK needs before it starts a background backup: Wi-Fi that is not metered, and a charger. */
internal data class HistoryBackupFacts(
    val wifi: Boolean,
    val charging: Boolean,
)

/** Reads the facts from the app's default-network snapshot and the sticky battery broadcast. */
internal fun WhiteNoiseAppState.historyBackupFacts(): HistoryBackupFacts {
    val network = activeNetworkTypes()
    return HistoryBackupFacts(
        wifi = MediaAutoDownloadNetwork.WiFi in network && MediaAutoDownloadNetwork.Metered !in network,
        charging = appContext.isCharging(),
    )
}

/** Charging or full on external power, as WorkManager's charging constraint reads the battery. */
private fun Context.isCharging(): Boolean {
    // The sticky battery broadcast is read without registering a receiver.
    val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
    val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
    val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    return status == BatteryManager.BATTERY_STATUS_CHARGING ||
        (plugged && status == BatteryManager.BATTERY_STATUS_FULL)
}

/**
 * Keeps the current MarmotKit runtime told whether background backups may run (#3655). MDK requires both facts
 * before it admits a background pass, forgets them when a new runtime opens, and settles an admitted pass when
 * either turns false. Each new runtime is told at once; the app's network listener and a power receiver report
 * changes as they happen. Reporting is the whole job here: MDK owns when a backup is due and what it writes.
 */
internal object HistoryBackupConditions {
    private const val TAG = "HistoryBackupConditions"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reportMutex = Mutex()

    @Volatile private var runtime: MarmotInterface? = null

    @Volatile private var facts: () -> HistoryBackupFacts = { HistoryBackupFacts(wifi = false, charging = false) }

    @Volatile private var lastReported: Pair<MarmotInterface, HistoryBackupFacts>? = null
    private var listening = false

    /** Makes [marmot] the runtime that receives reports of [readFacts] and reports to it now. */
    fun attach(
        context: Context,
        marmot: MarmotInterface,
        readFacts: () -> HistoryBackupFacts,
    ) {
        facts = readFacts
        runtime = marmot
        runCatchingCancellable { listenForPower(context.applicationContext) }
            .onFailure { Log.w(TAG, "backup_power_listener_failed ${it.javaClass.simpleName}") }
        report()
    }

    /** Stops reporting to [marmot] once its runtime is cleared; a newer attached runtime is left alone. */
    fun detach(marmot: MarmotInterface) {
        if (runtime === marmot) runtime = null
    }

    /** Reports the current facts to the attached runtime in the background. */
    fun report() {
        scope.launch { runtime?.let { reportNow(it) } }
    }

    /**
     * Tells [marmot] the current facts and returns once MDK has them, skipping a repeat of its last report. False
     * when the report failed, so a caller about to run a pass knows MDK may still hold the closed default.
     */
    suspend fun reportNow(marmot: MarmotInterface): Boolean =
        reportMutex.withLock {
            if (runtime !== marmot) return@withLock false
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    val current = facts()
                    if (lastReported?.let { it.first === marmot && it.second == current } != true) {
                        // Until the setter succeeds, a later visit must report the facts again.
                        lastReported = null
                        marmot.setRuntimeBackupBackgroundConditions(current.wifi, current.charging)
                        lastReported = marmot to current
                    }
                }
            }.onFailure { Log.w(TAG, "backup_conditions_report_failed ${it.javaClass.simpleName}") }
                .isSuccess
        }

    /** Registers the power receiver once for the application. */
    @Synchronized
    private fun listenForPower(app: Context) {
        if (listening) return
        val power =
            IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                // Charging can stop and resume while the cable stays in.
                addAction(BatteryManager.ACTION_CHARGING)
                addAction(BatteryManager.ACTION_DISCHARGING)
            }
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) = report()
            },
            power,
            Context.RECEIVER_NOT_EXPORTED,
        )
        listening = true
    }
}

/**
 * Bounded process-local record of posted invite cards whose sender name was
 * incomplete. Invite cards use a plain notification style that does not render
 * sender avatars, so only the displayed name participates in refresh state.
 * Invites have a unique notification key and can therefore be refreshed safely
 * without overwriting a newer accumulating message card.
 */
internal class GroupInviteNotificationIdentityRefreshStore(
    private val maxEntries: Int = 64,
) {
    /** One claimed invite refresh carrying the original post's staleness and write budget. */
    internal data class RefreshCandidate(
        val identity: GroupInviteNotificationIdentity,
        val resolvedName: String?,
        val postEpoch: Long,
        val accountCacheEpoch: Long,
        val engineMuted: Boolean,
        val lateCorrectionPermit: NotificationLateCorrectionPermit,
    )

    private data class Entry(
        val identity: GroupInviteNotificationIdentity,
        val displayedName: String?,
        val desiredName: String?,
        val postEpoch: Long,
        val accountCacheEpoch: Long,
        val engineMuted: Boolean,
        val lateCorrectionPermit: NotificationLateCorrectionPermit,
    )

    private val lock = Any()
    private val entriesByNotificationKey = linkedMapOf<String, Entry>()
    private val refreshesInFlight = mutableMapOf<String, NotificationLateCorrectionPermit>()

    /** Remembers the rendered invite identity and its shared late-correction ownership. */
    fun rememberPosted(
        identity: GroupInviteNotificationIdentity,
        displayedName: String?,
        postEpoch: Long = 0L,
        accountCacheEpoch: Long = 0L,
        engineMuted: Boolean = false,
        lateCorrectionPermit: NotificationLateCorrectionPermit = NotificationLateCorrectionPermit(),
    ) {
        if (identity.notificationKey.isBlank() || identity.senderAccountIdHex.isBlank()) return
        synchronized(lock) {
            entriesByNotificationKey.remove(identity.notificationKey)
            refreshesInFlight.remove(identity.notificationKey)
            entriesByNotificationKey[identity.notificationKey] =
                Entry(
                    identity = identity,
                    displayedName = displayedName,
                    desiredName = displayedName,
                    postEpoch = postEpoch,
                    accountCacheEpoch = accountCacheEpoch,
                    engineMuted = engineMuted,
                    lateCorrectionPermit = lateCorrectionPermit,
                )
            while (entriesByNotificationKey.size > maxEntries) {
                val evictedKey = entriesByNotificationKey.keys.first()
                entriesByNotificationKey.remove(evictedKey)
                refreshesInFlight.remove(evictedKey)
            }
        }
    }

    /** Claims active invites whose rendered sender differs from [resolvedName]. */
    fun refreshCandidates(
        senderAccountIdHex: String,
        resolvedName: String?,
    ): List<RefreshCandidate> {
        if (senderAccountIdHex.isBlank() || resolvedName == null) return emptyList()
        return synchronized(lock) {
            val candidates = mutableListOf<RefreshCandidate>()
            entriesByNotificationKey.entries.forEach { (notificationKey, entry) ->
                if (!entry.identity.senderAccountIdHex
                        .equals(senderAccountIdHex, ignoreCase = true)
                ) {
                    return@forEach
                }
                val updatedEntry =
                    entry.copy(
                        desiredName = resolvedName,
                    )
                entriesByNotificationKey[notificationKey] = updatedEntry
                claimIfPending(notificationKey, updatedEntry)?.let(candidates::add)
            }
            candidates
        }
    }

    /** Claims pending names, primarily when app-lock deferral ends. */
    fun claimPendingRefreshes(): List<RefreshCandidate> =
        synchronized(lock) {
            entriesByNotificationKey.mapNotNull { (notificationKey, entry) ->
                claimIfPending(notificationKey, entry)
            }
        }

    /** Releases [candidate]'s claim without disturbing a newer same-key post. */
    fun release(candidate: RefreshCandidate) {
        synchronized(lock) {
            if (refreshesInFlight[candidate.identity.notificationKey] === candidate.lateCorrectionPermit) {
                refreshesInFlight.remove(candidate.identity.notificationKey)
            }
        }
    }

    /** Ensures exceptional/cancelled work cannot strand the store claim. */
    suspend fun <T> runClaimedRefresh(
        candidate: RefreshCandidate,
        block: suspend () -> T,
    ): T {
        var completedNormally = false
        try {
            val result = block()
            completedNormally = true
            return result
        } finally {
            if (!completedNormally) release(candidate)
        }
    }

    /** Forgets [candidate] only if no newer same-key invite has replaced it. */
    fun forget(candidate: RefreshCandidate) {
        synchronized(lock) {
            val notificationKey = candidate.identity.notificationKey
            if (entriesByNotificationKey[notificationKey]?.lateCorrectionPermit === candidate.lateCorrectionPermit) {
                entriesByNotificationKey.remove(notificationKey)
            }
            if (refreshesInFlight[notificationKey] === candidate.lateCorrectionPermit) {
                refreshesInFlight.remove(notificationKey)
            }
        }
    }

    /** Returns true only while [candidate] still owns the latest post for its notification key. */
    fun isCurrent(candidate: RefreshCandidate): Boolean =
        synchronized(lock) {
            entriesByNotificationKey[candidate.identity.notificationKey]
                ?.lateCorrectionPermit === candidate.lateCorrectionPermit
        }

    /** Drops every retained invite identity at an account-cache lifetime boundary. */
    fun clear() {
        synchronized(lock) {
            entriesByNotificationKey.clear()
            refreshesInFlight.clear()
        }
    }

    /** Atomically claims one changed-name entry while preserving its original post budget. */
    private fun claimIfPending(
        notificationKey: String,
        entry: Entry,
    ): RefreshCandidate? {
        if (
            notificationKey in refreshesInFlight ||
            entry.desiredName == entry.displayedName
        ) {
            return null
        }
        refreshesInFlight[notificationKey] = entry.lateCorrectionPermit
        return RefreshCandidate(
            identity = entry.identity,
            resolvedName = entry.desiredName,
            postEpoch = entry.postEpoch,
            accountCacheEpoch = entry.accountCacheEpoch,
            engineMuted = entry.engineMuted,
            lateCorrectionPermit = entry.lateCorrectionPermit,
        )
    }
}

private const val EVENT_RETRY_INITIAL_MS = 1_000L
private const val EVENT_RETRY_MAX_MS = 60_000L

/**
 * Subscribes separately from the notification listener because that listener stops during an account wipe.
 * The other accounts keep running, and MDK sends each stall escalation once with no replay.
 */
internal class GroupSyncEventListener(
    private val onEvent: (MarmotEventFfi) -> Unit,
    private val onRuntimeClosed: () -> Unit,
) {
    // The bootstrap runtime owner serializes start and close, including failed starts.
    private var job: Job? = null

    /** Opens the receiver on the native dispatcher before the runtime starts its account workers. */
    suspend fun start(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        subscribe: () -> RuntimeEventStream,
    ) {
        withContext(dispatcher) {
            // Attach before Marmot.start(): the stream does not replay a missed stall escalation.
            job = scope.launch(dispatcher, start = CoroutineStart.UNDISPATCHED) { collectEvents(subscribe) }
        }
    }

    /** Releases the native receiver and its sync facts before discarding a failed runtime. */
    suspend fun close() {
        job?.cancelAndJoin()
        job = null
        onRuntimeClosed()
    }

    private suspend fun collectEvents(subscribe: () -> RuntimeEventStream) {
        var retryDelay = retryInitialMillis
        while (currentCoroutineContext().isActive) {
            runCatchingCancellable {
                val stream = subscribe()
                try {
                    while (currentCoroutineContext().isActive) {
                        val event = stream.next() ?: break
                        retryDelay = retryInitialMillis
                        onEvent(event)
                    }
                } finally {
                    stream.destroy()
                }
            }.onFailure { appStateDebug(it) { "chat sync event stream failed" } }
            delay(retryDelay)
            retryDelay = nextRetryBackoffMillis(retryDelay, EVENT_RETRY_MAX_MS)
        }
    }

    internal companion object {
        /** The first wait before a closed stream is opened again. Production never changes it; a reopen test does. */
        @Volatile
        @set:VisibleForTesting
        var retryInitialMillis: Long = EVENT_RETRY_INITIAL_MS
    }
}

/** Starts watching [runtime] from the process scope shared by background work. */
internal suspend fun WhiteNoiseAppState.startGroupSyncEvents(runtime: MarmotInterface) =
    runtimeMirrors.groupSync.events.start(notificationScope, notificationDispatcher) {
        runtime.subscribeEvents().asRuntimeEventStream()
    }
