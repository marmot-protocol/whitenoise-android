package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.os.Looper
import android.widget.RemoteViews
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAppWidgetManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Records, for each [AppWidgetManager] Binder call, whether it ran on the main thread. */
@Implements(AppWidgetManager::class)
class RecordingAppWidgetManagerShadow : ShadowAppWidgetManager() {
    @Implementation
    override fun getAppWidgetIds(provider: ComponentName?): IntArray {
        calls += "getAppWidgetIds" to onMain()
        return super.getAppWidgetIds(provider)
    }

    @Implementation
    override fun updateAppWidget(
        appWidgetId: Int,
        views: RemoteViews?,
    ) {
        calls += "updateAppWidget" to onMain()
        super.updateAppWidget(appWidgetId, views)
    }

    private fun onMain() = Looper.getMainLooper().isCurrentThread

    companion object {
        val calls = CopyOnWriteArrayList<Pair<String, Boolean>>()
    }
}

/** #4905: widget refreshes make their Binder calls off Main, and an unchanged widget is not pushed again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [RecordingAppWidgetManagerShadow::class])
class ConversationWidgetBinderCallsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val application get() = context as WhiteNoiseApplication
    private val manager: AppWidgetManager get() = AppWidgetManager.getInstance(context)
    private val calls get() = RecordingAppWidgetManagerShadow.calls

    @Before fun setUp() {
        context.installWidgetTestKey()
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
        calls.clear()
    }

    @After fun tearDown() {
        ConversationWidgets.stopObserving(context)
        ConversationWidgetConfiguration.installKeyProvider(null)
        calls.clear()
    }

    /** With no widget placed a settled tick still asks the launcher once, off Main, and pushes nothing. */
    @Test fun refreshWithNoWidgetsMakesNoMainThreadBinderCallAndNoUpdate() {
        val state = context.widgetTestState(accounts = { listOf(testAccount(ACCOUNT, "d".repeat(64))) })

        application.awaitApplicationWork {
            application.applicationScope.launch { ConversationWidgets.refresh(context, state) }
        }

        assertTrue("the placed-widget lookup ran", calls.any { it.first == "getAppWidgetIds" })
        assertEquals("no call on Main", emptyList<Pair<String, Boolean>>(), calls.filter { it.second })
        assertEquals(0, calls.count { it.first == "updateAppWidget" })
    }

    /** Identical rows are pushed once; changed rows, or rows after a redaction, are pushed again. */
    @Test fun unchangedRowsSkipUpdateAppWidget() =
        runBlocking {
            val id =
                application.awaitApplicationWork {
                    shadowOf(manager).createWidget(ConversationWidgetProvider::class.java, R.layout.conversation_widget)
                }
            calls.clear()
            val choice = ConversationWidgetChoice(ACCOUNT)
            val rows = listOf(ConversationWidgetRow(ACCOUNT, "group", "Conversation", true))
            val state =
                emptyAppState(accounts = listOf(testAccount(ACCOUNT, "b".repeat(64))), activeAccountRef = ACCOUNT)
            val refresh =
                ConversationWidgets.WidgetRefresh(
                    manager,
                    ConversationWidgetConfiguration(context),
                    context.getSystemService(KeyguardManager::class.java),
                    state,
                    setOf(ACCOUNT),
                    ConversationWidgets.currentEpoch(),
                    state.runtimeGeneration,
                )

            fun updates() = calls.count { it.first == "updateAppWidget" }

            // A redaction supersedes the refresh, so each draw carries the epoch a refresh started now would take.
            fun draw(shown: List<ConversationWidgetRow>) =
                ConversationWidgets.draw(
                    context,
                    id,
                    ConversationWidgets.ShownWidget(choice, shown),
                    refresh.copy(epoch = ConversationWidgets.currentEpoch()),
                )

            draw(rows)
            draw(rows.map { it.copy() })
            assertEquals("identical content is drawn once", 1, updates())

            draw(rows.map { it.copy(title = "Renamed") })
            assertEquals("changed content is drawn", 2, updates())

            ConversationWidgets.redact(context)
            val afterRedact = updates()
            draw(rows.map { it.copy(title = "Renamed") })
            assertEquals("a blanked widget is drawn again", afterRedact + 1, updates())

            RuntimeEnvironment.setQualifiers("fr")
            draw(rows.map { it.copy(title = "Renamed") })
            assertEquals("the same rows are drawn again in a new locale", afterRedact + 2, updates())
        }

    /** Stale app/state cached by [ConversationWidgets.observe] never attaches to a different application instance. */
    @Test fun ensureObservingIgnoresStaleStateFromPriorApplication() {
        val staleApp = WhiteNoiseApplication()
        val staleState =
            emptyAppState(accounts = listOf(testAccount(ACCOUNT, "c".repeat(64))), activeAccountRef = ACCOUNT)
        ConversationWidgets.observe(staleApp, staleState)

        application.awaitApplicationWork {
            shadowOf(manager).createWidget(ConversationWidgetProvider::class.java, R.layout.conversation_widget)
        }
        ConversationWidgets.ensureObserving(context)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(
            "stale application state must not attach widget observers to a different application",
            ConversationWidgets.isObservingForTests(),
        )
    }

    /** A refresh whose slow account read a redaction superseded never blanks the newer draw that followed (#4905). */
    @Test fun supersededRefreshLeavesANewerDrawShowing() =
        runBlocking {
            val id =
                application.awaitApplicationWork {
                    shadowOf(manager).createWidget(ConversationWidgetProvider::class.java, R.layout.conversation_widget)
                }
            val armed = AtomicBoolean(false)
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val state =
                context.widgetTestState(accounts = {
                    if (armed.getAndSet(false)) {
                        reading.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        error("the slow account read failed")
                    }
                    listOf(testAccount(ACCOUNT, "b".repeat(64)))
                })
            armed.set(true)
            val stale = launch(Dispatchers.Default) { ConversationWidgets.refresh(context, state, redactFirst = false) }
            assertTrue("the stale refresh reached its account read", reading.await(5, TimeUnit.SECONDS))

            ConversationWidgets.redact(context)
            val refresh =
                ConversationWidgets.WidgetRefresh(
                    manager,
                    ConversationWidgetConfiguration(context),
                    context.getSystemService(KeyguardManager::class.java),
                    state,
                    setOf(ACCOUNT),
                    ConversationWidgets.currentEpoch(),
                    state.runtimeGeneration,
                )
            val rows = listOf(ConversationWidgetRow(ACCOUNT, "group", "Conversation", true))
            val shown = ConversationWidgets.ShownWidget(ConversationWidgetChoice(ACCOUNT), rows)

            fun updates() = calls.count { it.first == "updateAppWidget" }
            val beforeDraw = updates()
            ConversationWidgets.draw(context, id, shown, refresh)
            val afterDraw = updates()
            assertEquals("the newer refresh drew its rows", beforeDraw + 1, afterDraw)

            release.countDown()
            stale.join()
            assertEquals("the superseded refresh pushed nothing", afterDraw, updates())
        }

    private companion object {
        const val ACCOUNT = "account"
    }
}
