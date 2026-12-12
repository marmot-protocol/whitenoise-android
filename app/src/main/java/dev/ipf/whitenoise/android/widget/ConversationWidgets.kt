package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSubscription
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.prepareEmojiLabels
import dev.ipf.whitenoise.android.state.FfiChatListWindowHandle
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Suppress("TooManyFunctions")
internal object ConversationWidgets {
    private val refreshEpoch = AtomicLong()
    private val screenStateGeneration = AtomicLong()
    private val observerEpoch = AtomicLong()
    private val pendingInteractiveRefresh = AtomicBoolean(false)
    private val observerErrorHandler =
        CoroutineExceptionHandler { _, error ->
            logWidgetObserverError(error)
        }

    /** Logs raw throwables only in debug builds; release builds emit only the exception class name. */
    internal fun logWidgetObserverError(
        error: Throwable,
        isDebug: Boolean = BuildConfig.DEBUG,
    ) {
        if (isDebug) {
            android.util.Log.e("ConversationWidgets", "widget_observer_failed", error)
        } else {
            android.util.Log.e("ConversationWidgets", "widget_observer_failed: ${error.javaClass.simpleName}")
        }
    }

    private val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + observerErrorHandler)
    private val observerLock = Any()
    private var observedApp: WhiteNoiseApplication? = null
    private var observedState: WhiteNoiseAppState? = null
    private var screenReceiver: BroadcastReceiver? = null
    private var signalJob: Job? = null

    /**
     * Held while a refresh confirms it is current and draws, and while a redaction supersedes it and blanks, so a
     * refresh running off Main can never draw rows after the blanking that replaced it.
     */
    private val drawLock = Any()

    /** What each placed widget last showed, to skip a redraw of identical content. Guarded by [drawLock]. */
    private val shown = HashMap<Int, ShownWidget>()

    /**
     * Registers live widget observation only when at least one widget is actually placed on the launcher,
     * avoiding permanent screen-off/unlock receivers and snapshotFlow churn for users with zero widgets.
     */
    fun observe(
        application: WhiteNoiseApplication,
        state: WhiteNoiseAppState,
    ) {
        val (epoch, stale) =
            synchronized(observerLock) {
                val detached = detachIfAppChangedLocked(application)
                observedApp = application
                observedState = state
                observerEpoch.get() to detached
            }
        releaseDetachedObservers(stale)
        application.applicationScope.launch(Dispatchers.IO) {
            if (placedWidgetIds(application).isNotEmpty()) {
                attachObserversLocked(application, state, expectedEpoch = epoch)
            }
        }
    }

    /** Attaches live observation when the first widget is placed or updated. */
    fun ensureObserving(context: Context) {
        val app = context.applicationContext as? WhiteNoiseApplication ?: return
        val (state, stale) =
            synchronized(observerLock) {
                val detached = detachIfAppChangedLocked(app)
                val currentState = observedState ?: app.initializedAppState()?.also { observedState = it }
                currentState to detached
            }
        releaseDetachedObservers(stale)
        if (state != null) attachObserversLocked(app, state)
    }

    /** Reports whether a live broadcast receiver or signal collector is currently attached, for tests. */
    @VisibleForTesting
    internal fun isObservingForTests(): Boolean =
        synchronized(observerLock) {
            screenReceiver != null || signalJob?.isActive == true
        }

    /** Detaches screen-off/unlock receiver and snapshotFlow observer when the last widget is removed. */
    fun stopObserving(context: Context) {
        val app = context.applicationContext
        val stale =
            synchronized(observerLock) {
                observerEpoch.incrementAndGet()
                pendingInteractiveRefresh.set(false)
                val targetApp = observedApp ?: app
                val r = screenReceiver.also { screenReceiver = null }
                val j = signalJob.also { signalJob = null }
                Triple(targetApp, r, j)
            }
        releaseDetachedObservers(stale)
        synchronized(drawLock) {
            shown.clear()
        }
    }

    /** Detaches stale observers and cached state when a new [WhiteNoiseApplication] replaces a prior one. */
    private fun detachIfAppChangedLocked(app: WhiteNoiseApplication): Triple<Context?, BroadcastReceiver?, Job?>? {
        if (observedApp === app) return null
        val previousApp = observedApp
        observerEpoch.incrementAndGet()
        pendingInteractiveRefresh.set(false)
        val r = screenReceiver.also { screenReceiver = null }
        val j = signalJob.also { signalJob = null }
        observedApp = app
        observedState = null
        return Triple(previousApp, r, j)
    }

    /** Cancels a detached observer job and unregisters its broadcast receiver outside [observerLock]. */
    private fun releaseDetachedObservers(detached: Triple<Context?, BroadcastReceiver?, Job?>?) {
        if (detached == null) return
        val (app, receiver, job) = detached
        job?.cancel()
        if (app != null && receiver != null) {
            try {
                app.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
                // Already unregistered.
            }
        }
    }

    private fun attachObserversLocked(
        application: WhiteNoiseApplication,
        state: WhiteNoiseAppState,
        expectedEpoch: Long? = null,
    ) {
        var oldReceiver: BroadcastReceiver? = null
        var oldJob: Job? = null
        var oldApp: Context? = null
        synchronized(observerLock) {
            if (expectedEpoch != null && observerEpoch.get() != expectedEpoch) return
            if (observedApp === application && screenReceiver != null && signalJob?.isActive == true) return
            oldApp = observedApp ?: application
            observedApp = application
            oldReceiver = screenReceiver.also { screenReceiver = null }
            oldJob = signalJob.also { signalJob = null }
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        context: Context,
                        intent: Intent,
                    ) {
                        when (intent.action) {
                            Intent.ACTION_SCREEN_OFF -> onScreenOff(context)
                            Intent.ACTION_SCREEN_ON -> {
                                val keyguard = context.getSystemService(KeyguardManager::class.java)
                                val unlocked = keyguard?.isKeyguardLocked != true
                                if (unlocked && pendingInteractiveRefresh.compareAndSet(true, false)) {
                                    application.applicationScope.launch {
                                        refresh(application, state, redactFirst = false)
                                    }
                                }
                            }
                            Intent.ACTION_USER_PRESENT -> {
                                pendingInteractiveRefresh.set(false)
                                redact(context)
                                application.applicationScope.launch { refresh(application, state) }
                            }
                        }
                    }
                }
            ContextCompat.registerReceiver(
                application,
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenReceiver = receiver
            signalJob =
                observerScope.launch {
                    // Privacy changes already blanked widgets via redact, so refresh skips double blanking.
                    collectWidgetRefreshes(
                        widgetRefreshSignals(state),
                        redact = { redact(application) },
                    ) { refresh(application, state, redactFirst = false) }
                }
        }
        releaseDetachedObservers(Triple(oldApp, oldReceiver, oldJob))
    }

    /** Advances the screen-state generation, marks wake refresh pending, and blanks every placed widget. */
    internal fun onScreenOff(context: Context) {
        synchronized(drawLock) {
            screenStateGeneration.incrementAndGet()
            pendingInteractiveRefresh.set(true)
        }
        redact(context)
    }

    /** Blanks every placed widget at once and supersedes any refresh still in flight. */
    fun redact(context: Context) {
        val ids = placedWidgetIds(context)
        synchronized(drawLock) {
            refreshEpoch.incrementAndGet()
            redactWidgets(context, AppWidgetManager.getInstance(context), ids)
        }
    }

    /**
     * Redraws every placed widget from native rows. With no widget placed it returns before any account lookup or
     * saved-choice read, and a cold, locked or failing runtime only blanks the rows, which needs no saved choice.
     * A privacy change blanks the rows before anything is read, so no slow read can leave stale rows showing.
     * Every [AppWidgetManager] call runs off Main, and a widget whose rows are unchanged is not pushed again.
     */
    suspend fun refresh(
        context: Context,
        state: WhiteNoiseAppState?,
        redactFirst: Boolean = true,
    ) = withContext(Dispatchers.IO) {
        val screenGeneration = screenStateGeneration.get()
        if (context.getSystemService(PowerManager::class.java)?.isInteractive == false) {
            handleNonInteractiveRefresh(context, state, redactFirst)
            return@withContext
        }
        val powerManager = context.getSystemService(PowerManager::class.java)
        val ids = placedWidgetIds(context)
        if (ids.isEmpty()) {
            synchronized(drawLock) { shown.clear() }
            return@withContext
        }
        val manager = AppWidgetManager.getInstance(context)
        // Refreshes overlap off Main, so revalidating screen state, taking the epoch, and blanking are one step:
        // a screen-off redaction that raced with placedWidgetIds rejects admission and keeps wake refresh pending.
        val epoch =
            synchronized(drawLock) {
                if (screenStateGeneration.get() != screenGeneration || !widgetInteractive(powerManager)) {
                    pendingInteractiveRefresh.set(true)
                    null
                } else {
                    pendingInteractiveRefresh.set(false)
                    shown.keys.retainAll(ids.toSet())
                    refreshEpoch.incrementAndGet().also { if (redactFirst) redactWidgets(context, manager, ids) }
                }
            } ?: return@withContext
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val generation = state?.runtimeGeneration
        val accounts = availableAccounts(state, keyguard)
        if (state == null || generation == null || accounts == null) {
            // Blanks only while this refresh still owns the widgets, so a newer refresh's draw is never erased.
            synchronized(drawLock) { if (refreshEpoch.get() == epoch) redactWidgets(context, manager, ids) }
            return@withContext
        }
        val refresh =
            WidgetRefresh(
                manager = manager,
                store = ConversationWidgetConfiguration(context),
                keyguard = keyguard,
                state = state,
                accounts = accounts,
                epoch = epoch,
                generation = generation,
                screenGeneration = screenGeneration,
                powerManager = powerManager,
            )
        ids.forEach { id -> refreshWidget(context, id, refresh) }
    }

    private fun handleNonInteractiveRefresh(
        context: Context,
        state: WhiteNoiseAppState?,
        redactFirst: Boolean,
    ) {
        val screenEpoch = refreshEpoch.get()
        pendingInteractiveRefresh.set(true)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val shouldRedact = redactFirst || state == null || !widgetUnlocked(state, keyguard)
        val stillOff = context.getSystemService(PowerManager::class.java)?.isInteractive == false
        if (!shouldRedact || !stillOff) return
        val ids = placedWidgetIds(context)
        synchronized(drawLock) {
            if (refreshEpoch.get() == screenEpoch) {
                screenStateGeneration.incrementAndGet()
                refreshEpoch.incrementAndGet()
                redactWidgets(context, AppWidgetManager.getInstance(context), ids)
            }
        }
    }

    private fun redactWidgets(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray,
    ) {
        synchronized(drawLock) {
            ids.forEach { id ->
                shown.remove(id)
                manager.updateAppWidget(id, conversationWidgetViews(context, id, emptyList(), null))
            }
        }
    }

    /** Account labels the widget may read, or null when locked, slow or failing. Cancellation propagates. */
    internal suspend fun availableAccounts(
        state: WhiteNoiseAppState?,
        keyguard: KeyguardManager?,
    ): Set<String>? =
        if (state != null && widgetUnlocked(state, keyguard)) {
            try {
                // The lookup's own deadline yields null, an enclosing deadline or cancellation still propagates.
                withTimeoutOrNull(WIDGET_READ_TIMEOUT_MS) { state.marmotIo { listAccounts().map { it.label }.toSet() } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

    /**
     * Shows widget [id]'s current rows, or blanks it when its saved choice can no longer be shown and no newer refresh
     * owns it.
     */
    @VisibleForTesting
    internal suspend fun refreshWidget(
        context: Context,
        id: Int,
        refresh: WidgetRefresh,
    ) {
        val choiceVersion = refresh.store.currentMutationVersion()
        val choice = refresh.store.read(id)
        // Checked after the read's suspension: a newer account/configuration refresh owns both displayed rows and
        // durable choice cleanup.
        if (!refreshContextCurrent(refresh)) return
        if (choice == null || !canRefresh(id, choice, refresh)) {
            // Forgetting a departed choice suspends, and a newer refresh may have drawn this widget meanwhile.
            synchronized(drawLock) {
                if (refreshContextCurrent(refresh)) redactWidgets(context, refresh.manager, intArrayOf(id))
            }
            return
        }
        val accounts = refresh.accounts
        val profileFallback = context.getString(R.string.profile)
        val result = readWidgetRows(refresh.state, choice, accounts, profileFallback)
        currentCoroutineContext().ensureActive()
        if (result == null) {
            synchronized(drawLock) {
                if (refreshEpoch.get() == refresh.epoch) redactWidgets(context, refresh.manager, intArrayOf(id))
            }
        }
        if (result != null && refreshCurrent(id, choice, choiceVersion, refresh)) {
            val height =
                refresh.manager.getAppWidgetOptions(id).getInt(
                    AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT,
                    DEFAULT_WIDGET_HEIGHT_DP,
                )
            val rows = selectConversationWidgetRows(choice, accounts, true, result, height / WIDGET_ROW_HEIGHT_DP)
            context.prepareEmojiLabels(rows.map { it.title })
            if (refreshCurrent(id, choice, choiceVersion, refresh)) {
                draw(context, id, ShownWidget(choice, rows), refresh)
            }
        }
    }

    /** The epoch a refresh started now would carry, for tests that build a [WidgetRefresh] by hand. */
    @VisibleForTesting
    internal fun currentEpoch(): Long = refreshEpoch.get()

    /** Pushes [content] unless it is what [id] already shows; the final currency check and the draw are atomic. */
    @VisibleForTesting
    internal fun draw(
        context: Context,
        id: Int,
        content: ShownWidget,
        refresh: WidgetRefresh,
    ) = synchronized(drawLock) {
        val powerManager = refresh.powerManager ?: context.getSystemService(PowerManager::class.java)
        if (!widgetInteractive(powerManager)) {
            pendingInteractiveRefresh.set(true)
            return@synchronized
        }
        if (!refreshContextCurrent(refresh) || !widgetUnlocked(refresh.state, refresh.keyguard)) return@synchronized
        val configuration = context.resources.configuration
        val drawn = content.copy(appearance = "${configuration.locales.toLanguageTags()}/${configuration.uiMode}")
        if (shown[id] == drawn) return@synchronized
        refresh.manager.updateAppWidget(id, conversationWidgetViews(context, id, content.rows, content.choice))
        shown[id] = drawn
    }

    /** The saved choice and rows a widget was last drawn with, and the locales and night mode it was drawn in. */
    internal data class ShownWidget(
        val choice: ConversationWidgetChoice,
        val rows: List<ConversationWidgetRow>,
        val appearance: String = "",
    )

    /** Skips redundant 2nd/3rd Keystore round trips within one refresh when no widget config mutation occurred. */
    private suspend fun refreshCurrent(
        id: Int,
        choice: ConversationWidgetChoice,
        capturedVersion: Long,
        refresh: WidgetRefresh,
    ): Boolean {
        val sameChoice =
            ((capturedVersion and 1L) == 0L && refresh.store.currentMutationVersion() == capturedVersion) ||
                refresh.store.read(id) == choice
        val ready = refreshContextCurrent(refresh) && sameChoice && widgetInteractive(refresh.powerManager)
        return ready && widgetUnlocked(refresh.state, refresh.keyguard)
    }

    /** True while no newer refresh, screen-state change, runtime, or account list replaced [refresh]. */
    private fun refreshContextCurrent(refresh: WidgetRefresh): Boolean {
        val sameScreen = screenStateGeneration.get() == refresh.screenGeneration
        val sameRuntime =
            sameScreen && refreshEpoch.get() == refresh.epoch && refresh.state.runtimeGeneration == refresh.generation
        val sameAccounts =
            refresh.state.accounts
                .map { it.label }
                .toSet() == refresh.accounts
        return sameRuntime && sameAccounts
    }

    @VisibleForTesting
    internal data class WidgetRefresh(
        val manager: AppWidgetManager,
        val store: ConversationWidgetConfiguration,
        val keyguard: KeyguardManager?,
        val state: WhiteNoiseAppState,
        val accounts: Set<String>,
        val epoch: Long,
        val generation: Int,
        val screenGeneration: Long = screenStateGeneration.get(),
        val powerManager: PowerManager? = null,
    )

    /** Reads [choice]'s rows from native chat-list windows, closing every window it opens. */
    internal suspend fun loadRows(
        state: WhiteNoiseAppState,
        choice: ConversationWidgetChoice,
        accounts: Set<String>,
        profileFallback: String = "Profile",
    ): List<ConversationWidgetRow> {
        val accountDisplayTitles =
            state.accounts
                .mapIndexed { index, summary ->
                    summary.label to
                        widgetProfileTitle(
                            state.accountDisplayNameCached(summary.accountIdHex),
                            profileFallback,
                            index,
                        )
                }.toMap()
        return widgetAccountRows(choice, accounts) { account ->
            var handle: ChatListWindowSubscription? = null
            try {
                state.marmotIo {
                    handle = openChatListWindow(account, ChatListViewFfi.CHATS, WIDGET_NATIVE_PAGE_SIZE)
                    widgetWindowRows(
                        account,
                        choice.unreadOnly,
                        FfiChatListWindowHandle(checkNotNull(handle)),
                        accountDisplayTitle = accountDisplayTitles[account],
                    )
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { handle?.close() }
            }
        }
    }
}

/**
 * True when [choice]'s account is still listed and the app is unlocked. A choice whose account left is forgotten
 * only while it is still the saved one, so a read that finished late never erases a newer choice.
 */
private suspend fun canRefresh(
    id: Int,
    choice: ConversationWidgetChoice,
    refresh: ConversationWidgets.WidgetRefresh,
): Boolean {
    val available = choice.account in refresh.accounts
    val unlocked = widgetUnlocked(refresh.state, refresh.keyguard)
    if (unlocked && !available) refresh.store.forget(id, choice)
    return available && unlocked
}

private suspend fun readWidgetRows(
    state: WhiteNoiseAppState,
    choice: ConversationWidgetChoice,
    accounts: Set<String>,
    profileFallback: String,
): List<ConversationWidgetRow>? =
    try {
        withTimeout(WIDGET_READ_TIMEOUT_MS) { ConversationWidgets.loadRows(state, choice, accounts, profileFallback) }
    } catch (_: TimeoutCancellationException) {
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

/** The ids of every conversation widget on the launcher, a Binder call that any thread may make. */
internal fun placedWidgetIds(context: Context): IntArray =
    AppWidgetManager
        .getInstance(context)
        .getAppWidgetIds(ComponentName(context, ConversationWidgetProvider::class.java))

internal fun widgetInteractive(powerManager: PowerManager?): Boolean = powerManager?.isInteractive != false

internal fun widgetUnlocked(
    state: WhiteNoiseAppState?,
    keyguard: KeyguardManager?,
): Boolean {
    if (state == null) return false
    val appUnlocked = !state.appLock.screenVisible && !state.appLock.required && !state.appLock.evaluationPending
    return appUnlocked && keyguard?.isDeviceLocked == false
}

internal const val WIDGET_READ_TIMEOUT_MS = 4_000L
private const val DEFAULT_WIDGET_HEIGHT_DP = 160
private const val WIDGET_ROW_HEIGHT_DP = 52
