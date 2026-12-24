package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.widget.TextView
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.applyApplicationLanguageTag
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Widget refreshes: what they skip, when they blank rows, and which saved choice a late read may act on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationWidgetRefreshTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val application: WhiteNoiseApplication get() = context as WhiteNoiseApplication
    private val manager: AppWidgetManager get() = AppWidgetManager.getInstance(context)

    /** Every widget store read or write asks for the key, so this counts Keystore round trips. */
    private val keyReads = AtomicInteger()
    private val accountLookups = AtomicInteger()

    /** When set, the next store access waits here, holding the store, until the test releases it. */
    @Volatile private var hold: CountDownLatch? = null
    private val held = CountDownLatch(1)

    /** Counts store accesses and lookups against a fake runtime listing [ACCOUNT], with the device unlocked. */
    @Before fun setUp() {
        context.installWidgetTestKey {
            keyReads.incrementAndGet()
            hold?.let { latch ->
                hold = null
                held.countDown()
                check(latch.await(5, TimeUnit.SECONDS)) { "the held read was never released" }
            }
        }
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
    }

    /** Puts the production Keystore provider back for later tests. */
    @After fun restoreKeystore() {
        ConversationWidgetConfiguration.installKeyProvider(null)
    }

    /** With no widget placed, a refresh neither asks native code for accounts nor opens the widget store. */
    @Test fun refreshWithNoPlacedWidgetSkipsTheAccountLookupAndTheStore() {
        refreshNow()

        assertEquals("no listAccounts call", 0, accountLookups.get())
        assertEquals("no widget store read", 0, keyReads.get())
    }

    /** A running app with no widget still refreshes the first widget placed later, so the guard never sticks. */
    @Test fun theFirstWidgetPlacedInARunningAppIsRefreshed() {
        val state = state()
        refreshNow(state)
        assertEquals(0, accountLookups.get())
        val id = placeWidget(ConversationWidgetChoice(ACCOUNT))
        keyReads.set(0)

        refreshNow(state)

        assertEquals("the placed widget's refresh looks up accounts", 1, accountLookups.get())
        assertTrue("the placed widget's refresh reads its saved choice", keyReads.get() > 0)
        assertEquals(context.getString(R.string.widget_unavailable), rowTitle(id))
    }

    /** The cold periodic update still blanks rows a dead process left on the launcher, without a Keystore read. */
    @Test fun coldPeriodicUpdateRedactsStaleRowsWithoutReadingTheStore() {
        assertNull("the process must be cold", application.initializedAppState())
        val id = placeWidget(ConversationWidgetChoice(ACCOUNT))
        keyReads.set(0)

        application.awaitApplicationWork { ConversationWidgetProvider().onUpdate(context, manager, intArrayOf(id)) }

        assertEquals(context.getString(R.string.widget_unavailable), rowTitle(id))
        assertEquals("the cold update must not open the widget store", 0, keyReads.get())
    }

    /** A privacy refresh blanks stale rows before its off-Main store read returns, so a slow read shows nothing. */
    @Test fun privacyRefreshBlanksStaleRowsWhileTheStoreReadIsPending() {
        val id = placeWidget(ConversationWidgetChoice(ACCOUNT))
        val release = CountDownLatch(1)
        hold = release

        val refresh = startRefresh(state())
        idleMainUntil { held.count == 0L }

        assertEquals("rows blank before the read returns", context.getString(R.string.widget_unavailable), rowTitle(id))
        release.countDown()
        idleMainUntil { refresh.isCompleted }
    }

    /** A choice saved while a refresh's read is pending survives the refresh, whose read choice lost its account. */
    @Test fun aLateReadNeverErasesANewerChoice() {
        val newer = ConversationWidgetChoice(ACCOUNT, unreadOnly = true)

        val id = refreshWhileTheReadIsPending { id, store -> check(store.save(id, newer)) }

        assertEquals(newer, runBlocking { ConversationWidgetConfiguration(context).read(id) })
    }

    /** A widget removed while a refresh's read is pending stays removed and shows no rows. */
    @Test fun aLateReadNeverRestoresARemovedWidget() {
        val id = refreshWhileTheReadIsPending { id, store -> store.remove(id) }

        assertNull(runBlocking { ConversationWidgetConfiguration(context).read(id) })
        assertEquals(context.getString(R.string.widget_unavailable), rowTitle(id))
    }

    /** A current refresh whose saved choice lost its account still blanks the rows, even without blanking first. */
    @Test fun aCurrentRefreshBlanksAChoiceWhoseAccountLeft() {
        val id = placeWidget(ConversationWidgetChoice("departed-account"))
        val state = state()

        application.awaitApplicationWork {
            application.applicationScope.launch { ConversationWidgets.refresh(context, state, redactFirst = false) }
        }

        assertEquals(context.getString(R.string.widget_unavailable), rowTitle(id))
    }

    /**
     * A refresh superseded while it forgets a choice whose account left must not blank the rows the newer refresh
     * drew. The newer refresh is stood in for by a redaction and its rows, since a real one would wait on the store
     * lock the held forget owns.
     */
    @Test fun aRefreshSupersededWhileItForgetsNeverBlanksTheNewerRows() {
        val id = placeWidget(ConversationWidgetChoice("departed-account"))
        val readRelease = CountDownLatch(1)
        val forgetRelease = CountDownLatch(1)
        hold = readRelease
        val refresh = startRefresh(state())
        idleMainUntil { held.count == 0L }
        // The read has taken its key, so the next store access is the forget's.
        hold = forgetRelease
        readRelease.countDown()
        idleMainUntil { hold == null }

        ConversationWidgets.redact(context)
        val newer = ConversationWidgetChoice(ACCOUNT)
        val row = ConversationWidgetRow(ACCOUNT, "group", "Newer conversation", true)
        manager.updateAppWidget(id, conversationWidgetViews(context, id, listOf(row), newer))
        forgetRelease.countDown()
        idleMainUntil { refresh.isCompleted }

        assertEquals("Newer conversation", rowTitle(id))
    }

    /**
     * After a cold start, All-accounts widget title lookup warms uncached inactive accounts from local storage
     * instead of labeling them Unknown, and widget refresh signals observe displayed account name updates (#5136).
     */
    @Test fun allAccountsWidgetWarmsInactiveLocalNamesAndRefreshesWhenNamesChange() {
        val activeHex = "1".repeat(64)
        val inactiveHex = "2".repeat(64)
        val unnamedHex = "3".repeat(64)
        val localNames = mapOf(activeHex to "Alice", inactiveHex to "Bob")
        val state =
            context.widgetTestState(
                accounts = {
                    listOf(
                        testAccount("npub1activeaccount", activeHex),
                        testAccount("npub1inactiveaccount", inactiveHex),
                        testAccount("npub1unnamedaccount", unnamedHex),
                    )
                },
                profileDisplayNameReader = { id -> localNames[id] },
            )
        var titles: Map<String, String> = emptyMap()
        application.awaitApplicationWork {
            application.applicationScope.launch(Dispatchers.IO) {
                titles =
                    loadWidgetAccountDisplayTitles(
                        state = state,
                        accounts = setOf("npub1activeaccount", "npub1inactiveaccount", "npub1unnamedaccount"),
                        profileFallback = "Profile",
                    )
            }
        }
        assertEquals("Alice", titles["npub1activeaccount"])
        assertEquals("Bob", titles["npub1inactiveaccount"])
        assertEquals("Profile 3", titles["npub1unnamedaccount"])

        val emitted = mutableListOf<WidgetRefreshSignal>()
        val collector =
            application.applicationScope.launch(Dispatchers.Main) {
                widgetRefreshSignals(state).collect { emitted += it }
            }
        idleMainUntil { emitted.isNotEmpty() }
        val beforeCount = emitted.size
        state.profiles.applyAccountSwitchProfileSeed(
            AccountSwitchProfileSeed(inactiveHex, profile = null, displayName = "Bobby", avatarUrl = null),
        )
        Snapshot.sendApplyNotifications()
        idleMainUntil { emitted.size > beforeCount }
        collector.cancel()
        assertEquals(emitted.first().privacy, emitted.last().privacy)
        val latestContent = emitted.last().content.toString()
        assertTrue(latestContent.contains("Bobby"))
    }

    /**
     * Android 11 and 12 report no language change, so the widget observer itself redraws a placed widget when a
     * language is chosen in the app and when the device default is restored.
     */
    @Config(sdk = [30])
    @Test
    fun choosingALanguageRedrawsAPlacedWidget() {
        val state = state()
        val id = placeWidget(ConversationWidgetChoice(ACCOUNT))
        val redraws = AtomicInteger()
        val observer = observe(state, redraws)
        try {
            // Rows are drawn off Main, so each title is read only once its redraw has finished.
            idleMainUntil { redraws.get() == 1 }
            assertEquals("Conversations unavailable", rowTitle(id))

            chooseLanguage(state, "de")
            idleMainUntil { redraws.get() == 2 }
            assertEquals("Unterhaltungen nicht verfügbar", rowTitle(id))

            chooseLanguage(state, "")
            idleMainUntil { redraws.get() == 3 }
            assertEquals("Conversations unavailable", rowTitle(id))
        } finally {
            observer.cancel()
            applyApplicationLanguageTag("")
        }
    }

    /**
     * From Android 13 the application gets the new language only after the choice, here once the observer's settle
     * delay is over. A language picked in Android's settings changes nothing in the app but that configuration.
     */
    @Test
    fun aLanguageReportedByAndroidRedrawsAPlacedWidget() {
        val state = state()
        val id = placeWidget(ConversationWidgetChoice(ACCOUNT))
        val redraws = AtomicInteger()
        val observer = observe(state, redraws)
        try {
            idleMainUntil { redraws.get() == 1 }
            assertEquals("Conversations unavailable", rowTitle(id))

            chooseLanguage(state, "de")
            reportLanguage("de")
            assertRowTitle("Unterhaltungen nicht verfügbar", id)

            reportLanguage("fr")
            assertRowTitle("Conversations indisponibles", id)
        } finally {
            observer.cancel()
            applyApplicationLanguageTag("")
        }
    }

    /** Runs the app's widget observer for [state], counting each finished redraw in [redraws]. */
    private fun observe(
        state: WhiteNoiseAppState,
        redraws: AtomicInteger,
    ): Job =
        application.applicationScope.launch(Dispatchers.Main) {
            collectWidgetRefreshes(widgetRefreshSignals(state), redact = {}) {
                ConversationWidgets.refresh(context, state, redactFirst = false)
                redraws.incrementAndGet()
            }
        }

    /** Gives the application [tag]'s configuration, as Android does after a language change in its settings. */
    private fun reportLanguage(tag: String) {
        RuntimeEnvironment.setQualifiers(tag)
        application.onConfigurationChanged(Configuration(application.resources.configuration))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    /** Waits for widget [id] to show [expected], which is written off Main, and names what it shows otherwise. */
    private fun assertRowTitle(
        expected: String,
        id: Int,
    ) {
        runCatching { idleMainUntil { rowTitle(id) == expected } }
        assertEquals(expected, rowTitle(id))
    }

    /** Chooses [tag] as the app does and lets the widget observer's settle delay pass. */
    private fun chooseLanguage(
        state: WhiteNoiseAppState,
        tag: String,
    ) {
        state.updateLanguageTag(tag)
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    /**
     * Places a widget whose saved choice names an account that has left, holds the refresh's read of it, applies
     * [change] once that read has finished but before the refresh acts on it, then lets the refresh finish.
     */
    private fun refreshWhileTheReadIsPending(change: suspend (Int, ConversationWidgetConfiguration) -> Unit): Int {
        val id = placeWidget(ConversationWidgetChoice("departed-account"))
        val release = CountDownLatch(1)
        hold = release
        val refresh = startRefresh(state())
        idleMainUntil { held.count == 0L }
        release.countDown()
        // The refresh resumes on the main looper, which this thread does not run until the change has landed.
        runBlocking { change(id, ConversationWidgetConfiguration(context)) }
        idleMainUntil { refresh.isCompleted }
        return id
    }

    /** Places a widget with [choice] saved and a stale row drawn, after its cold first update has finished. */
    private fun placeWidget(choice: ConversationWidgetChoice): Int {
        val host = shadowOf(manager)
        val provider = ConversationWidgetProvider::class.java
        val id = application.awaitApplicationWork { host.createWidget(provider, R.layout.conversation_widget) }
        runBlocking { assertTrue(ConversationWidgetConfiguration(context).save(id, choice)) }
        val row = ConversationWidgetRow(choice.account, "group", "Stale conversation", true)
        manager.updateAppWidget(id, conversationWidgetViews(context, id, listOf(row), choice))
        return id
    }

    /** A running app with [ACCOUNT] signed in, whose account lookups this test counts. */
    private fun state() =
        context.widgetTestState(
            accounts = {
                accountLookups.incrementAndGet()
                listOf(testAccount(ACCOUNT, "d".repeat(64)))
            },
        )

    /** Starts a privacy refresh for [state] on the application scope without running it. */
    private fun startRefresh(state: WhiteNoiseAppState): Job {
        val scope = application.applicationScope
        return scope.launch { ConversationWidgets.refresh(context, state) }
    }

    /** Runs one refresh for [state], built here unless given, to completion. */
    private fun refreshNow(state: WhiteNoiseAppState = state()) {
        accountLookups.set(0)
        application.awaitApplicationWork { startRefresh(state) }
    }

    /** The first row title widget [id] shows. */
    private fun rowTitle(id: Int): String =
        shadowOf(manager)
            .getViewFor(id)
            .findViewById<TextView>(R.id.widget_row_title)
            .text
            .toString()

    private companion object {
        const val ACCOUNT = "account"
    }
}
