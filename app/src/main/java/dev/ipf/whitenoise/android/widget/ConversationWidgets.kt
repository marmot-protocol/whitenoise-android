package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.ChatListWindowSubscription
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.notifications.prepareEmojiLabels
import dev.ipf.whitenoise.android.state.FfiChatListWindowHandle
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

internal object ConversationWidgets {
    private val refreshEpoch = AtomicLong()

    /**
     * Held while a refresh confirms it is current and draws, and while a redaction supersedes it and blanks, so a
     * refresh running off Main can never draw rows after the blanking that replaced it.
     */
    private val drawLock = Any()

    /** What each placed widget last showed, to skip a redraw of identical content. Guarded by [drawLock]. */
    private val shown = HashMap<Int, ShownWidget>()

    /**
     * Keeps the placed widgets in step with [state] for the life of the process: screen-off and unlock broadcasts
     * blank them, a privacy change blanks them at once and refreshes, and settled row changes redraw them.
     */
    fun observe(
        application: WhiteNoiseApplication,
        state: WhiteNoiseAppState,
    ) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    redact(context)
                    if (intent.action == Intent.ACTION_USER_PRESENT) {
                        application.applicationScope.launch { refresh(application, state) }
                    }
                }
            }
        ContextCompat.registerReceiver(
            application,
            receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        application.applicationScope.launch(Dispatchers.Main) {
            // A privacy change already blanked the widgets through redact, so its refresh does not blank them twice.
            collectWidgetRefreshes(
                widgetRefreshSignals(state),
                redact = { redact(application) },
            ) { refresh(application, state, redactFirst = false) }
        }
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
        val ids = placedWidgetIds(context)
        if (ids.isEmpty()) {
            synchronized(drawLock) { shown.clear() }
            return@withContext
        }
        val manager = AppWidgetManager.getInstance(context)
        // Refreshes overlap off Main, so taking the epoch and blanking are one step: a later refresh's draw always
        // lands after this blanking, never before it.
        val epoch =
            synchronized(drawLock) {
                shown.keys.retainAll(ids.toSet())
                refreshEpoch.incrementAndGet().also { if (redactFirst) redactWidgets(context, manager, ids) }
            }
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
                manager,
                ConversationWidgetConfiguration(context),
                keyguard,
                state,
                accounts,
                epoch,
                generation,
            )
        ids.forEach { id -> refreshWidget(context, id, refresh) }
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
        val result = readWidgetRows(refresh.state, choice, accounts)
        currentCoroutineContext().ensureActive()
        if (result == null) {
            synchronized(drawLock) {
                if (refreshEpoch.get() == refresh.epoch) redactWidgets(context, refresh.manager, intArrayOf(id))
            }
        }
        if (result != null && refreshCurrent(id, choice, refresh)) {
            val height =
                refresh.manager.getAppWidgetOptions(id).getInt(
                    AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT,
                    DEFAULT_WIDGET_HEIGHT_DP,
                )
            val rows = selectConversationWidgetRows(choice, accounts, true, result, height / WIDGET_ROW_HEIGHT_DP)
            context.prepareEmojiLabels(rows.map { it.title })
            if (refreshCurrent(id, choice, refresh)) draw(context, id, ShownWidget(choice, rows), refresh)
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

    /** Rereads the saved choice off Main, then checks that nothing newer owns widget [id]. */
    private suspend fun refreshCurrent(
        id: Int,
        choice: ConversationWidgetChoice,
        refresh: WidgetRefresh,
    ): Boolean {
        val sameChoice = refresh.store.read(id) == choice
        return refreshContextCurrent(refresh) && sameChoice && widgetUnlocked(refresh.state, refresh.keyguard)
    }

    /** True while no newer refresh, runtime or account list has replaced the one [refresh] was built for. */
    private fun refreshContextCurrent(refresh: WidgetRefresh): Boolean {
        val sameRuntime = refreshEpoch.get() == refresh.epoch && refresh.state.runtimeGeneration == refresh.generation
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
    )

    /** Reads [choice]'s rows from native chat-list windows, closing every window it opens. */
    internal suspend fun loadRows(
        state: WhiteNoiseAppState,
        choice: ConversationWidgetChoice,
        accounts: Set<String>,
    ): List<ConversationWidgetRow> =
        widgetAccountRows(choice, accounts) { account ->
            var handle: ChatListWindowSubscription? = null
            try {
                state.marmotIo {
                    handle = openChatListWindow(account, ChatListViewFfi.CHATS, WIDGET_NATIVE_PAGE_SIZE)
                    widgetWindowRows(account, choice.unreadOnly, FfiChatListWindowHandle(checkNotNull(handle)))
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { handle?.close() }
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
): List<ConversationWidgetRow>? =
    try {
        withTimeout(WIDGET_READ_TIMEOUT_MS) { ConversationWidgets.loadRows(state, choice, accounts) }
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
