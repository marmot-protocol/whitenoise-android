package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import dev.ipf.whitenoise.android.AppForegroundActivities
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.notifications.NotificationNavigation
import dev.ipf.whitenoise.android.notifications.NotificationTapTokens
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.parseNotificationTarget
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.navigation.NotificationRouteHarness
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAppWidgetManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A widget row tapped before the app is running waits for it to start, then checks the account, the chat and the
 * widget's saved choice as they stand once it has started.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationWidgetTapTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val store get() = ConversationWidgetConfiguration(context)
    private val manager: AppWidgetManager get() = AppWidgetManager.getInstance(context)

    /** Places widget [WIDGET] and saves its choice for [ACCOUNT] under an in-memory key, with the device unlocked. */
    @Before fun configureWidget() {
        context.installWidgetTestKey()
        shadowOf(manager).bindAppWidgetId(WIDGET, ComponentName(context, ConversationWidgetProvider::class.java))
        runBlocking { assertTrue(store.save(WIDGET, ConversationWidgetChoice(ACCOUNT))) }
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(false)
    }

    /** Puts the production Keystore provider back for later tests. */
    @After fun restoreKeystore() {
        ConversationWidgetConfiguration.installKeyProvider(null)
    }

    /** A tap that waited for the app to start opens its chat, with a token the main screen accepts. */
    @Test fun aTapMadeBeforeTheAppRanOpensTheChatOnceItHasStarted() {
        val root = tapWhileTheAppStarts {}

        assertEquals(MainActivity::class.java.name, root.component?.className)
        assertEquals(NotificationTarget(ACCOUNT, GROUP, null, NotificationTargetKind.MESSAGE), handedOff(root))
    }

    /** The handed-off token is bound to its account, so the same intent naming another account opens nothing. */
    @Test fun theHandedOffTokenOpensOnlyItsOwnAccount() {
        val root = tapWhileTheAppStarts {}
        val target = checkNotNull(handedOff(root))

        NotificationNavigation.applyTargetExtras(root, target.copy(accountRef = "other-account"))

        assertNull(handedOff(root))
    }

    /** A widget set up for another account while the app starts opens the root, not the chat tapped before. */
    @Test fun aWidgetReconfiguredWhileTheAppStartsOpensTheRoot() {
        val root = tapWhileTheAppStarts { check(store.save(WIDGET, ConversationWidgetChoice("other-account"))) }

        assertNull(handedOff(root))
    }

    /** A widget removed while the app starts opens the root. */
    @Test fun aWidgetRemovedWhileTheAppStartsOpensTheRoot() {
        val root = tapWhileTheAppStarts { store.remove(WIDGET) }

        assertNull(handedOff(root))
    }

    /** A widget the launcher removed opens the root, even while its saved choice still waits for cleanup. */
    @Test fun aWidgetRemovedFromTheLauncherBeforeItsCleanupOpensTheRoot() {
        val root = tapWhileTheAppStarts { removeFromLauncher(WIDGET) }

        assertNull(handedOff(root))
    }

    /** An account the started app no longer lists opens the root. */
    @Test fun anAccountGoneOnceTheAppStartsOpensTheRoot() {
        val root = tapWhileTheAppStarts(listed = "other-account") {}

        assertNull(handedOff(root))
    }

    /** An upgraded conversation resolves to its authenticated ReInit successor instead of falling back to root. */
    @Test fun anUpgradedChatOpensItsAuthenticatedSuccessor() {
        val successor = "99".repeat(32)
        val details = NotificationRouteHarness.groupDetails()
        val upgradedDetails = details.copy(group = details.group.copy(groupIdHex = successor))
        val root = tapWhileTheAppStarts(groupDetails = { _, _ -> upgradedDetails }) {}

        assertEquals(NotificationTarget(ACCOUNT, successor, null, NotificationTargetKind.MESSAGE), handedOff(root))
    }

    /** A cold tap needs the stored chats, not the native start that still opens every account's worker. */
    @Test fun aColdTapDoesNotWaitForNativeStart() =
        runBlocking {
            val account = "11".repeat(32)
            NotificationBootstrapTestFixture(
                context = context,
                initiallyBlockRuntimeStartSynchronously = true,
                accounts = listOf(testAccount(account, account)),
                emitStartupNotification = false,
                localDisplayName = null,
                onUserProfile = { null },
                onPresentedChatList = { emptyList() },
            ).use { fixture ->
                fixture.openWidgetWithoutMainActivity()
                try {
                    withTimeout(TAP_TIMEOUT_MS) { fixture.onMain { fixture.appState.awaitWidgetTapReadiness() } }

                    assertEquals(
                        "the widget opens the stored chats before native start",
                        AppPhase.Ready,
                        fixture.appState.phase,
                    )
                    assertFalse(fixture.appState.bootstrapCompleted)
                    assertEquals(1, fixture.runtimeStartCalls.get())
                } finally {
                    fixture.allowRuntimeStart()
                }
                // The tap only stopped waiting; the bootstrap it joined still finishes.
                fixture.bootstrap()
                assertTrue(fixture.appState.bootstrapCompleted)
            }
        }

    /** A cold tap keeps its full chat-check budget when native start still holds the account worker. */
    @Test fun aColdTapWhileNativeStartHoldsTheWorkerStillOpensItsChat() =
        runBlocking {
            val workerEntered = CountDownLatch(1)
            val workerReady = CountDownLatch(1)
            val readTimeoutMs = 1_500L
            NotificationBootstrapTestFixture(
                context = context,
                initiallyBlockRuntimeStartSynchronously = true,
                accounts = listOf(testAccount(ACCOUNT, "11".repeat(32))),
                emitStartupNotification = false,
                localDisplayName = null,
                onUserProfile = { null },
                onPresentedChatList = { emptyList() },
                onGroupDetails = { _, _ ->
                    workerEntered.countDown()
                    assertTrue(workerReady.await(TAP_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    NotificationRouteHarness.groupDetails()
                },
            ).use { fixture ->
                fixture.openWidgetWithoutMainActivity()
                val releaser =
                    launch(Dispatchers.Default) {
                        assertTrue(workerEntered.await(TAP_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                        delay(readTimeoutMs + 120L)
                        workerReady.countDown()
                        fixture.allowRuntimeStart()
                    }
                try {
                    val row =
                        Intent(context, ConversationWidgetTapActivity::class.java)
                            .putExtra("account", ACCOUNT)
                            .putExtra("group", GROUP)
                            .putExtra("widget", WIDGET)
                    val keyguard = context.getSystemService(KeyguardManager::class.java)
                    val root =
                        widgetTapIntent(context, row, keyguard, readTimeoutMs = readTimeoutMs) {
                            withTimeout(TAP_TIMEOUT_MS) {
                                fixture.onMain { fixture.appState.awaitWidgetTapReadiness() }
                            }
                            assertEquals(
                                "widget readiness ends while native start is held",
                                AppPhase.Ready,
                                fixture.appState.phase,
                            )
                            fixture.appState
                        }
                    assertEquals(
                        NotificationTarget(ACCOUNT, GROUP, null, NotificationTargetKind.MESSAGE),
                        handedOff(root),
                    )
                } finally {
                    workerReady.countDown()
                    fixture.allowRuntimeStart()
                    releaser.join()
                }
                fixture.bootstrap()
                assertTrue(fixture.appState.bootstrapCompleted)
            }
        }

    /** A slow readiness wait and a held account worker spend the same deadline. */
    @Test fun aColdTapSharesTheReadinessAndChatCheckDeadline() =
        runBlocking {
            val readBudget = 600L
            val workerEntered = CountDownLatch(1)
            val workerReady = CountDownLatch(1)
            val state =
                startedState(ACCOUNT) { _, _ ->
                    workerEntered.countDown()
                    check(workerReady.await(TAP_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    NotificationRouteHarness.groupDetails()
                }
            val start = state.nativeStart.launched()
            val release =
                launch(Dispatchers.Default) {
                    check(workerEntered.await(TAP_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    delay(readBudget + readBudget / 2)
                    workerReady.countDown()
                }
            try {
                val root =
                    widgetTapIntent(context, widgetRow(), keyguard(), readTimeoutMs = readBudget) {
                        delay(readBudget)
                        state
                    }
                assertNull("no chat is handed off beyond the combined deadline", handedOff(root))
            } finally {
                workerReady.countDown()
                start.complete(Result.success(Unit))
                state.nativeStart.finish()
                release.join()
            }
        }

    /** Uses the app's activity tracker with only the widget trampoline opening. */
    private suspend fun NotificationBootstrapTestFixture.openWidgetWithoutMainActivity() =
        onMain {
            val activities =
                AppForegroundActivities(
                    tracks = { it is MainActivity },
                    hostsConversation = { it is MainActivity },
                    onConversationHostChanged = { error("Only MainActivity can be a visible conversation host") },
                    onChanged = { _, _ -> error("The widget does not enter the app foreground") },
                )
            val tap = ConversationWidgetTapActivity()
            appState.accountSwitchHandoff.firstList.hasScreen = { activities.expectsConversationHost }
            activities.onActivityCreated(tap, null)
            activities.onActivityPostStarted(tap)
        }

    /** The extras Android delivers to the widget trampoline. */
    private fun widgetRow() =
        Intent(context, ConversationWidgetTapActivity::class.java)
            .putExtra("account", ACCOUNT)
            .putExtra("group", GROUP)
            .putExtra("widget", WIDGET)

    /** The unlocked keyguard established by [configureWidget]. */
    private fun keyguard(): KeyguardManager = context.getSystemService(KeyguardManager::class.java)

    /**
     * Taps a row of widget [WIDGET] for [ACCOUNT]'s chat while the app is not running. [whileStarting] runs during
     * the wait for the app to start, which then lists only [listed].
     */
    private fun tapWhileTheAppStarts(
        listed: String = ACCOUNT,
        groupDetails: (String, String) -> dev.ipf.marmotkit.GroupDetailsFfi = { _, _ ->
            NotificationRouteHarness.groupDetails()
        },
        whileStarting: suspend () -> Unit,
    ): Intent {
        val row =
            Intent(context, ConversationWidgetTapActivity::class.java)
                .putExtra("account", ACCOUNT)
                .putExtra("group", GROUP)
                .putExtra("widget", WIDGET)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return runBlocking {
            widgetTapIntent(context, row, keyguard) {
                whileStarting()
                startedState(listed, groupDetails)
            }
        }
    }

    /**
     * Drops widget [id] from the launcher the way a host removal does, before the provider's cleanup has run.
     * Robolectric's widget manager shadow has no removal call, so this edits its record of placed widgets.
     */
    private fun removeFromLauncher(id: Int) {
        val placed = ShadowAppWidgetManager::class.java.getDeclaredField("widgetInfos")
        placed.isAccessible = true
        checkNotNull((placed.get(shadowOf(manager)) as MutableMap<*, *>).remove(id)) { "widget $id was not placed" }
    }

    /** A started app whose runtime lists [listed] and still holds the tapped chat. */
    private fun startedState(
        listed: String,
        groupDetails: (String, String) -> dev.ipf.marmotkit.GroupDetailsFfi = { _, _ ->
            NotificationRouteHarness.groupDetails()
        },
    ): WhiteNoiseAppState =
        context.widgetTestState(
            accounts = { listOf(testAccount(listed, "f".repeat(64))) },
            groupDetails = groupDetails,
        )

    /** The chat target the main screen reads from [root], or null when it carries none it can trust. */
    private fun handedOff(root: Intent): NotificationTarget? {
        val tokens = NotificationTapTokens.create(context)
        return parseNotificationTarget(root, false, false, null, tokens)
    }

    private companion object {
        const val ACCOUNT = "account"
        const val WIDGET = 7
        const val TAP_TIMEOUT_MS = 7_000L
        val GROUP = NotificationRouteHarness.SHARED_GROUP
    }
}
