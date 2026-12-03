package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.whitenoise.android.notifications.SignInAlertNotifier
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android's notification permission boundary retries sign-in notices it held back (#4375). A sign-in or compromise
 * warning found while notifications were refused is posted once Android allows them, through the same refresh the
 * Notifications settings prompt, the default permission prompt and a return to the app call, while the event stream
 * stays open. The retry follows the held-back notice, not only a refused-to-allowed change in the cached state.
 * Below Android 13 the refusal is White Noise's notifications switched off in system settings (#4416).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ReactionWriteRecordingNotificationManager::class])
class SignInAlertPermissionGrantCoverageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val signIns = mutableMapOf<String, List<UnrecognizedSignInFfi>>()
    private val warnings = mutableMapOf<String, List<CompromiseWarningItemFfi>>()
    private val signInReads = AtomicInteger()
    private lateinit var appState: WhiteNoiseAppState

    @Before
    fun setUp() {
        resetSharedSignInAlertsForTest()
        ReactionWriteRecordingNotificationManager.writes.clear()
        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = listOf(account(ACTIVE, signedOut = false), account(SIGNED_OUT, signedOut = true)),
                activeAccountRef = ACTIVE,
                initialMarmotRuntime = AppMarmotRuntime(rootPath = "test", marmot = marmot()),
            )
        signIns[ACTIVE] = listOf(alertSignIn("a"))
        warnings[ACTIVE] = listOf(alertWarning("b"))
        signIns[SIGNED_OUT] = listOf(alertSignIn("c"))
        warnings[SIGNED_OUT] = listOf(alertWarning("d"))
    }

    @After
    fun tearDown() {
        appState.mutationsScope.cancel()
        resetSharedSignInAlertsForTest()
    }

    /** A pending review and warning each post once after the grant; later refreshes post nothing more. */
    @Test
    fun grantPostsHeldBackSignInNoticesOnce() {
        refusedSecurityEvent()

        grantAndRefresh()
        awaitPosts(tag(REVIEW), tag(COMPROMISE))

        drainMutations { repeat(3) { appState.refreshLocalNotificationPermission() } }
        assertEquals(listOf(tag(REVIEW), tag(COMPROMISE)), postedTags())
    }

    /** A warning MDK resolved while notifications were refused stays absent; the open sign-in is still posted. */
    @Test
    fun grantPostsNoResolvedWarning() {
        refusedSecurityEvent()
        warnings[ACTIVE] = emptyList()

        grantAndRefresh()
        awaitPosts(tag(REVIEW))

        drainMutations { repeat(2) { appState.refreshLocalNotificationPermission() } }
        assertEquals(listOf(tag(REVIEW)), postedTags())
    }

    /**
     * Notifications turned off and on again while the app kept its cached "allowed": the sign-in that arrived in
     * between is posted on the next refresh, once, though that refresh sees no refused-to-allowed change.
     */
    @Test
    fun allowedRefreshPostsANoticeHeldBackWhileTheAppThoughtThemAllowed() {
        grantAndRefresh()
        awaitPosts(tag(REVIEW), tag(COMPROMISE))

        shadowOf(context as Application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        signIns[ACTIVE] = listOf(alertSignIn("a"), alertSignIn("e"))
        runBlocking { appState.refreshSignInAlerts(ACTIVE) }
        idle()
        assertTrue(appState.localNotificationPermissionGranted)
        assertEquals(listOf(tag(REVIEW), tag(COMPROMISE)), postedTags())

        grantAndRefresh()
        awaitPosts(tag(REVIEW), tag(COMPROMISE), tag(REVIEW))

        drainMutations { repeat(3) { appState.refreshLocalNotificationPermission() } }
        assertEquals(listOf(tag(REVIEW), tag(COMPROMISE), tag(REVIEW)), postedTags())
    }

    /**
     * Android 12 has no notification permission, so the switch in system settings is the only refusal and Android drops
     * posts made while it is off. Notices found then stay held back, returns to the app while it stays off re-read
     * nothing, and turning it back on posts each notice once.
     */
    @Test
    @Config(sdk = [31])
    fun appNotificationsSwitchedOffHoldNoticesBackBelowAndroid13() {
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        manager.setNotificationsEnabled(false)
        drainMutations { appState.refreshLocalNotificationPermission() }
        assertTrue(appState.localNotificationPermissionGranted)
        runBlocking { appState.refreshSignInAlerts(ACTIVE) }
        idle()
        assertEquals(emptyList<String>(), postedTags())
        assertTrue(appState.signInAlerts.noticesHeldBack)

        val readsWhileOff = signInReads.get()
        drainMutations { repeat(3) { appState.refreshLocalNotificationPermission() } }
        assertEquals(readsWhileOff, signInReads.get())
        assertEquals(emptyList<String>(), postedTags())

        manager.setNotificationsEnabled(true)
        appState.refreshLocalNotificationPermission()
        awaitPosts(tag(REVIEW), tag(COMPROMISE))

        drainMutations { repeat(3) { appState.refreshLocalNotificationPermission() } }
        assertFalse(appState.signInAlerts.noticesHeldBack)
        assertEquals(listOf(tag(REVIEW), tag(COMPROMISE)), postedTags())
    }

    /**
     * Below Android 13, switching notifications back on is itself the allowed transition: a sign-in and warning MDK
     * holds that the app never read while they were off, so nothing is held back, are read and posted once by the
     * first refresh after they are switched on.
     */
    @Test
    @Config(sdk = [31])
    fun switchingAppNotificationsOnReadsUnseenNoticesBelowAndroid13() {
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        manager.setNotificationsEnabled(false)
        drainMutations { appState.refreshLocalNotificationPermission() }
        assertFalse(appState.signInAlerts.noticesHeldBack)
        val readsWhileOff = signInReads.get()

        manager.setNotificationsEnabled(true)
        appState.refreshLocalNotificationPermission()
        awaitPosts(tag(REVIEW), tag(COMPROMISE))
        assertTrue(signInReads.get() > readsWhileOff)

        drainMutations { repeat(3) { appState.refreshLocalNotificationPermission() } }
        assertEquals(listOf(tag(REVIEW), tag(COMPROMISE)), postedTags())
    }

    /** MDK reported the security change while Android refused notifications, so nothing could be posted. */
    private fun refusedSecurityEvent() {
        appState.refreshLocalNotificationPermission()
        assertFalse(appState.localNotificationPermissionGranted)
        runBlocking { appState.refreshSignInAlerts(ACTIVE) }
        idle()
        assertEquals(emptyList<String>(), postedTags())
    }

    /** The user allows notifications; the prompt callback refreshes the permission state. */
    private fun grantAndRefresh() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        appState.refreshLocalNotificationPermission()
        assertTrue(appState.localNotificationPermissionGranted)
    }

    /** Waits for the reconciliation, which reads MDK off the main thread, to post exactly [expected]. */
    private fun awaitPosts(vararg tags: String) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (postedTags().size < tags.size && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(POLL_MILLIS)
        }
        idle()
        assertEquals(tags.toList(), postedTags())
    }

    /**
     * Runs [refreshes], then waits until the notification-switch reads they started and every reconciliation those
     * reads launched have finished, so the app has observed the switch before the test changes it again.
     */
    private fun drainMutations(refreshes: () -> Unit) {
        val owners = listOf(appState.notificationScope, appState.mutationsScope).map { it.coroutineContext[Job]!! }
        val earlier = owners.flatMap { it.children }.toSet()
        refreshes()

        fun running() = owners.any { owner -> owner.children.any { it !in earlier && it.isActive } }
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (running() && System.currentTimeMillis() < deadline) {
            idle()
            Thread.sleep(POLL_MILLIS)
        }
        idle()
        assertFalse(running())
    }

    /** Every sign-in notification Android was asked to post, in order, for any account. */
    private fun postedTags() =
        ReactionWriteRecordingNotificationManager.writes
            .mapNotNull { it.tag }
            .filter { it.startsWith("$REVIEW|") || it.startsWith("$COMPROMISE|") }

    private fun tag(kind: String) = SignInAlertNotifier.tag(kind, ACTIVE)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Answers only the sign-in and warning reads the reconciliation makes. */
    private fun marmot(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "unrecognizedSignIns" -> signIns[arguments!![0]].orEmpty().also { signInReads.incrementAndGet() }
                "compromiseWarning" -> warnings[arguments!![0]].orEmpty()
                "toString" -> "SignInAlertPermissionGrantProxy"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected native call: ${method.name}")
            }
        } as MarmotInterface

    private fun account(
        label: String,
        signedOut: Boolean,
    ) = AccountSummaryFfi(
        label = label,
        accountIdHex = label.first().toString().repeat(64),
        localSigning = true,
        externalSigning = false,
        signedOut = signedOut,
        running = !signedOut,
        unlinked = false,
    )

    private companion object {
        const val ACTIVE = "alerts-active"
        const val SIGNED_OUT = "b-signed-out"
        const val REVIEW = SignInAlertNotifier.REVIEW_TAG
        const val COMPROMISE = SignInAlertNotifier.COMPROMISE_TAG
        const val TIMEOUT_MILLIS = 5_000L
        const val POLL_MILLIS = 20L
    }
}
